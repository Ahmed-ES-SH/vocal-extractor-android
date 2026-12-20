package com.ahmed.vocalextractor.ui

import android.app.Application
import android.net.Uri
import android.os.PowerManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.ahmed.vocalextractor.core.pipeline.Cancellation
import com.ahmed.vocalextractor.core.separation.BenchmarkResult
import com.ahmed.vocalextractor.core.separation.InferenceBackend
import com.ahmed.vocalextractor.core.separation.InferenceBenchmark
import com.ahmed.vocalextractor.core.separation.InferenceConfig
import com.ahmed.vocalextractor.core.separation.MdxModelSpec
import com.ahmed.vocalextractor.core.youtube.YoutubeUrls
import com.ahmed.vocalextractor.model.ModelManager
import com.ahmed.vocalextractor.settings.AppSettings
import com.ahmed.vocalextractor.work.ExtractionError
import com.ahmed.vocalextractor.work.ExtractionWorker
import com.ahmed.vocalextractor.work.JobLogFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.util.UUID

sealed interface ModelState {
    data object Missing : ModelState
    data class Installing(val percent: Int) : ModelState
    data object Ready : ModelState
    data class Failed(val message: String, val badFile: Boolean) : ModelState
}

sealed interface JobState {
    data object Idle : JobState
    data class Running(
        val stage: String?,
        val percent: Int,
        val chunksDone: Int,
        val chunksTotal: Int,
        val etaSeconds: Long,
    ) : JobState

    /** Android stopped the job; WorkManager will run it again and it continues from its checkpoint. */
    data class Paused(val percent: Int) : JobState
    data class Done(val fileName: String, val fileUri: String) : JobState
    data class Failed(val error: ExtractionError, val detail: String) : JobState
}

sealed interface SpeedTestState {
    data object Idle : SpeedTestState
    data class Running(val testing: InferenceConfig, val results: List<BenchmarkResult>) : SpeedTestState
    data class Done(val results: List<BenchmarkResult>, val chosen: InferenceConfig) : SpeedTestState
    data class Failed(val message: String) : SpeedTestState
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val models = ModelManager(app)
    private val settings = AppSettings(app)
    private val workManager = WorkManager.getInstance(app)
    private val logFile = JobLogFile(app)

    private val _url = MutableStateFlow("")
    val url: StateFlow<String> = _url.asStateFlow()

    private val _fast = MutableStateFlow(false)
    val fast: StateFlow<Boolean> = _fast.asStateFlow()

    /** Kim Vocal 2, the default model (required). */
    private val _model = MutableStateFlow(stateOf(MdxModelSpec.KIM_VOCAL_2))
    val model: StateFlow<ModelState> = _model.asStateFlow()

    /** The optional quick model (UVR-MDX-NET 3). */
    private val _quickModel = MutableStateFlow(stateOf(MdxModelSpec.UVR_MDXNET_3))
    val quickModel: StateFlow<ModelState> = _quickModel.asStateFlow()
    private var modelJob: Job? = null

    /** Use the quick model for the next song. Off by default; chosen per song. */
    private val _useQuick = MutableStateFlow(false)
    val useQuick: StateFlow<Boolean> = _useQuick.asStateFlow()

    private fun stateOf(spec: MdxModelSpec): ModelState =
        if (models.isReady(spec)) ModelState.Ready else ModelState.Missing

    private fun flowFor(spec: MdxModelSpec) =
        if (spec == MdxModelSpec.UVR_MDXNET_3) _quickModel else _model

    private val _speed = MutableStateFlow<SpeedTestState>(SpeedTestState.Idle)
    val speed: StateFlow<SpeedTestState> = _speed.asStateFlow()
    private var speedJob: Job? = null

    /** Engine in use and its measured seconds per chunk (-1 = not measured). */
    private val _engine = MutableStateFlow(settings.inference to settings.measuredSecondsPerChunk)
    val engine: StateFlow<Pair<InferenceConfig, Float>> = _engine.asStateFlow()

    private val _batteryExempt = MutableStateFlow(isBatteryExempt())
    val batteryExempt: StateFlow<Boolean> = _batteryExempt.asStateFlow()

