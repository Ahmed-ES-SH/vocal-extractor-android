package com.ahmed.vocalextractor.work

import android.content.Context
import com.ahmed.vocalextractor.R
import com.ahmed.vocalextractor.core.pipeline.DurationCheck
import com.ahmed.vocalextractor.core.pipeline.DurationRejectedException
import com.ahmed.vocalextractor.core.pipeline.OperationCancelledException
import com.ahmed.vocalextractor.core.youtube.YoutubeException
import java.io.IOException

/** Why a job failed, in a form that fits in WorkManager's output data. */
enum class ExtractionError {
    TOO_LONG, LIVE, UNKNOWN_LENGTH, INVALID_URL, UNAVAILABLE, NO_AUDIO, NETWORK, DECODE,
    MODEL_MISSING, STORAGE, OUT_OF_MEMORY, CANCELLED, OTHER;

    companion object {
        fun from(t: Throwable): Pair<ExtractionError, String> = when (t) {
            is DurationRejectedException -> when (val c = t.check) {
                is DurationCheck.TooLong -> TOO_LONG to c.seconds.toString()
                DurationCheck.Live -> LIVE to ""
                else -> UNKNOWN_LENGTH to ""
            }
            is YoutubeException -> when (t.reason) {
                YoutubeException.Reason.INVALID_URL -> INVALID_URL to ""
                YoutubeException.Reason.UNAVAILABLE -> UNAVAILABLE to (t.message ?: "")
                YoutubeException.Reason.NO_AUDIO -> NO_AUDIO to ""
                YoutubeException.Reason.DOWNLOAD_FAILED -> NETWORK to (t.cause?.message ?: t.message ?: "")
            }
            is OperationCancelledException -> CANCELLED to ""
            is OutOfMemoryError -> OUT_OF_MEMORY to ""
            is DecodeException -> DECODE to (t.cause?.message ?: t.message ?: "")
            is StorageException -> STORAGE to (t.cause?.message ?: t.message ?: "")
            is IOException -> NETWORK to (t.message ?: t.javaClass.simpleName)
            else -> OTHER to (t.message ?: t.javaClass.simpleName)
        }
    }

    fun message(context: Context, detail: String): String = when (this) {
        TOO_LONG -> context.getString(R.string.error_too_long, formatDuration(detail.toLongOrNull() ?: 0))
        LIVE -> context.getString(R.string.error_live)
        UNKNOWN_LENGTH -> context.getString(R.string.error_unknown_length)
        INVALID_URL -> context.getString(R.string.error_invalid_url)
        UNAVAILABLE -> context.getString(R.string.error_unavailable, detail)
        NO_AUDIO -> context.getString(R.string.error_no_audio)
        NETWORK -> context.getString(R.string.error_network, detail)
        DECODE -> context.getString(R.string.error_decode, detail)
        MODEL_MISSING -> context.getString(R.string.error_model_missing)
        STORAGE -> context.getString(R.string.error_storage, detail)
        OUT_OF_MEMORY -> context.getString(R.string.error_out_of_memory)
        CANCELLED -> context.getString(R.string.error_cancelled)
        OTHER -> context.getString(R.string.error_other, detail)
    }
}

/** Wraps a failure while decoding, so it is not reported as a network problem. */
class DecodeException(cause: Throwable) : IOException(cause.message, cause)

/** Wraps a failure while saving to Music. */
class StorageException(cause: Throwable) : IOException(cause.message, cause)

fun formatDuration(seconds: Long): String = "%d:%02d".format(seconds / 60, seconds % 60)
