package com.ahmed.vocalextractor.settings

import android.content.Context
import com.ahmed.vocalextractor.core.separation.CpuInfo
import com.ahmed.vocalextractor.core.separation.InferenceBackend
import com.ahmed.vocalextractor.core.separation.InferenceConfig

/** Small persistent settings: the engine picked by the speed test and its result. */
class AppSettings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** The engine the jobs use. Until a speed test runs: CPU with one thread per big core. */
    var inference: InferenceConfig
        get() = InferenceConfig.decode(prefs.getString(KEY_INFERENCE, null)) ?: defaultInference()
        set(value) = prefs.edit().putString(KEY_INFERENCE, value.encode()).apply()

    /** Seconds per chunk measured for [inference], or -1 if no speed test has run. */
    var measuredSecondsPerChunk: Float
        get() = prefs.getFloat(KEY_SECONDS, -1f)
        set(value) = prefs.edit().putFloat(KEY_SECONDS, value).apply()

    /** One line per engine from the last speed test, for the screen and the diagnostics log. */
    var speedTestSummary: String
        get() = prefs.getString(KEY_SUMMARY, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SUMMARY, value).apply()

    /**
     * Set just before NNAPI is tried and cleared after. If it is still set when the app starts,
     * the phone's NNAPI driver crashed the app, so the speed test leaves NNAPI out from then on.
     */
    var nnapiTestInProgress: Boolean
        get() = prefs.getBoolean(KEY_NNAPI_TESTING, false)
        set(value) {
            prefs.edit().putBoolean(KEY_NNAPI_TESTING, value).commit() // commit: must be on disk before a possible crash
        }

    var nnapiCrashed: Boolean
        get() = prefs.getBoolean(KEY_NNAPI_CRASHED, false)
        set(value) = prefs.edit().putBoolean(KEY_NNAPI_CRASHED, value).apply()

    /** Engines the speed test tries, plain CPU first (it is the reference). */
    fun speedTestCandidates(): List<InferenceConfig> {
        val big = CpuInfo.bigCores()
        val all = CpuInfo.cores
        return buildList {
            add(InferenceConfig(InferenceBackend.CPU, big))
            if (all > big) add(InferenceConfig(InferenceBackend.CPU, all))
            add(InferenceConfig(InferenceBackend.XNNPACK, big))
            if (!nnapiCrashed) add(InferenceConfig(InferenceBackend.NNAPI_FP16, big))
        }
    }

    /** Call once at app start: turns a crash during the NNAPI test into a permanent skip. */
    fun recoverFromCrashedSpeedTest() {
        if (nnapiTestInProgress) {
            nnapiCrashed = true
            nnapiTestInProgress = false
            if (inference.backend == InferenceBackend.NNAPI_FP16) inference = defaultInference()
        }
    }

    companion object {
        private const val KEY_INFERENCE = "inference"
        private const val KEY_SECONDS = "secondsPerChunk"
        private const val KEY_SUMMARY = "speedTestSummary"
        private const val KEY_NNAPI_TESTING = "nnapiTesting"
        private const val KEY_NNAPI_CRASHED = "nnapiCrashed"

        fun defaultInference() = InferenceConfig(InferenceBackend.CPU, CpuInfo.bigCores())
    }
}
