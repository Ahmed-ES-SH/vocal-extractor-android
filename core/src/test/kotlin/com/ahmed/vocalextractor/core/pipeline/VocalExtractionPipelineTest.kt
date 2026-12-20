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
        assertEquals(Stage.ENCODING, events.last().stage)
        val lastSep = events.last { it.stage == Stage.SEPARATING }
        assertEquals(lastSep.chunksTotal, lastSep.chunksDone)
        assertEquals(0L, lastSep.etaSeconds)
        assertTrue("vocals staging must be deleted", work.listFiles()!!.none { it.name.endsWith(".f32") })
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
        assertFalse(File(work, "job.properties").exists())
        assertFalse(File(work, "vocals.mp3").exists())
    }

    private class CountingHalfModel(val counter: IntArray) : SpectrumModel {
        override fun run(input: FloatArray, output: FloatArray) {
            counter[0]++
            for (i in input.indices) output[i] = input[i] * 0.5f
        }
        override fun close() = Unit
    }

    @Test
    fun stoppedJobResumesWhereItStoppedAndGivesTheSameMp3() {
        val (l, r) = TestSignals.music(44_100 * 20)
        val wav = tmp.newFile("in.wav")
        WavDecoder.write(wav, l, r, 44_100)

        // Reference: one uninterrupted run.
        val refRuns = IntArray(1)
        val ref = VocalExtractionPipeline(WavDecoder(), spec, { CountingHalfModel(refRuns) }, tmp.newFolder("ref"))
            .runFromFile(wav, "T", SeparationQuality.STANDARD, Cancellation.NONE) {}
        val refBytes = ref.mp3.readBytes()

        // Same job, stopped after 3 chunks (as when Android stops the worker)...
        val work = tmp.newFolder("work")
        val runs = IntArray(1)
        var cancel = false
        try {
            VocalExtractionPipeline(WavDecoder(), spec, { CountingHalfModel(runs) }, work)
                .runFromFile(wav, "T", SeparationQuality.STANDARD, { cancel }) {
                    if (it.stage == Stage.SEPARATING && it.chunksDone == 3) cancel = true
                }
            throw AssertionError("expected cancellation")
        } catch (e: OperationCancelledException) {
            // expected
        }
        assertTrue("decoded audio is kept for the resume", File(work, "mix.f32").exists())
        assertTrue(File(work, "separation-Kim_Vocal_2-STANDARD.ckpt").exists())
        assertEquals(3, runs[0])

        // ...then run again on the same folder: decoding is skipped and separation continues.
        val events = ArrayList<PipelineProgress>()
        val result = VocalExtractionPipeline(WavDecoder(), spec, { CountingHalfModel(runs) }, work)
            .runFromFile(File("/does/not/exist.wav"), "T", SeparationQuality.STANDARD, Cancellation.NONE) { events += it }
        assertTrue(events.none { it.stage == Stage.DECODING })
        // The chunk that was running when it stopped is run again; nothing before it.
        assertEquals(refRuns[0] + 1, runs[0])
        assertTrue("resumed MP3 must equal the uninterrupted one", refBytes.contentEquals(result.mp3.readBytes()))
    }

    @Test
    fun jobStoppedDuringEncodingSkipsSeparationOnResume() {
        val (l, r) = TestSignals.music(44_100 * 12)
        val wav = tmp.newFile("in.wav")
        WavDecoder.write(wav, l, r, 44_100)
        val work = tmp.newFolder("work")
        val runs = IntArray(1)
        var cancel = false
        try {
            VocalExtractionPipeline(WavDecoder(), spec, { CountingHalfModel(runs) }, work)
                .runFromFile(wav, "T", SeparationQuality.FAST, { cancel }) {
                    if (it.stage == Stage.ENCODING && it.fraction > 0.98f) cancel = true
                }
            throw AssertionError("expected cancellation")
        } catch (e: OperationCancelledException) {
            // expected
        }
        val before = runs[0]
        val result = VocalExtractionPipeline(WavDecoder(), spec, { CountingHalfModel(runs) }, work)
            .runFromFile(wav, "T", SeparationQuality.FAST, Cancellation.NONE) {}
        assertEquals("no model runs on resume", before, runs[0])
        assertTrue(result.mp3.length() > 100_000)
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

    @Test
    fun anotherModelOnTheSameSongReusesTheDecodedAudioButNotTheCheckpoint() {
        val (l, r) = TestSignals.music(44_100 * 20)
        val wav = tmp.newFile("in.wav")
        WavDecoder.write(wav, l, r, 44_100)
        val work = tmp.newFolder("work")
        val kimRuns = IntArray(1)
        var cancel = false
        try {
            VocalExtractionPipeline(WavDecoder(), spec, { CountingHalfModel(kimRuns) }, work)
                .runFromFile(wav, "T", SeparationQuality.STANDARD, { cancel }) {
                    if (it.stage == Stage.SEPARATING && it.chunksDone == 3) cancel = true
                }
            throw AssertionError("expected cancellation")
        } catch (e: OperationCancelledException) {
            // expected
        }

        val quick = MdxModelSpec.UVR_MDXNET_3
        val quickRuns = IntArray(1)
        val events = ArrayList<PipelineProgress>()
        val result = VocalExtractionPipeline(WavDecoder(), quick, { CountingHalfModel(quickRuns) }, work)
            .runFromFile(wav, "T", SeparationQuality.STANDARD, Cancellation.NONE) { events += it }
        assertTrue("decoded audio is reused", events.none { it.stage == Stage.DECODING })
        val total = com.ahmed.vocalextractor.core.separation.ChunkPlan
            .create(SeparationQuality.STANDARD, quick.chunkSize, quick.trim).chunkCount(44_100L * 20)
        assertEquals("the quick model starts from the first chunk", total, quickRuns[0])
        assertTrue(result.mp3.length() > 100_000)
    }
}
