package com.ahmed.vocalextractor.core.audio

import com.ahmed.vocalextractor.core.TestSignals
import com.ahmed.vocalextractor.core.separation.MdxModelSpec
import org.junit.Assert.assertTrue
import org.junit.Test

class StftTest {
    private val spec = MdxModelSpec.KIM_VOCAL_2

    @Test
    fun analyzeThenSynthesizeReconstructsTheChunk() {
        val stft = Stft(spec.nFft, spec.hop, spec.dimF, spec.dimT)
        val (l, r) = TestSignals.music(stft.chunkSize)
        val spectrum = FloatArray(stft.spectrumSize)
        stft.analyze(l, r, 0, spectrum, zeroLowBins = 0)
        val outL = FloatArray(stft.chunkSize)
        val outR = FloatArray(stft.chunkSize)
        stft.synthesize(spectrum, outL, outR, 0)
        // Float32 spectra limit this to ~70 dB, far below audibility.
        // The model only sees the first 3072 of 3841 bins (up to ~17.6 kHz); the test signal is below that.
        val snrL = TestSignals.snrDb(l, outL)
        val snrR = TestSignals.snrDb(r, outR)
        assertTrue("left SNR $snrL dB", snrL > 65)
        assertTrue("right SNR $snrR dB", snrR > 65)
    }

    @Test
    fun quickModelStftAlsoReconstructs() {
        val q = MdxModelSpec.UVR_MDXNET_3
        val stft = Stft(q.nFft, q.hop, q.dimF, q.dimT)
        val (l, r) = TestSignals.music(stft.chunkSize)
        val spectrum = FloatArray(stft.spectrumSize)
        stft.analyze(l, r, 0, spectrum, zeroLowBins = 0)
        val outL = FloatArray(stft.chunkSize)
        val outR = FloatArray(stft.chunkSize)
        stft.synthesize(spectrum, outL, outR, 0)
        // 2048 of 3073 bins: up to ~14.7 kHz, above the test signal.
        assertTrue(TestSignals.snrDb(l, outL) > 65)
        assertTrue(TestSignals.snrDb(r, outR) > 65)
    }

    @Test
    fun spectrumLayoutPutsChannelsAndRealImagInModelOrder() {
        val stft = Stft(spec.nFft, spec.hop, spec.dimF, spec.dimT)
        val n = stft.chunkSize
        // Left = cosine, right = silence: only planes 0 and 1 may carry energy.
        val l = FloatArray(n) { kotlin.math.cos(2 * Math.PI * 1000.0 * it / 44_100).toFloat() }
        val r = FloatArray(n)
        val spectrum = FloatArray(stft.spectrumSize)
        stft.analyze(l, r, 0, spectrum)
        val plane = spec.dimF * spec.dimT
        val energy = DoubleArray(4) { p -> (0 until plane).sumOf { val v = spectrum[p * plane + it].toDouble(); v * v } }
        assertTrue(energy[0] + energy[1] > 1.0)
        assertTrue(energy[2] == 0.0 && energy[3] == 0.0)
        // 1 kHz falls in bin 1000 / (44100 / 7680) ≈ 174; frame 128 is in the middle of the chunk.
        val t = 128
        var best = 0
        var bestMag = -1.0
        for (f in 0 until spec.dimF) {
            val re = spectrum[0 * plane + f * spec.dimT + t].toDouble()
            val im = spectrum[1 * plane + f * spec.dimT + t].toDouble()
            val mag = re * re + im * im
            if (mag > bestMag) { bestMag = mag; best = f }
        }
        assertTrue("peak bin $best", best in 173..175)
    }

    @Test
    fun lowestThreeBinsAreZeroedForTheModelLikeUvr() {
        val stft = Stft(spec.nFft, spec.hop, spec.dimF, spec.dimT)
        val (l, r) = TestSignals.music(stft.chunkSize)
        val spectrum = FloatArray(stft.spectrumSize)
        stft.analyze(l, r, 0, spectrum)
        val plane = spec.dimF * spec.dimT
        for (p in 0 until 4) for (f in 0 until 3) for (t in 0 until spec.dimT) {
            assertTrue(spectrum[p * plane + f * spec.dimT + t] == 0f)
        }
    }
}
