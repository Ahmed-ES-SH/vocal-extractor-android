package com.ahmed.vocalextractor.work

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.ahmed.vocalextractor.core.pipeline.JobLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnostics log of the last job (filesDir/logs/last-job.log): timings per chunk, the engine,
 * phone temperature state, whether the app was on screen, and why Android stopped the job.
 * The app can share it as text, which is how a slow or stuck job can be diagnosed.
 */
class JobLogFile(private val context: Context) : JobLog {
    val file = File(context.filesDir, "logs/last-job.log").apply { parentFile?.mkdirs() }
    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var lines = 0

    /** Starts a new log for a new job, or adds a separator when Android restarted the same job. */
    fun begin(attempt: Int) {
        if (attempt == 0 || !file.exists()) file.writeText("")
        log(if (attempt == 0) "=== New job ===" else "=== Job restarted by Android (attempt ${attempt + 1}) ===")
        log("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Runtime.getRuntime().availableProcessors()} cores")
        log("Battery optimisation ignored: ${batteryExempt()}")
    }

    @Synchronized
    override fun log(message: String) {
        lines++
        val extra = if (message.startsWith("Chunk ") && lines % 10 == 0) " | ${state()}" else ""
        file.appendText("${time.format(Date())} $message$extra\n")
    }

    /** Thermal state and whether the app is in front, appended to every 10th line. */
    fun state(): String {
        val pm = context.getSystemService(PowerManager::class.java)
        val thermal = when (pm?.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "none"
            PowerManager.THERMAL_STATUS_LIGHT -> "light"
            PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY, PowerManager.THERMAL_STATUS_SHUTDOWN -> "EMERGENCY"
            else -> "?"
        }
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        val place = when {
            info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "on screen"
            info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "background (service)"
            else -> "background"
        }
        val screenOn = context.getSystemService(PowerManager::class.java)?.isInteractive
        return "heat: $thermal, app: $place, screen on: $screenOn"
    }

    private fun batteryExempt(): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

    fun read(): String = if (file.exists()) file.readText() else ""
}