    /** Results the user already closed, so an old finished job does not come back. */
    private val dismissed = MutableStateFlow<Set<UUID>>(emptySet())
    private var lastInfoId: UUID? = null

    val job: StateFlow<JobState> = combine(
        workManager.getWorkInfosForUniqueWorkFlow(ExtractionWorker.UNIQUE_NAME).map { it.lastOrNull() },
        dismissed,
    ) { info, gone ->
        if (info == null || info.id in gone) JobState.Idle else toState(info)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), JobState.Idle)

    val urlValid: StateFlow<Boolean> = _url.map { YoutubeUrls.extractVideoId(it) != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private var lastPercent = 0

    private fun toState(info: WorkInfo): JobState {
        lastInfoId = info.id
        return when (info.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED ->
                if (info.runAttemptCount > 0) JobState.Paused(lastPercent) else JobState.Running(null, 0, 0, 0, -1)
            WorkInfo.State.RUNNING -> {
                val percent = info.progress.getInt(ExtractionWorker.KEY_PERCENT, 0)
                if (percent > 0) lastPercent = percent
                JobState.Running(
                    info.progress.getString(ExtractionWorker.KEY_STAGE),
                    percent,
                    info.progress.getInt(ExtractionWorker.KEY_CHUNKS_DONE, 0),
                    info.progress.getInt(ExtractionWorker.KEY_CHUNKS_TOTAL, 0),
                    info.progress.getLong(ExtractionWorker.KEY_ETA, -1),
                )
            }
            WorkInfo.State.SUCCEEDED -> JobState.Done(
                info.outputData.getString(ExtractionWorker.KEY_FILE_NAME).orEmpty(),
                info.outputData.getString(ExtractionWorker.KEY_FILE_URI).orEmpty(),
            )
            WorkInfo.State.FAILED -> JobState.Failed(
                runCatching { ExtractionError.valueOf(info.outputData.getString(ExtractionWorker.KEY_ERROR)!!) }
                    .getOrDefault(ExtractionError.OTHER),
                info.outputData.getString(ExtractionWorker.KEY_ERROR_DETAIL).orEmpty(),
            )
            WorkInfo.State.CANCELLED -> JobState.Failed(ExtractionError.CANCELLED, "")
        }
    }

    fun setUrl(value: String) = _url.update { value }
    fun setFast(value: Boolean) = _fast.update { value }
    fun setUseQuick(value: Boolean) = _useQuick.update { value && _quickModel.value == ModelState.Ready }

    /** A link shared from the YouTube app (the text may carry more than the link). */
    fun onSharedText(text: String) {
        val canonical = YoutubeUrls.canonicalWatchUrl(text)
        _url.value = canonical ?: text.trim()
    }

    fun start() {
        val canonical = YoutubeUrls.canonicalWatchUrl(_url.value) ?: return
        if (_model.value != ModelState.Ready || _speed.value is SpeedTestState.Running) return
        val spec = if (_useQuick.value && _quickModel.value == ModelState.Ready) MdxModelSpec.UVR_MDXNET_3 else MdxModelSpec.KIM_VOCAL_2
        lastInfoId?.let { id -> dismissed.update { it + id } }
        lastPercent = 0
        ExtractionWorker.start(getApplication(), canonical, _fast.value, spec)
    }

    fun cancel() = ExtractionWorker.cancel(getApplication())

    fun dismissResult() {
        lastInfoId?.let { id -> dismissed.update { it + id } }
    }

    /** Called when the screen comes back, e.g. after the battery settings dialog. */
    fun refresh() {
        _batteryExempt.value = isBatteryExempt()
    }

    private fun isBatteryExempt(): Boolean {
        val app = getApplication<Application>()
        return app.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(app.packageName) == true
    }

    /** The diagnostics log of the last job, to share as text. */
    suspend fun diagnostics(): String = withContext(Dispatchers.IO) {
        buildString {
            append("Engine: ${settings.inference.encode()}\n")
            settings.speedTestSummary.takeIf { it.isNotEmpty() }?.let { append("Speed test:\n$it\n") }
            append(logFile.read())
        }
    }

    fun downloadModel() = downloadModel(MdxModelSpec.KIM_VOCAL_2)

    fun downloadQuickModel() = downloadModel(MdxModelSpec.UVR_MDXNET_3)

    private fun downloadModel(spec: MdxModelSpec) {
        val target = flowFor(spec)
        installModel(target) { c, p ->
            models.download(spec, c, p)
            spec
        }
    }

    /** Imports either model; the file's checksum says which one it is. */
    fun importModel(uri: Uri) = installModel(_model) { c, p -> models.import(uri, c, p) }

    private fun installModel(
        target: MutableStateFlow<ModelState>,
        block: (Cancellation, (Long, Long) -> Unit) -> MdxModelSpec,
    ) {
        if (modelJob?.isActive == true) return
        target.value = ModelState.Installing(0)
        modelJob = viewModelScope.launch {
            try {
                runInterruptible(Dispatchers.IO) {
                    block(Cancellation { !isActive }) { done, total ->
                        val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                        target.value = ModelState.Installing(pct)
                    }
                }
                // An imported file may turn out to be the other model: show what is on disk now.
                _model.value = stateOf(MdxModelSpec.KIM_VOCAL_2)
                _quickModel.value = stateOf(MdxModelSpec.UVR_MDXNET_3)
            } catch (e: ModelManager.BadModelFileException) {
                target.value = ModelState.Failed("", badFile = true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                target.value = ModelState.Missing
                throw e
            } catch (e: Exception) {
                target.value = ModelState.Failed(e.message ?: e.javaClass.simpleName, badFile = false)
            }
        }
    }

    /**
     * Tries each engine on one real-sized chunk (about 1 to 3 minutes in total), keeps the
     * fastest one whose output matches the plain CPU result, and uses it for later jobs.
     */
    fun runSpeedTest() {
        if (speedJob?.isActive == true || _model.value != ModelState.Ready) return
        if (job.value is JobState.Running || job.value is JobState.Paused) return
        val candidates = settings.speedTestCandidates()
        _speed.value = SpeedTestState.Running(candidates.first(), emptyList())
        speedJob = viewModelScope.launch {
            try {
                val results = runInterruptible(Dispatchers.Default) {
                    val done = ArrayList<BenchmarkResult>()
                    InferenceBenchmark.run(
                        models.fileFor(MdxModelSpec.KIM_VOCAL_2),
                        MdxModelSpec.KIM_VOCAL_2,
                        candidates,
                        cancellation = { !isActive },
                        onStart = { config ->
                            if (config.backend == InferenceBackend.NNAPI_FP16) settings.nnapiTestInProgress = true
                            _speed.value = SpeedTestState.Running(config, done.toList())
                        },
                        onResult = { result ->
                            if (result.config.backend == InferenceBackend.NNAPI_FP16) settings.nnapiTestInProgress = false
                            done += result
                            _speed.value = SpeedTestState.Running(result.config, done.toList())
                        },
                    )
                }
                val best = InferenceBenchmark.best(results)!!
                settings.inference = best.config
                settings.measuredSecondsPerChunk = best.runMillis!! / 1000f
                settings.speedTestSummary = results.joinToString("\n") { r ->
                    "${r.config.encode()}: " + when {
                        r.error != null -> "not available (${r.error})"
                        !r.usable -> "${r.runMillis} ms but wrong output (${"%.0f".format(r.agreementDb)} dB)"
                        else -> "${r.runMillis} ms" + (r.agreementDb?.let { " (match ${"%.0f".format(it)} dB)" } ?: "")
                    }
                }
                _engine.value = best.config to settings.measuredSecondsPerChunk
                _speed.value = SpeedTestState.Done(results, best.config)
            } catch (e: kotlinx.coroutines.CancellationException) {
                settings.nnapiTestInProgress = false
                _speed.value = SpeedTestState.Idle
                throw e
            } catch (e: Throwable) {
                settings.nnapiTestInProgress = false
                _speed.value = SpeedTestState.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }
}
