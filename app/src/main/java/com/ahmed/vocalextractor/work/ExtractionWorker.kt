package com.ahmed.vocalextractor.work

import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.ahmed.vocalextractor.R
import com.ahmed.vocalextractor.audio.MediaCodecDecoder
import com.ahmed.vocalextractor.core.pipeline.AudioDecoder
import com.ahmed.vocalextractor.core.pipeline.Cancellation
import com.ahmed.vocalextractor.core.pipeline.OperationCancelledException
import com.ahmed.vocalextractor.core.pipeline.PipelineProgress
import com.ahmed.vocalextractor.core.pipeline.Stage
import com.ahmed.vocalextractor.core.pipeline.VocalExtractionPipeline
import com.ahmed.vocalextractor.core.separation.MdxModelSpec
import com.ahmed.vocalextractor.core.separation.OnnxSpectrumModel
import com.ahmed.vocalextractor.core.separation.SeparationQuality
import com.ahmed.vocalextractor.core.youtube.YoutubeAudioFetcher
import com.ahmed.vocalextractor.core.youtube.YoutubeUrls
import com.ahmed.vocalextractor.model.ModelManager
import com.ahmed.vocalextractor.settings.AppSettings
import com.ahmed.vocalextractor.storage.Mp3Saver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * The whole job (read info → download → decode → separate → MP3 → save) as one WorkManager
 * job in a foreground service, so it keeps running with the screen off or the app closed.
 *
 * Its files live in a folder per video. If Android stops the job (or kills the app), WorkManager
 * runs it again later and the pipeline continues from the last finished chunk.
 */
class ExtractionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val log = JobLogFile(applicationContext)

    override suspend fun doWork(): Result {
        val url = inputData.getString(KEY_URL) ?: return failure(ExtractionError.INVALID_URL, "")
        val videoId = YoutubeUrls.extractVideoId(url) ?: return failure(ExtractionError.INVALID_URL, "")
        val quality = if (inputData.getBoolean(KEY_FAST, false)) SeparationQuality.FAST else SeparationQuality.STANDARD
        val spec = MdxModelSpec.byFileName(inputData.getString(KEY_MODEL)) ?: MdxModelSpec.KIM_VOCAL_2
        val models = ModelManager(applicationContext)
        if (!models.isReady(spec)) return failure(ExtractionError.MODEL_MISSING, "")
        val inference = AppSettings(applicationContext).inference

        log.begin(runAttemptCount)
        log.log("Video $videoId, model ${spec.key}, quality $quality, engine ${inference.encode()}")

        try {
            setForeground(foregroundInfo(applicationContext.getString(R.string.stage_fetching_info), 0))
        } catch (e: IllegalStateException) {
            // Android refuses a foreground service when the app is in the background and not
            // exempt from battery optimisation. The job still runs, but Android stops it after
            // about 10 minutes; it then resumes from its checkpoint next time.
            log.log("Foreground service refused: ${e.message}")
        }

        File(applicationContext.cacheDir, "job").deleteRecursively() // folder of the first app version
        val jobsRoot = File(applicationContext.cacheDir, "jobs")
        // One job at a time: drop folders of older videos.
        jobsRoot.listFiles()?.filter { it.name != videoId }?.forEach { it.deleteRecursively() }
        val jobDir = File(jobsRoot, videoId)
        val cancellation = Cancellation { isStopped }
        var lastPercent = -1
        var lastStage: Stage? = null
        var keepJobFiles = false

        return try {
            val result = runInterruptible(Dispatchers.Default) {
                val client = OkHttpClient.Builder()
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .build()
                val decoder = AudioDecoder { input, rate, sink, c ->
                    try {
                        MediaCodecDecoder().decode(input, rate, sink, c)
                    } catch (e: OperationCancelledException) {
                        throw e
                    } catch (e: Exception) {
                        throw DecodeException(e)
                    }
                }
                val pipeline = VocalExtractionPipeline(
                    decoder = decoder,
                    spec = spec,
                    modelFactory = { OnnxSpectrumModel(models.fileFor(spec), spec, inference) },
                    jobDir = jobDir,
                    log = log,
                )
                val fetcher = YoutubeAudioFetcher(client)
                pipeline.runFromYoutube(fetcher, url, quality, cancellation) { p ->
                    val percent = (p.fraction * 100).roundToInt()
                    if (percent != lastPercent || p.stage != lastStage) {
                        lastPercent = percent
                        lastStage = p.stage
                        report(p, percent)
                    }
                }
            }

            setProgress(workDataOf(KEY_STAGE to STAGE_SAVING, KEY_PERCENT to 100))
            val saved = try {
                Mp3Saver.save(applicationContext, result.mp3, result.title)
            } catch (e: Exception) {
                throw StorageException(e)
            }
            log.log("Saved as ${saved.displayName}")
            notifyResult(applicationContext.getString(R.string.notif_done, saved.displayName), true)
            Result.success(
                workDataOf(
                    KEY_FILE_NAME to saved.displayName,
                    KEY_FILE_URI to saved.uri.toString(),
                    KEY_TITLE to result.title,
                ),
            )
        } catch (t: Throwable) {
            if (isStopped) {
                val byUser = stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP
                log.log(if (byUser) "Stopped by the user" else "Stopped by Android: ${stopReasonName(stopReason)}; will resume from the last checkpoint")
                // Android's stop: keep the files so the next run continues from the checkpoint.
                keepJobFiles = !byUser
                failure(ExtractionError.CANCELLED, "")
            } else {
                log.log("Failed: ${t.javaClass.simpleName}: ${t.message}")
                val (error, detail) = ExtractionError.from(t)
                if (error != ExtractionError.CANCELLED) notifyResult(error.message(applicationContext, detail), false)
                failure(error, detail)
            }
        } finally {
            if (!keepJobFiles) jobDir.deleteRecursively()
            // A progress update can land just after Android stopped the job; do not leave
            // a frozen "in progress" notification behind.
            if (isStopped) cancelProgressNotification()
        }
    }

    private fun report(p: PipelineProgress, percent: Int) {
        if (isStopped) return
        setProgressAsync(
            workDataOf(
                KEY_STAGE to p.stage.name,
                KEY_PERCENT to percent,
                KEY_CHUNKS_DONE to p.chunksDone,
                KEY_CHUNKS_TOTAL to p.chunksTotal,
                KEY_ETA to p.etaSeconds,
            ),
        )
        val text = stageText(applicationContext, p.stage.name, p.chunksDone, p.chunksTotal)
        applicationContext.getSystemService(NotificationManager::class.java)
            ?.notify(Notifications.PROGRESS_ID, Notifications.progress(applicationContext, text, percent, cancelIntent()))
    }

    private fun cancelProgressNotification() {
        applicationContext.getSystemService(NotificationManager::class.java)?.cancel(Notifications.PROGRESS_ID)
    }

    private fun cancelIntent() = WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)

    private fun foregroundInfo(text: String, percent: Int): ForegroundInfo {
        val notification = Notifications.progress(applicationContext, text, percent, cancelIntent())
        // Android 14+: "special use" has no daily time limit (dataSync and mediaProcessing are
        // capped at 6 hours a day on Android 15). Fine for an app that is not on Google Play.
        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        return ForegroundInfo(Notifications.PROGRESS_ID, notification, type)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo(applicationContext.getString(R.string.stage_queued), 0)

    private fun notifyResult(text: String, success: Boolean) {
        try {
            applicationContext.getSystemService(NotificationManager::class.java)
                ?.notify(Notifications.RESULT_ID, Notifications.result(applicationContext, text, success))
        } catch (_: SecurityException) {
            // Notifications not allowed: the app screen still shows the result.
        }
    }

    private fun failure(error: ExtractionError, detail: String) =
        Result.failure(workDataOf(KEY_ERROR to error.name, KEY_ERROR_DETAIL to detail))

    companion object {
        const val UNIQUE_NAME = "vocal-extraction"
        const val KEY_URL = "url"
        const val KEY_FAST = "fast"
        const val KEY_MODEL = "model"
        const val KEY_STAGE = "stage"
        const val KEY_PERCENT = "percent"
        const val KEY_CHUNKS_DONE = "chunksDone"
        const val KEY_CHUNKS_TOTAL = "chunksTotal"
        const val KEY_ETA = "etaSeconds"
        const val KEY_FILE_NAME = "fileName"
        const val KEY_FILE_URI = "fileUri"
        const val KEY_TITLE = "title"
        const val KEY_ERROR = "error"
        const val KEY_ERROR_DETAIL = "errorDetail"
        const val STAGE_SAVING = "SAVING"

        fun start(context: Context, url: String, fast: Boolean, model: MdxModelSpec) {
            val request = OneTimeWorkRequestBuilder<ExtractionWorker>()
                .setInputData(workDataOf(KEY_URL to url, KEY_FAST to fast, KEY_MODEL to model.fileName))
                .build()
            // One job at a time: a second tap while one runs does nothing.
            WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.KEEP, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
        }

        fun stageText(context: Context, stage: String?, done: Int, total: Int): String = when (stage) {
            Stage.FETCHING_INFO.name -> context.getString(R.string.stage_fetching_info)
            Stage.DOWNLOADING.name -> context.getString(R.string.stage_downloading)
            Stage.DECODING.name -> context.getString(R.string.stage_decoding)
            Stage.SEPARATING.name -> context.getString(R.string.stage_separating, done, total)
            Stage.ENCODING.name -> context.getString(R.string.stage_encoding)
            STAGE_SAVING -> context.getString(R.string.stage_saving)
            else -> context.getString(R.string.stage_queued)
        }

        /** Names of WorkManager's stop reasons (the same numbers as Android's JobParameters). */
        fun stopReasonName(reason: Int): String = when (reason) {
            1 -> "cancelled"
            2 -> "preempted by another job"
            3 -> "time limit"
            4 -> "device state (doze or battery saver)"
            5 -> "battery low"
            10 -> "background quota"
            11 -> "background restriction"
            12 -> "app standby"
            13 -> "stopped from settings"
            14 -> "system processing"
            15 -> "estimated launch time changed"
            16 -> "foreground service time limit"
            else -> "code $reason"
        }
    }
}
