package com.ahmed.vocalextractor.core.bench

import com.ahmed.vocalextractor.core.TestSignals
import com.ahmed.vocalextractor.core.audio.Mp3Encoder
import com.ahmed.vocalextractor.core.audio.Stft
import com.ahmed.vocalextractor.core.separation.MdxModelSpec
import com.ahmed.vocalextractor.core.separation.OnnxSpectrumModel
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.OutputStream

class PerfBench {
    @Test
    fun bench() {
        assumeTrue(System.getProperty("bench") != null)
        val spec = MdxModelSpec.KIM_VOCAL_2
        val stft = Stft(spec.nFft, spec.hop, spec.dimF, spec.dimT)
        val (l, r) = TestSignals.music(spec.chunkSize)
        val s = FloatArray(stft.spectrumSize)
        val oL = FloatArray(spec.chunkSize); val oR = FloatArray(spec.chunkSize)
        fun time(name: String, n: Int, f: () -> Unit) {
            repeat(2) { f() }
            val t = System.nanoTime(); repeat(n) { f() }
            println("BENCH $name: %.3f s".format((System.nanoTime() - t) / 1e9 / n))
        }
        time("stft.analyze", 5) { stft.analyze(l, r, 0, s) }
        time("stft.synthesize", 5) { stft.synthesize(s, oL, oR, 0) }
        val step = 195_840
        time("mp3 encode one step", 3) {
            Mp3Encoder(OutputStream.nullOutputStream(), 44_100).use { it.write(l, r, 0, step) }
        }
        val model = System.getProperty("modelPath") ?: return
        for (threads in intArrayOf(1, 4)) {
            OnnxSpectrumModel(File(model), spec, com.ahmed.vocalextractor.core.separation.InferenceConfig(threads = threads)).use { m ->
                val out = FloatArray(stft.spectrumSize)
                time("onnx run threads=$threads", 3) { m.run(s, out) }
            }
        }
    }
}
