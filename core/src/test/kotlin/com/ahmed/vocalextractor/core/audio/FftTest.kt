package com.ahmed.vocalextractor.core.audio

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class FftTest {

    private fun naiveDft(re: DoubleArray, im: DoubleArray): Pair<DoubleArray, DoubleArray> {
        val n = re.size
        val oRe = DoubleArray(n)
        val oIm = DoubleArray(n)
        for (k in 0 until n) {
            var sr = 0.0
            var si = 0.0
            for (t in 0 until n) {
                val a = -2 * PI * k * t / n
                sr += re[t] * cos(a) - im[t] * sin(a)
                si += re[t] * sin(a) + im[t] * cos(a)
            }
            oRe[k] = sr
            oIm[k] = si
        }
        return oRe to oIm
    }

    @Test
    fun complexFftMatchesNaiveDftForMixedRadixSizes() {
        val rnd = Random(1)
        // 7680 = 2^9 * 3 * 5 is the model's n_fft; the small sizes exercise each radix.
        for (n in intArrayOf(1, 2, 3, 4, 5, 6, 8, 12, 15, 16, 30, 60, 120, 240, 480, 960)) {
            val re = DoubleArray(n) { rnd.nextDouble(-1.0, 1.0) }
            val im = DoubleArray(n) { rnd.nextDouble(-1.0, 1.0) }
            val (eRe, eIm) = naiveDft(re, im)
            val fft = ComplexFft(n)
            val aRe = re.copyOf()
            val aIm = im.copyOf()
            fft.forward(aRe, aIm)
            for (k in 0 until n) {
                assertEquals("n=$n re[$k]", eRe[k], aRe[k], 1e-9 * n)
                assertEquals("n=$n im[$k]", eIm[k], aIm[k], 1e-9 * n)
            }
            fft.inverse(aRe, aIm)
            for (k in 0 until n) {
                assertEquals(re[k], aRe[k], 1e-12 * n)
                assertEquals(im[k], aIm[k], 1e-12 * n)
            }
        }
    }

    @Test
    fun realFftOfModelSizeMatchesNaiveBinsAndRoundTrips() {
        val n = 7680
        val rnd = Random(2)
        val x = DoubleArray(n) { rnd.nextDouble(-1.0, 1.0) }
        val fft = RealFft(n)
        val re = DoubleArray(fft.bins)
        val im = DoubleArray(fft.bins)
        fft.forward(x, re, im)

        // Check a spread of bins against the definition (a full naive DFT of 7680 is slow).
        for (k in intArrayOf(0, 1, 2, 3, 17, 640, 1999, 3071, 3839, 3840)) {
            var sr = 0.0
            var si = 0.0
            for (t in 0 until n) {
                val a = -2 * PI * k.toLong() * t / n
                sr += x[t] * cos(a)
                si += x[t] * sin(a)
            }
            assertEquals("re[$k]", sr, re[k], 1e-7)
            assertEquals("im[$k]", si, im[k], 1e-7)
        }

        val back = DoubleArray(n)
        fft.inverse(re, im, back)
        var maxErr = 0.0
        for (t in 0 until n) maxErr = maxOf(maxErr, abs(back[t] - x[t]))
        assertEquals(0.0, maxErr, 1e-11)
    }
}
