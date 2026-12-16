package com.ahmed.vocalextractor.core.separation

import com.ahmed.vocalextractor.core.WavDecoder
import com.ahmed.vocalextractor.core.audio.StereoFloatReader
import com.ahmed.vocalextractor.core.audio.StereoFloatWriter
import com.ahmed.vocalextractor.core.pipeline.Cancellation
import com.ahmed.vocalextractor.core.pipeline.VocalExtractionPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Runs the real Kim Vocal 2 model on a real song. Skipped unless both are given:
 *   ./gradlew :core:test -PmodelPath=/path/Kim_Vocal_2.onnx -PtestAudio=/path/song.wav
 * Writes vocals as raw float32 and MP3 next to the build outputs for listening and comparison.
 */
class RealModelTest {
    private val modelPath = System.getProperty("modelPath")?.takeIf { it.isNotBlank() }
    private val audioPath = System.getProperty("testAudio")?.takeIf { it.isNotBlank() }
    private val spec = MdxModelSpec.KIM_VOCAL_2

    @Test
    fun separatesASongWithTheRealModel() {
        assumeTrue("set -PmodelPath and -PtestAudio to run", modelPath != null && audioPath != null)
        val outDir = File(System.getProperty("testOutputDir") ?: "build/real-model").apply { mkdirs() }
        val mix = File(outDir, "mix.f32")
        val writer = StereoFloatWriter(mix)
        writer.use { WavDecoder().decode(File(audioPath!!), spec.sampleRate, it, Cancellation.NONE) }

        for (quality in SeparationQuality.values()) {
            val raw = File(outDir, "vocals_${quality.name.lowercase()}.f32")
            val started = System.nanoTime()
            var runs = 0
            OnnxSpectrumModel(File(modelPath!!), spec).use { model ->
                StereoFloatReader(mix).use { reader ->
                    StereoFloatWriter(raw).use { out ->
                        MdxVocalSeparator(spec, model, quality).separate(reader, writer.peak, out) { d, _ -> runs = d }
                    }
                }
            }
            val seconds = (System.nanoTime() - started) / 1e9
            val outFrames = raw.length() / 8
            println(
                "REAL MODEL $quality: ${writer.frames} frames in, $outFrames out, $runs model runs, " +
                    "%.1f s total, %.2f s per run".format(seconds, seconds / runs),
            )
            assertEquals(writer.frames, outFrames)
            // Vocals should be quieter than the full mix but not silent.
            val vocalsPeak = StereoFloatReader(raw).use { r ->
                val l = FloatArray(r.frames.toInt()); val rr = FloatArray(r.frames.toInt())
                r.read(0, l.size, l, rr, 0)
                maxOf(l.maxOf { kotlin.math.abs(it) }, rr.maxOf { kotlin.math.abs(it) })
            }
            assertTrue("vocals peak $vocalsPeak", vocalsPeak > 0.01f && vocalsPeak < 2f)
        }

        // Whole pipeline once more, ending in an MP3.
        val result = VocalExtractionPipeline(WavDecoder(), spec, { OnnxSpectrumModel(File(modelPath!!), spec) }, outDir)
            .runFromFile(File(audioPath!!), "test", SeparationQuality.STANDARD, Cancellation.NONE) {}
        println("REAL MODEL pipeline MP3: ${result.mp3.length()} bytes, %.1f s".format(result.durationSeconds))
        assertTrue(result.mp3.length() > 10_000)
        mix.delete()
    }
}
