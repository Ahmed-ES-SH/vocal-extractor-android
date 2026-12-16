package com.ahmed.vocalextractor.core.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Streaming windowed-sinc (Kaiser) sample-rate converter for stereo audio.
 *
 * YouTube serves AAC at 44.1 kHz most of the time, but Opus streams are 48 kHz and the model
 * needs 44.1 kHz. Input is pushed with [write]; converted frames go to [sink]. Call [finish]
 * once at the end to flush the tail.
 */
class StreamingResampler(
    val inRate: Int,
    val outRate: Int,
    private val sink: StereoSink,
    private val halfTaps: Int = 32,
) : StereoSink {

    private val cutoff = min(1.0, outRate.toDouble() / inRate) * 0.95
    private val tableResolution = 512
    private val table: FloatArray = buildKernel()

    private var bufL = FloatArray(1 shl 15)
    private var bufR = FloatArray(1 shl 15)
    private var bufStart = 0L   // absolute input index of bufL[0]
    private var bufLen = 0
    private var inTotal = 0L
    private var outIndex = 0L

    private val outL = FloatArray(4096)
    private val outR = FloatArray(4096)
    private var outCount = 0

    override fun write(left: FloatArray, right: FloatArray, offset: Int, count: Int) {
        ensureCapacity(bufLen + count)
        System.arraycopy(left, offset, bufL, bufLen, count)
        System.arraycopy(right, offset, bufR, bufLen, count)
        bufLen += count
        inTotal += count
        produce(final = false)
    }

    /** Flushes the remaining output. No more input may be written afterwards. */
    fun finish() {
        produce(final = true)
        flushOut()
    }

    /** Total output frames for [inputFrames] input frames. */
    fun expectedOutputFrames(inputFrames: Long): Long =
        (inputFrames * outRate + inRate - 1) / inRate

    private fun produce(final: Boolean) {
        val expected = expectedOutputFrames(inTotal)
        while (true) {
            if (final && outIndex >= expected) break
            val num = outIndex * inRate
            val center = num / outRate
            val frac = (num % outRate).toDouble() / outRate
            if (!final && center + halfTaps >= inTotal) break

            var accL = 0.0
            var accR = 0.0
            val first = center - halfTaps + 1
            for (m in 0 until 2 * halfTaps) {
                val idx = first + m
                if (idx < 0 || idx >= inTotal) continue
                val d = abs((idx - center) - frac)
                val h = kernel(d)
                if (h == 0.0) continue
                val b = (idx - bufStart).toInt()
                accL += bufL[b] * h
                accR += bufR[b] * h
            }
            outL[outCount] = accL.toFloat()
            outR[outCount] = accR.toFloat()
            outCount++
            if (outCount == outL.size) flushOut()
            outIndex++
        }
        // Drop input that no future output needs.
        val nextCenter = outIndex * inRate / outRate
        val keepFrom = nextCenter - halfTaps + 1
        val drop = (keepFrom - bufStart).coerceIn(0L, bufLen.toLong()).toInt()
        if (drop > 0) {
            System.arraycopy(bufL, drop, bufL, 0, bufLen - drop)
            System.arraycopy(bufR, drop, bufR, 0, bufLen - drop)
            bufLen -= drop
            bufStart += drop
        }
    }

    private fun flushOut() {
        if (outCount > 0) {
            sink.write(outL, outR, 0, outCount)
            outCount = 0
        }
    }

    private fun ensureCapacity(n: Int) {
        if (n <= bufL.size) return
        var size = bufL.size
        while (size < n) size *= 2
        bufL = bufL.copyOf(size)
        bufR = bufR.copyOf(size)
    }

    private fun kernel(distance: Double): Double {
        if (distance >= halfTaps) return 0.0
        val pos = distance * tableResolution
        val i = pos.toInt()
        val f = pos - i
        return table[i] + (table[i + 1] - table[i]) * f
    }

    private fun buildKernel(): FloatArray {
        val beta = 8.0
        val n = halfTaps * tableResolution
        val i0Beta = besselI0(beta)
        return FloatArray(n + 2) { k ->
            val x = k.toDouble() / tableResolution
            if (x >= halfTaps) return@FloatArray 0f
            val sinc = if (x == 0.0) 1.0 else sin(PI * cutoff * x) / (PI * cutoff * x)
            val r = x / halfTaps
            val window = besselI0(beta * sqrt(1 - r * r)) / i0Beta
            (cutoff * sinc * window).toFloat()
        }
    }

    private fun besselI0(x: Double): Double {
        var sum = 1.0
        var term = 1.0
        val q = x * x / 4
        var k = 1
        while (term > 1e-12 * sum) {
            term *= q / (k.toDouble() * k)
            sum += term
            k++
        }
        return sum
    }
}
