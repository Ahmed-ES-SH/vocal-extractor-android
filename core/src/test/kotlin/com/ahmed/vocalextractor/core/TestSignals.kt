package com.ahmed.vocalextractor.core

import com.ahmed.vocalextractor.core.audio.StereoSink
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** Small helpers shared by the tests. */
object TestSignals {

    /** A few sines between 150 Hz and 6 kHz, different on each channel, with a slow fade. */
    fun music(frames: Int, rate: Int = 44_100, amplitude: Float = 0.5f): Pair<FloatArray, FloatArray> {
        val l = FloatArray(frames)
        val r = FloatArray(frames)
        val freqsL = doubleArrayOf(220.0, 523.25, 1318.5, 4186.0)
        val freqsR = doubleArrayOf(164.8, 659.25, 2093.0, 5274.0)
        for (i in 0 until frames) {
            val t = i.toDouble() / rate
            var a = 0.0
            var b = 0.0
            for (k in freqsL.indices) {
                a += sin(2 * PI * freqsL[k] * t + k)
                b += sin(2 * PI * freqsR[k] * t + 2 * k)
            }
            val env = 0.6 + 0.4 * sin(2 * PI * 0.7 * t)
            l[i] = (amplitude * env * a / freqsL.size).toFloat()
            r[i] = (amplitude * env * b / freqsR.size).toFloat()
        }
        return l to r
    }

    /** Signal-to-noise ratio in dB of [actual] against [expected] over [from, to). */
    fun snrDb(expected: FloatArray, actual: FloatArray, from: Int = 0, to: Int = expected.size): Double {
        var sig = 0.0
        var err = 0.0
        for (i in from until to) {
            sig += expected[i].toDouble() * expected[i]
            val d = expected[i].toDouble() - actual[i]
            err += d * d
        }
        if (err == 0.0) return 300.0
        return 10 * log10(sig / err)
    }

    fun rms(x: FloatArray): Double = sqrt(x.sumOf { it.toDouble() * it } / x.size)
}

/** Collects everything written to it. */
class CollectingSink : StereoSink {
    private var l = FloatArray(1024)
    private var r = FloatArray(1024)
    var frames = 0
        private set
    var writes = 0
        private set

    override fun write(left: FloatArray, right: FloatArray, offset: Int, count: Int) {
        writes++
        if (frames + count > l.size) {
            val n = maxOf(l.size * 2, frames + count)
            l = l.copyOf(n)
            r = r.copyOf(n)
        }
        System.arraycopy(left, offset, l, frames, count)
        System.arraycopy(right, offset, r, frames, count)
        frames += count
    }

    fun left(): FloatArray = l.copyOf(frames)
    fun right(): FloatArray = r.copyOf(frames)
}
