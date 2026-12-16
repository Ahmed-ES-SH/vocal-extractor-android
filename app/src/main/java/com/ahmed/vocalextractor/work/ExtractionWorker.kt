package com.ahmed.vocalextractor.work

import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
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
import com.ahmed.vocalextractor.core.separation.OnnxSpectrumModel
import com.ahmed.vocalextractor.core.separation.SeparationQuality
import com.ahmed.vocalextractor.core.youtube.YoutubeAudioFetcher
import com.ahmed.vocalextractor.model.ModelManager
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
 */
class ExtractionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val url = inputData.getString(KEY_URL) ?: return failure(ExtractionError.INVALID_URL, "")
        val quality = if (inputData.getBoolean(KEY_FAST, false)) SeparationQuality.FAST else SeparationQuality.STANDARD
        val models = ModelManager(applicationContext)
        if (!models.isReady()) return failure(ExtractionError.MODEL_MISSING, "")

        try {
            setForeground(foregroundInfo(applicationContext.getString(R.string.stage_fetching_info), 0))
        } catch (e: IllegalStateException) {
            // Android may refuse a foreground service if the app is already in the background;
            // the job still runs, it is just more likely to be stopped by the system.
        }

        val workDir = File(applicationContext.cacheDir, "job").apply { deleteRecursively(); mkdirs() }
        val cancellation = Cancellation { isStopped }
        var lastPercent = -1
        var lastStage: Stage? = null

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
                    spec = models.spec,
                    // 4 threads = the four big cores of the Dimensity 7400.
                    modelFactory = { OnnxSpectrumModel(models.modelFile, models.spec, threads = 4) },
                    workDir = workDir,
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
            notifyResult(applicationContext.getString(R.string.notif_done, saved.displayName), true)
            Result.success(
                workDataOf(
                    KEY_FILE_NAME to saved.displayName,
                    KEY_FILE_URI to saved.uri.toString(),
                    KEY_TITLE to result.title,
                ),
            )
        } catch (t: Throwable) {
            val (error, detail) = ExtractionError.from(if (isStopped) OperationCancelledException() else t)
            if (error != ExtractionError.CANCELLED) notifyResult(error.message(applicationContext, detail), false)
            failure(error, detail)
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun report(p: PipelineProgress, percent: Int) {
        setProgressAsync(
            workDataOf(
                KEY_STAGE to p.stage.name,
                KEY_PERCENT to percent,
                KEY_CHUNKS_DONE to p.chunksDone,
                KEY_CHUNKS_TOTAL to p.chunksTotal,
            ),
        )
        val text = stageText(applicationContext, p.stage.name, p.chunksDone, p.chunksTotal)
        applicationContext.getSystemService(NotificationManager::class.java)
            ?.notify(Notifications.PROGRESS_ID, Notifications.progress(applicationContext, text, percent, cancelIntent()))
    }

    private fun cancelIntent() = WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)

    private fun foregroundInfo(text: String, percent: Int): ForegroundInfo {
        val notification = Notifications.progress(applicationContext, text, percent, cancelIntent())
        val type = if (Build.VERSION.SDK_INT >= 35) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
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
        const val KEY_STAGE = "stage"
        const val KEY_PERCENT = "percent"
        const val KEY_CHUNKS_DONE = "chunksDone"
        const val KEY_CHUNKS_TOTAL = "chunksTotal"
        const val KEY_FILE_NAME = "fileName"
        const val KEY_FILE_URI = "fileUri"
        const val KEY_TITLE = "title"
        const val KEY_ERROR = "error"
        const val KEY_ERROR_DETAIL = "errorDetail"
        const val STAGE_SAVING = "SAVING"

        fun start(context: Context, url: String, fast: Boolean) {
            val request = OneTimeWorkRequestBuilder<ExtractionWorker>()
                .setInputData(workDataOf(KEY_URL to url, KEY_FAST to fast))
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
            STAGE_SAVING -> context.getString(R.string.stage_saving)
            else -> context.getString(R.string.stage_queued)
        }
    }
}

