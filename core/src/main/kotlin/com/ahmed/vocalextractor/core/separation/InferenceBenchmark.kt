package com.ahmed.vocalextractor.core.separation

import com.ahmed.vocalextractor.core.audio.Stft
import com.ahmed.vocalextractor.core.pipeline.Cancellation
import java.io.File
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin

/** One measured way of running the model. */
data class BenchmarkResult(
    val config: InferenceConfig,
    /** Time to load the model (includes NNAPI's compilation). */
    val loadMillis: Long,
    /** Time of one model run after a warm-up run, null if it failed. */
    val runMillis: Long?,
    /** How closely its output matches the plain CPU result, in dB (higher is closer). */
    val agreementDb: Double?,
    val error: String? = null,
) {
    /** Fast enough to count and close enough to the CPU result to trust. */
    val usable: Boolean get() = runMillis != null && error == null && (agreementDb ?: MIN_AGREEMENT_DB) >= MIN_AGREEMENT_DB

    companion object {
        /** Half precision normally lands above 40 dB; far below that the backend is computing something else. */
        const val MIN_AGREEMENT_DB = 25.0
    }
}

/**
 * Finds the fastest correct way to run the model on this device: runs one real-sized chunk
 * on each candidate, checks the output against the plain CPU result, and times it.
 */
object InferenceBenchmark {

    /** A model input made from a synthetic, music-like stereo signal. */
    fun sampleInput(spec: MdxModelSpec): FloatArray {
        val stft = Stft(spec.nFft, spec.hop, spec.dimF, spec.dimT)
        val n = stft.chunkSize
        val l = FloatArray(n)
        val r = FloatArray(n)
        val notes = doubleArrayOf(110.0, 220.0, 330.0, 440.0, 659.3, 880.0, 1760.0, 3520.0)
        for (i in 0 until n) {
            val t = i.toDouble() / spec.sampleRate
            var a = 0.0
            var b = 0.0
            for ((k, f) in notes.withIndex()) {
                val env = 0.5 + 0.5 * sin(2 * PI * (0.5 + k * 0.3) * t)
                a += env * sin(2 * PI * f * t * (1 + 0.002 * sin(2 * PI * 5 * t)))
                b += env * sin(2 * PI * f * 1.003 * t + k)
            }
            l[i] = (0.08 * a).toFloat()
            r[i] = (0.08 * b).toFloat()
        }
        val out = FloatArray(stft.spectrumSize)
        stft.analyze(l, r, 0, out)
        return out
    }

    /**
     * Measures [candidates] in order. The first must be [InferenceBackend.CPU]: its output is
     * the reference the others are compared with. [onResult] is called after each one.
     */
    fun run(
        modelFile: File,
        spec: MdxModelSpec,
        candidates: List<InferenceConfig>,
        cancellation: Cancellation = Cancellation.NONE,
        onStart: (InferenceConfig) -> Unit = {},
        onResult: (BenchmarkResult) -> Unit = {},
    ): List<BenchmarkResult> {
        require(candidates.isNotEmpty() && candidates.first().backend == InferenceBackend.CPU)
        val input = sampleInput(spec)
        var reference: FloatArray? = null
        val results = ArrayList<BenchmarkResult>()
        for (config in candidates) {
            cancellation.throwIfCancelled()
            onStart(config)
            val output = FloatArray(input.size)
            val result = try {
                val t0 = System.nanoTime()
                OnnxSpectrumModel(modelFile, spec, config).use { model ->
                    val loadMillis = (System.nanoTime() - t0) / 1_000_000
                    val isReference = reference == null
                    if (!isReference) model.run(input, output) // warm-up (NNAPI and XNNPACK set up on first run)
                    cancellation.throwIfCancelled()
                    val t1 = System.nanoTime()
                    model.run(input, output)
                    val runMillis = (System.nanoTime() - t1) / 1_000_000
                    val agreement = reference?.let { agreementDb(it, output) }
                    if (isReference) reference = output.copyOf()
                    BenchmarkResult(config, loadMillis, runMillis, agreement)
                }
            } catch (e: com.ahmed.vocalextractor.core.pipeline.OperationCancelledException) {
                throw e
            } catch (e: Throwable) {
                if (reference == null) throw e // the plain CPU path must work
                BenchmarkResult(config, 0, null, null, e.message ?: e.javaClass.simpleName)
            }
            results += result
            onResult(result)
        }
        return results
    }

    /** The fastest usable result. */
    fun best(results: List<BenchmarkResult>): BenchmarkResult? =
        results.filter { it.usable }.minByOrNull { it.runMillis!! }

    fun agreementDb(reference: FloatArray, actual: FloatArray): Double {
        var sig = 0.0
        var err = 0.0
        for (i in reference.indices) {
            sig += reference[i].toDouble() * reference[i]
            val d = reference[i].toDouble() - actual[i]
            err += d * d
        }
        if (err == 0.0) return 200.0
        if (sig == 0.0) return 0.0
        return 10 * log10(sig / err)
    }
}

/** Reads the CPU layout from Linux sysfs (works on Android) to pick thread counts. */
object CpuInfo {
    /** Logical CPUs. */
    val cores: Int get() = Runtime.getRuntime().availableProcessors()

    /**
     * Number of cores outside the slowest ("little") cluster, e.g. 4 on a Dimensity 7400
     * (4x Cortex-A78 + 4x Cortex-A55) and 4 on a 1+3+4 layout. If all cores run at the same
     * top speed, all of them count. Falls back to half the cores if sysfs is unreadable.
     */
    fun bigCores(): Int {
        val freqs = (0 until cores).mapNotNull { i ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            }.getOrNull()
        }
        if (freqs.size < 2) return maxOf(1, cores / 2)
        val slowest = freqs.min()
        val faster = freqs.count { it > slowest * 1.05 }
        return if (faster == 0) freqs.size else faster
    }
}
