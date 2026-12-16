package com.ahmed.vocalextractor.core.audio

import kotlin.math.PI
import kotlin.math.cos

/**
 * STFT / iSTFT that match `torch.stft(center=True, pad_mode="reflect")` and `torch.istft(center=True)`
 * with a periodic Hann window, laid out the way MDX-Net (UVR) ONNX models expect:
 *
 * spectrum[(channel * 2 + realOrImag) * dimF * dimT + bin * dimT + frame]
 *
 * i.e. a [4, dimF, dimT] tensor: left-real, left-imag, right-real, right-imag.
 * Only the first [dimF] frequency bins are kept; the inverse pads the rest with zeros.
 */
class Stft(
    val nFft: Int,
    val hop: Int,
    val dimF: Int,
    val dimT: Int,
) {
    /** Number of samples per channel that produce exactly [dimT] frames. */
    val chunkSize: Int = hop * (dimT - 1)
    val bins: Int = nFft / 2 + 1
    private val pad = nFft / 2
    private val paddedLength = chunkSize + 2 * pad

    private val window = DoubleArray(nFft) { 0.5 - 0.5 * cos(2.0 * PI * it / nFft) }
    private val fft = RealFft(nFft)

    private val padded = DoubleArray(paddedLength)
    private val frame = DoubleArray(nFft)
    private val specRe = DoubleArray(bins)
    private val specIm = DoubleArray(bins)
    private val ola = DoubleArray(paddedLength)

    /** Sum of squared windows at each output position, used to undo the overlap-add gain. */
    private val envelope: DoubleArray = DoubleArray(paddedLength).also { env ->
        for (t in 0 until dimT) {
            val start = t * hop
            for (n in 0 until nFft) env[start + n] += window[n] * window[n]
        }
    }

    init {
        require(dimF <= bins) { "dimF ($dimF) cannot exceed nFft/2+1 ($bins)" }
        require(chunkSize > pad) { "Chunk is too short for reflect padding" }
    }

    val spectrumSize: Int get() = 4 * dimF * dimT

    /**
     * @param left [chunkSize] samples of the left channel, starting at [offset]
     * @param right [chunkSize] samples of the right channel, starting at [offset]
     * @param out [spectrumSize] floats in model layout
     * @param zeroLowBins number of lowest bins to zero (UVR zeroes 3)
     */
    fun analyze(left: FloatArray, right: FloatArray, offset: Int, out: FloatArray, zeroLowBins: Int = 3) {
        analyzeChannel(left, offset, out, 0)
        analyzeChannel(right, offset, out, 1)
        if (zeroLowBins > 0) {
            for (plane in 0 until 4) {
                val base = plane * dimF * dimT
                java.util.Arrays.fill(out, base, base + zeroLowBins * dimT, 0f)
            }
        }
    }

    private fun analyzeChannel(x: FloatArray, offset: Int, out: FloatArray, channel: Int) {
        // Reflect padding, as torch.stft(center=True) does.
        for (i in 0 until chunkSize) padded[pad + i] = x[offset + i].toDouble()
        for (i in 1..pad) {
            padded[pad - i] = x[offset + i].toDouble()
            padded[pad + chunkSize - 1 + i] = x[offset + chunkSize - 1 - i].toDouble()
        }
        val reBase = (channel * 2) * dimF * dimT
        val imBase = (channel * 2 + 1) * dimF * dimT
        for (t in 0 until dimT) {
            val start = t * hop
            for (n in 0 until nFft) frame[n] = padded[start + n] * window[n]
            fft.forward(frame, specRe, specIm)
            for (f in 0 until dimF) {
                out[reBase + f * dimT + t] = specRe[f].toFloat()
                out[imBase + f * dimT + t] = specIm[f].toFloat()
            }
        }
    }

    /**
     * Inverse of [analyze]. Writes [chunkSize] samples per channel at [offset].
     */
    fun synthesize(spectrum: FloatArray, outLeft: FloatArray, outRight: FloatArray, offset: Int) {
        synthesizeChannel(spectrum, 0, outLeft, offset)
        synthesizeChannel(spectrum, 1, outRight, offset)
    }

    private fun synthesizeChannel(spectrum: FloatArray, channel: Int, out: FloatArray, offset: Int) {
        java.util.Arrays.fill(ola, 0.0)
        val reBase = (channel * 2) * dimF * dimT
        val imBase = (channel * 2 + 1) * dimF * dimT
        for (t in 0 until dimT) {
            for (f in 0 until dimF) {
                specRe[f] = spectrum[reBase + f * dimT + t].toDouble()
                specIm[f] = spectrum[imBase + f * dimT + t].toDouble()
            }
            for (f in dimF until bins) {
                specRe[f] = 0.0
                specIm[f] = 0.0
            }
            fft.inverse(specRe, specIm, frame)
            val start = t * hop
            for (n in 0 until nFft) ola[start + n] += frame[n] * window[n]
        }
        for (i in 0 until chunkSize) {
            val p = pad + i
            val env = envelope[p]
            out[offset + i] = if (env > 1e-11) (ola[p] / env).toFloat() else 0f
        }
    }
}
