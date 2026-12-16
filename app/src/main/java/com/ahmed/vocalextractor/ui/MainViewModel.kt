package com.ahmed.vocalextractor.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.ahmed.vocalextractor.core.pipeline.Cancellation
import com.ahmed.vocalextractor.core.youtube.YoutubeUrls
import com.ahmed.vocalextractor.model.ModelManager
import com.ahmed.vocalextractor.work.ExtractionError
import com.ahmed.vocalextractor.work.ExtractionWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

sealed interface ModelState {
    data object Missing : ModelState
    data class Installing(val percent: Int) : ModelState
    data object Ready : ModelState
    data class Failed(val message: String, val badFile: Boolean) : ModelState
}

sealed interface JobState {
    data object Idle : JobState
    data class Running(val stage: String?, val percent: Int, val chunksDone: Int, val chunksTotal: Int) : JobState
    data class Done(val fileName: String, val fileUri: String) : JobState
    data class Failed(val error: ExtractionError, val detail: String) : JobState
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val models = ModelManager(app)
    private val workManager = WorkManager.getInstance(app)

    private val _url = MutableStateFlow("")
    val url: StateFlow<String> = _url.asStateFlow()

    private val _fast = MutableStateFlow(false)
    val fast: StateFlow<Boolean> = _fast.asStateFlow()

    private val _model = MutableStateFlow(if (models.isReady()) ModelState.Ready else ModelState.Missing)
    val model: StateFlow<ModelState> = _model.asStateFlow()
    private var modelJob: Job? = null

    /** Results the user already closed, so an old finished job does not come back. */
    private val dismissed = MutableStateFlow<Set<java.util.UUID>>(emptySet())

    val job: StateFlow<JobState> = workManager.getWorkInfosForUniqueWorkFlow(ExtractionWorker.UNIQUE_NAME)
        .map { infos -> infos.lastOrNull() }
        .let { flow ->
            kotlinx.coroutines.flow.combine(flow, dismissed) { info, gone ->
                if (info == null || info.id in gone) JobState.Idle else toState(info)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), JobState.Idle)

    private var lastInfoId: java.util.UUID? = null

    private fun toState(info: WorkInfo): JobState {
        lastInfoId = info.id
        return when (info.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> JobState.Running(null, 0, 0, 0)
            WorkInfo.State.RUNNING -> JobState.Running(
                info.progress.getString(ExtractionWorker.KEY_STAGE),
                info.progress.getInt(ExtractionWorker.KEY_PERCENT, 0),
                info.progress.getInt(ExtractionWorker.KEY_CHUNKS_DONE, 0),
                info.progress.getInt(ExtractionWorker.KEY_CHUNKS_TOTAL, 0),
            )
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

    /** A link shared from the YouTube app (the text may carry more than the link). */
    fun onSharedText(text: String) {
        val canonical = YoutubeUrls.canonicalWatchUrl(text)
        _url.value = canonical ?: text.trim()
    }

    val urlValid: StateFlow<Boolean> = _url.map { YoutubeUrls.extractVideoId(it) != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun start() {
        val canonical = YoutubeUrls.canonicalWatchUrl(_url.value) ?: return
        if (_model.value != ModelState.Ready) return
        lastInfoId?.let { id -> dismissed.update { it + id } }
        ExtractionWorker.start(getApplication(), canonical, _fast.value)
    }

    fun cancel() = ExtractionWorker.cancel(getApplication())

    fun dismissResult() {
        lastInfoId?.let { id -> dismissed.update { it + id } }
    }

    fun downloadModel() = installModel { c, p -> models.download(c, p) }

    fun importModel(uri: Uri) = installModel { c, p -> models.import(uri, c, p) }

    private fun installModel(block: (Cancellation, (Long, Long) -> Unit) -> Unit) {
        if (modelJob?.isActive == true) return
        _model.value = ModelState.Installing(0)
        modelJob = viewModelScope.launch {
            try {
                runInterruptible(Dispatchers.IO) {
                    block(Cancellation { !isActive }) { done, total ->
                        val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                        _model.value = ModelState.Installing(pct)
                    }
                }
                _model.value = ModelState.Ready
            } catch (e: ModelManager.BadModelFileException) {
                _model.value = ModelState.Failed("", badFile = true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                _model.value = ModelState.Missing
                throw e
            } catch (e: Exception) {
                _model.value = ModelState.Failed(e.message ?: e.javaClass.simpleName, badFile = false)
            }
        }
    }
}
