package com.ahmed.vocalextractor.core.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Mixed-radix complex FFT (radices 2, 3, 4, 5) for sizes whose prime factors are 2, 3 and 5.
 *
 * The MDX-Net vocal model uses n_fft = 7680 (2^9 * 3 * 5), which is not a power of two,
 * so a plain radix-2 FFT does not work. Twiddle factors are precomputed once per size.
 *
 * Not thread-safe: each instance owns scratch buffers. Create one per worker thread.
 */
class ComplexFft(val size: Int) {

    private val factors: IntArray = factorize(size)
    private val cosTable = DoubleArray(size) { cos(2.0 * PI * it / size) }
    private val sinTable = DoubleArray(size) { -sin(2.0 * PI * it / size) } // e^{-i 2 pi k / n}

    private val scratchRe = DoubleArray(size)
    private val scratchIm = DoubleArray(size)
    private val tRe = DoubleArray(MAX_RADIX)
    private val tIm = DoubleArray(MAX_RADIX)

    /** In-place forward transform: X[k] = sum x[n] e^{-2 pi i k n / N}. */
    fun forward(re: DoubleArray, im: DoubleArray) {
        require(re.size >= size && im.size >= size)
        System.arraycopy(re, 0, scratchRe, 0, size)
        System.arraycopy(im, 0, scratchIm, 0, size)
        transform(scratchRe, scratchIm, 0, 1, re, im, 0, size, 0)
    }

    /** In-place inverse transform, scaled by 1/N. */
    fun inverse(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until size) im[i] = -im[i]
        forward(re, im)
        val scale = 1.0 / size
        for (i in 0 until size) {
            re[i] *= scale
            im[i] = -im[i] * scale
        }
    }

    private fun transform(
        inRe: DoubleArray, inIm: DoubleArray, inOffset: Int, inStride: Int,
        outRe: DoubleArray, outIm: DoubleArray, outOffset: Int,
        length: Int, factorIndex: Int,
    ) {
        if (length == 1) {
            outRe[outOffset] = inRe[inOffset]
            outIm[outOffset] = inIm[inOffset]
            return
        }
        val p = factors[factorIndex]
        val m = length / p
        // Sub-transforms of the decimated sequences, written contiguously.
        for (q in 0 until p) {
            transform(
                inRe, inIm, inOffset + q * inStride, inStride * p,
                outRe, outIm, outOffset + q * m, m, factorIndex + 1,
            )
        }
        val twiddleStride = size / length
        val rootStride = size / p
        for (k in 0 until m) {
            // t_q = Y_q[k] * W_length^(q k)
            for (q in 0 until p) {
                val idx = outOffset + q * m + k
                val tw = (q * k * twiddleStride) % size
                val c = cosTable[tw]
                val s = sinTable[tw]
                val r = outRe[idx]
                val i = outIm[idx]
                tRe[q] = r * c - i * s
                tIm[q] = r * s + i * c
            }
            // Small DFT of size p: X[k + s m] = sum_q t_q W_p^(q s)
            for (sIdx in 0 until p) {
                var accRe = 0.0
                var accIm = 0.0
                for (q in 0 until p) {
                    val tw = ((q * sIdx) % p) * rootStride
                    val c = cosTable[tw]
                    val s = sinTable[tw]
                    accRe += tRe[q] * c - tIm[q] * s
                    accIm += tRe[q] * s + tIm[q] * c
                }
                val idx = outOffset + sIdx * m + k
                outRe[idx] = accRe
                outIm[idx] = accIm
            }
        }
    }

    companion object {
        private const val MAX_RADIX = 5

        internal fun factorize(n: Int): IntArray {
            require(n > 0) { "FFT size must be positive" }
            val result = ArrayList<Int>()
            var rest = n
            for (radix in intArrayOf(4, 2, 3, 5)) {
                while (rest % radix == 0) {
                    result += radix
                    rest /= radix
                }
            }
            require(rest == 1) { "FFT size $n has prime factors other than 2, 3 and 5" }
            return result.toIntArray()
        }
    }
}

/**
 * FFT of a real signal of even length [size], computed with a complex FFT of half the size.
 * Output is the one-sided spectrum with size/2 + 1 bins (like numpy.fft.rfft / torch.stft).
 */
class RealFft(val size: Int) {
    init {
        require(size % 2 == 0) { "Real FFT size must be even" }
    }

    private val half = size / 2
    private val fft = ComplexFft(half)
    private val zRe = DoubleArray(half)
    private val zIm = DoubleArray(half)
    // e^{-i pi k / half}
    private val wRe = DoubleArray(half + 1) { cos(PI * it / half) }
    private val wIm = DoubleArray(half + 1) { -sin(PI * it / half) }

    val bins: Int get() = half + 1

    /**
     * @param input real signal, [size] samples
     * @param outRe real parts, [bins] values
     * @param outIm imaginary parts, [bins] values
     */
    fun forward(input: DoubleArray, outRe: DoubleArray, outIm: DoubleArray) {
        for (j in 0 until half) {
            zRe[j] = input[2 * j]
            zIm[j] = input[2 * j + 1]
        }
        fft.forward(zRe, zIm)
        for (k in 0..half) {
            val a = k % half
            val b = (half - k) % half
            val zkRe = zRe[a]
            val zkIm = zIm[a]
            val znRe = zRe[b]
            val znIm = -zIm[b] // conj(Z[N-k])
            val eRe = 0.5 * (zkRe + znRe)
            val eIm = 0.5 * (zkIm + znIm)
            // O = (Z[k] - conj(Z[N-k])) / (2i)
            val dRe = 0.5 * (zkRe - znRe)
            val dIm = 0.5 * (zkIm - znIm)
            val oRe = dIm
            val oIm = -dRe
            outRe[k] = eRe + (wRe[k] * oRe - wIm[k] * oIm)
            outIm[k] = eIm + (wRe[k] * oIm + wIm[k] * oRe)
        }
    }

    /**
     * Inverse of [forward]: one-sided spectrum ([bins] values) back to [size] real samples,
     * including the 1/size scaling (like numpy.fft.irfft). The imaginary parts of bin 0 and
     * bin size/2 are ignored, as irfft does.
     */
    fun inverse(inRe: DoubleArray, inIm: DoubleArray, output: DoubleArray) {
        for (k in 0 until half) {
            val xkRe = inRe[k]
            val xkIm = if (k == 0) 0.0 else inIm[k]
            val nk = half - k
            val xnRe = inRe[nk]
            val xnIm = if (nk == half || nk == 0) 0.0 else -inIm[nk] // conj(X[N-k])
            val eRe = 0.5 * (xkRe + xnRe)
            val eIm = 0.5 * (xkIm + xnIm)
            val dRe = 0.5 * (xkRe - xnRe)
            val dIm = 0.5 * (xkIm - xnIm)
            // O = d * e^{+i pi k / half} = d * conj(w)
            val cRe = wRe[k]
            val cIm = -wIm[k]
            val oRe = dRe * cRe - dIm * cIm
            val oIm = dRe * cIm + dIm * cRe
            // Z = E + i O
            zRe[k] = eRe - oIm
            zIm[k] = eIm + oRe
        }
        fft.inverse(zRe, zIm)
        // z[j] = even[j] + i * odd[j]; the complex inverse already applied the 1/half scaling.
        for (j in 0 until half) {
            output[2 * j] = zRe[j]
            output[2 * j + 1] = zIm[j]
        }
    }
}
