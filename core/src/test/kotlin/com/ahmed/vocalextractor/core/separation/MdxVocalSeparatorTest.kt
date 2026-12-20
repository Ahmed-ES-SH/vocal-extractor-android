package com.ahmed.vocalextractor.core.separation

import com.ahmed.vocalextractor.core.CollectingSink
import com.ahmed.vocalextractor.core.TestSignals
import com.ahmed.vocalextractor.core.audio.StereoFloatReader
import com.ahmed.vocalextractor.core.audio.StereoFloatWriter
import com.ahmed.vocalextractor.core.pipeline.Cancellation
import com.ahmed.vocalextractor.core.pipeline.OperationCancelledException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Checks the chunking, overlap and stitching with stand-in models (no network file needed). */
class MdxVocalSeparatorTest {
    private val spec = MdxModelSpec.KIM_VOCAL_2

    /** Returns the input spectrum unchanged, so the separator should give back the song. */
    private class IdentityModel : SpectrumModel {
        var runs = 0
        override fun run(input: FloatArray, output: FloatArray) {
            runs++
            System.arraycopy(input, 0, output, 0, input.size)
        }
        override fun close() = Unit
    }

    private fun stage(l: FloatArray, r: FloatArray): Pair<File, Float> {
        val f = File.createTempFile("mix", ".f32")
        f.deleteOnExit()
        val w = StereoFloatWriter(f)
        w.use { it.write(l, r, 0, l.size) }
        return f to w.peak
    }

    private fun runIdentity(frames: Int, quality: SeparationQuality, amplitude: Float = 0.5f, spec: MdxModelSpec = this.spec) {
        val (l, r) = TestSignals.music(frames, amplitude = amplitude)
        val (file, peak) = stage(l, r)
        val model = IdentityModel()
        val sep = MdxVocalSeparator(spec, model, quality)
        val sink = CollectingSink()
        val progress = ArrayList<Pair<Int, Int>>()
        StereoFloatReader(file).use { reader ->
            sep.separate(reader, peak, sink, progress = { d, t, _ -> progress += d to t })
        }
        file.delete()

        assertEquals("$quality frames=$frames output length", frames, sink.frames)
        val expectedRuns = sep.plan.chunkCount(frames.toLong())
        assertEquals("model runs", expectedRuns, model.runs)
        assertEquals((1..expectedRuns).map { it to expectedRuns }, progress)

        assertTrue(sink.left().all { it.isFinite() } && sink.right().all { it.isFinite() })
        // A tone needs some length to be a tone; very short clips are only checked for length.
        // The song's first and last moments start from/stop to silence, which the STFT
        // (and the zeroed lowest bins) smear a little, as in UVR. Inside, it must be exact.
        if (frames >= 44_100) {
            val edge = 4_096
            val snrL = TestSignals.snrDb(l, sink.left(), edge, frames - edge)
            val snrR = TestSignals.snrDb(r, sink.right(), edge, frames - edge)
            assertTrue("$quality frames=$frames inner SNR L $snrL", snrL > 60)
            assertTrue("$quality frames=$frames inner SNR R $snrR", snrR > 60)
            val whole = TestSignals.snrDb(l, sink.left())
            assertTrue("$quality frames=$frames whole SNR $whole", whole > 45)
        }
    }

    @Test
    fun identityModelGivesBackTheSongForAnyLength() {
        for (spec in MdxModelSpec.ALL) {
            val chunk = spec.chunkSize
            for (quality in SeparationQuality.values()) {
                val step = ChunkPlan.create(quality, chunk, spec.trim).step
                // shorter than a chunk, exactly a chunk, around step boundaries, several chunks
                for (frames in intArrayOf(1, 777, 44_100, chunk - spec.trim, chunk, step, step + 1, 3 * step - spec.trim, 3 * step + 17)) {
                    runIdentity(frames, quality, spec = spec)
                }
            }
        }
    }

    @Test
    fun loudMixIsNormalisedForTheModelAndRestoredAfter() {
        // Peak 1.6: the model sees it scaled to 0.9, the output is scaled back.
        val (l, r) = TestSignals.music(100_000, amplitude = 3f)
        val (file, peak) = stage(l, r)
        assertTrue("peak $peak", peak > 1.2f)
        var maxSeen = 0f
        val probe = object : SpectrumModel {
            val stft = com.ahmed.vocalextractor.core.audio.Stft(spec.nFft, spec.hop, spec.dimF, spec.dimT)
            override fun run(input: FloatArray, output: FloatArray) {
                System.arraycopy(input, 0, output, 0, input.size)
                val a = FloatArray(stft.chunkSize)
                val b = FloatArray(stft.chunkSize)
                stft.synthesize(input, a, b, 0)
                for (v in a) maxSeen = maxOf(maxSeen, kotlin.math.abs(v))
                for (v in b) maxSeen = maxOf(maxSeen, kotlin.math.abs(v))
            }
            override fun close() = Unit
        }
        val sink = CollectingSink()
        StereoFloatReader(file).use { MdxVocalSeparator(spec, probe, SeparationQuality.STANDARD).separate(it, peak, sink) }
        file.delete()
        assertTrue("model input peak $maxSeen", maxSeen <= 0.91f)
        val snr = TestSignals.snrDb(l, sink.left())
        assertTrue("SNR $snr", snr > 55)
    }

