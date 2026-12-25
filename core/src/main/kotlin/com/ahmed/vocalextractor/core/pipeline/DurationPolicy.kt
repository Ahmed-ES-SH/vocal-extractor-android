package com.ahmed.vocalextractor.core.pipeline

/** Why a video is refused before anything is downloaded. */
sealed class DurationCheck {
    data object Ok : DurationCheck()
    data class TooLong(val seconds: Long, val maxSeconds: Long) : DurationCheck()
    data object Live : DurationCheck()
    data object Unknown : DurationCheck()
}

/** The app only accepts songs up to [maxSeconds] long (10 minutes by default). */
class DurationPolicy(val maxSeconds: Long = MAX_SECONDS) {

    fun check(durationSeconds: Long, isLive: Boolean): DurationCheck = when {
        isLive -> DurationCheck.Live
        durationSeconds <= 0 -> DurationCheck.Unknown
        durationSeconds > maxSeconds -> DurationCheck.TooLong(durationSeconds, maxSeconds)
        else -> DurationCheck.Ok
    }

    /**
     * Second guard after decoding, in case the metadata was wrong. Allows a little slack
     * because containers often carry a few hundred milliseconds of padding.
     */
    fun checkDecoded(frames: Long, sampleRate: Int): DurationCheck {
        val seconds = frames.toDouble() / sampleRate
        return if (seconds > maxSeconds + DECODE_SLACK_SECONDS) {
            DurationCheck.TooLong(kotlin.math.ceil(seconds).toLong(), maxSeconds)
        } else {
            DurationCheck.Ok
        }
    }

    companion object {
        const val MAX_SECONDS = 10L * 60L
        const val DECODE_SLACK_SECONDS = 2.0
    }
}
