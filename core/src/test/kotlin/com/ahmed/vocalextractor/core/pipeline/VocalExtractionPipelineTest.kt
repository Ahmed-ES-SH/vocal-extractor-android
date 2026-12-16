package com.ahmed.vocalextractor.core.pipeline

import com.ahmed.vocalextractor.core.TestSignals
import com.ahmed.vocalextractor.core.WavDecoder
import com.ahmed.vocalextractor.core.separation.MdxModelSpec
import com.ahmed.vocalextractor.core.separation.SeparationQuality
import com.ahmed.vocalextractor.core.separation.SpectrumModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VocalExtractionPipelineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val spec = MdxModelSpec.KIM_VOCAL_2

    private class HalfModel : SpectrumModel {
        override fun run(input: FloatArray, output: FloatArray) {
            for (i in input.indices) output[i] = input[i] * 0.5f
        }
        override fun close() = Unit
    }

    private fun pipeline(work: File) = VocalExtractionPipeline(WavDecoder(), spec, { HalfModel() }, work)

    @Test
    fun wavAt48kBecomesMp3WithProgressInOrder() {
        val (l, r) = TestSignals.music(48_000 * 8)
        val wav = tmp.newFile("in.wav")
        WavDecoder.write(wav, l, r, 48_000)
        val work = tmp.newFolder("work")
        val events = ArrayList<PipelineProgress>()
        val result = pipeline(work).runFromFile(wav, "Test", SeparationQuality.FAST, Cancellation.NONE) { events += it }

        assertTrue(result.mp3.length() > 100_000)
        assertEquals(8.0, result.durationSeconds, 0.01)
        assertFalse("staged mix must be deleted", File(work, "mix.f32").exists())
        // Progress never goes backwards and ends at 100 %.
        for (i in 1 until events.size) assertTrue(events[i].fraction >= events[i - 1].fraction)
        assertEquals(1f, events.last().fraction, 1e-6f)
        assertEquals(Stage.SEPARATING, events.last().stage)
        assertEquals(events.last().chunksTotal, events.last().chunksDone)
    }

    @Test
    fun decodedAudioLongerThanLimitIsRefusedBeforeSeparation() {
        val seconds = 304
        val silence = FloatArray(44_100 * seconds)
        val wav = tmp.newFile("long.wav")
        WavDecoder.write(wav, silence, silence, 44_100)
        val work = tmp.newFolder("work")
        var modelCreated = false
        val p = VocalExtractionPipeline(WavDecoder(), spec, { modelCreated = true; HalfModel() }, work)
        try {
            p.runFromFile(wav, "Long", SeparationQuality.FAST, Cancellation.NONE) {}
            throw AssertionError("expected rejection")
        } catch (e: DurationRejectedException) {
            assertEquals(DurationCheck.TooLong(304, 300), e.check)
        }
        assertFalse(modelCreated)
        assertFalse(File(work, "mix.f32").exists())
        assertFalse(File(work, "vocals.mp3").exists())
    }

    @Test
    fun cancelledJobLeavesNoFiles() {
        val (l, r) = TestSignals.music(44_100 * 20)
        val wav = tmp.newFile("in.wav")
        WavDecoder.write(wav, l, r, 44_100)
        val work = tmp.newFolder("work")
        var cancel = false
        try {
            pipeline(work).runFromFile(wav, "T", SeparationQuality.STANDARD, { cancel }) {
                if (it.stage == Stage.SEPARATING && it.chunksDone == 1) cancel = true
            }
            throw AssertionError("expected cancellation")
        } catch (e: OperationCancelledException) {
            // expected
        }
        assertFalse(File(work, "mix.f32").exists())
        assertFalse(File(work, "vocals.mp3").exists())
    }

    @Test
    fun emptyAudioIsAnError() {
        val wav = tmp.newFile("empty.wav")
        WavDecoder.write(wav, FloatArray(0), FloatArray(0), 44_100)
        try {
            pipeline(tmp.newFolder("work")).runFromFile(wav, "E", SeparationQuality.FAST, Cancellation.NONE) {}
            throw AssertionError("expected failure")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("empty"))
        }
    }
}