    @Test
    fun cancellationStopsBetweenChunks() {
        val (l, r) = TestSignals.music(spec.chunkSize * 3)
        val (file, peak) = stage(l, r)
        val model = IdentityModel()
        var cancelled = false
        val cancellation = Cancellation { cancelled }
        try {
            StereoFloatReader(file).use {
                MdxVocalSeparator(spec, model, SeparationQuality.FAST).separate(it, peak, CollectingSink(), cancellation, progress = { done, _, _ ->
                    if (done == 2) cancelled = true
                })
            }
            throw AssertionError("expected cancellation")
        } catch (e: OperationCancelledException) {
            assertEquals(2, model.runs)
        } finally {
            file.delete()
        }
    }

    @Test
    fun resumingFromAnyCheckpointGivesTheSameOutput() {
        for (quality in SeparationQuality.values()) {
            val step = ChunkPlan.create(quality, spec.chunkSize, spec.trim).step
            val frames = 4 * step + 1234
            val (l, r) = TestSignals.music(frames)
            val (file, peak) = stage(l, r)

            // Uninterrupted run, keeping a copy of every checkpoint.
            val full = CollectingSink()
            val states = ArrayList<SeparationState>()
            StereoFloatReader(file).use { reader ->
                MdxVocalSeparator(spec, IdentityModel(), quality).separate(
                    reader, peak, full,
                    checkpoint = { s ->
                        states += SeparationState(s.nextChunk, s.emittedFrames, s.accL.copyOf(), s.accR.copyOf(), s.weightSum.copyOf())
                    },
                )
            }
            val total = ChunkPlan.create(quality, spec.chunkSize, spec.trim).chunkCount(frames.toLong())
            assertEquals(total, states.size)

            for (state in states.dropLast(1)) {
                val model = IdentityModel()
                val rest = CollectingSink()
                StereoFloatReader(file).use { reader ->
                    MdxVocalSeparator(spec, model, quality).separate(reader, peak, rest, resume = state)
                }
                assertEquals("$quality resume at ${state.nextChunk}: model runs", total - state.nextChunk, model.runs)
                assertEquals(frames.toLong(), state.emittedFrames + rest.frames)
                val fl = full.left()
                val rl = rest.left()
                for (i in 0 until rest.frames) {
                    assertEquals("$quality resume at ${state.nextChunk}, frame $i", fl[(state.emittedFrames + i).toInt()], rl[i], 0f)
                }
            }
            file.delete()
        }
    }

    @Test
    fun checkpointFileRoundTripsAndRejectsOtherLayouts() {
        val plan = ChunkPlan.create(SeparationQuality.STANDARD, spec.chunkSize, spec.trim)
        val f = File.createTempFile("ckpt", ".bin")
        val store = SeparationCheckpointFile(f)
        val a = FloatArray(plan.chunkSize) { it * 0.5f }
        val b = FloatArray(plan.chunkSize) { -it.toFloat() }
        val c = FloatArray(plan.chunkSize) { 1f }
        store.save(SeparationState(7, 123_456, a, b, c), plan, 9_999_999)
        val back = store.load(plan, 9_999_999)!!
        assertEquals(7, back.nextChunk)
        assertEquals(123_456L, back.emittedFrames)
        assertTrue(back.accL.contentEquals(a) && back.accR.contentEquals(b) && back.weightSum.contentEquals(c))
        assertEquals(null, store.load(plan, 9_999_998))
        assertEquals(null, store.load(ChunkPlan.create(SeparationQuality.FAST, spec.chunkSize, spec.trim), 9_999_999))
        f.writeBytes(f.readBytes().copyOf(100)) // cut short, as after a crash during writing
        assertEquals(null, store.load(plan, 9_999_999))
        f.delete()
    }

    @Test
    fun cancelStopsARunningModelQuickly() {
        val (l, r) = TestSignals.music(spec.chunkSize * 2)
        val (file, peak) = stage(l, r)
        var cancelled = false
        val slow = object : SpectrumModel {
            @Volatile var aborted = false
            override fun run(input: FloatArray, output: FloatArray) {
                val until = System.currentTimeMillis() + 30_000
                while (System.currentTimeMillis() < until) {
                    if (aborted) throw ModelAbortedException()
                    Thread.sleep(10)
                }
            }
            override fun abort() { aborted = true }
            override fun close() = Unit
        }
        Thread { Thread.sleep(300); cancelled = true }.start()
        val t = System.currentTimeMillis()
        try {
            StereoFloatReader(file).use {
                MdxVocalSeparator(spec, slow, SeparationQuality.FAST).separate(it, peak, CollectingSink(), { cancelled })
            }
            throw AssertionError("expected cancellation")
        } catch (e: OperationCancelledException) {
            assertTrue("took ${System.currentTimeMillis() - t} ms", System.currentTimeMillis() - t < 3_000)
        } finally {
            file.delete()
        }
    }
}
