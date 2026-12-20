package com.ahmed.vocalextractor.core.separation

import com.ahmed.vocalextractor.core.audio.StereoFloatReader
import com.ahmed.vocalextractor.core.audio.StereoSink
import com.ahmed.vocalextractor.core.audio.Stft
import com.ahmed.vocalextractor.core.pipeline.Cancellation
import com.ahmed.vocalextractor.core.pipeline.OperationCancelledException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Runs the network on one [4, dimF, dimT] spectrum. */
interface SpectrumModel : AutoCloseable {
    /** Reads [input] (model layout) and writes the predicted spectrum to [output]. */
    fun run(input: FloatArray, output: FloatArray)

    /** Asks a running [run] to stop early; called from another thread when the job is cancelled. */
    fun abort() {}
}

/** Thrown by [SpectrumModel.run] after [SpectrumModel.abort]. */
class ModelAbortedException : RuntimeException("Model run aborted")

/**
 * Everything needed to continue a separation later: the next chunk to run, how many song
 * frames were already written, and the overlap accumulators (which still hold the start of
 * the next output positions). The arrays are live buffers: copy or serialise them right away.
 */
class SeparationState(
    val nextChunk: Int,
    val emittedFrames: Long,
    val accL: FloatArray,
    val accR: FloatArray,
    val weightSum: FloatArray,
)

/** Time spent on the last chunk, for progress estimates and the diagnostics log. */
data class ChunkTiming(
    /** Wall time of the model run. */
    val modelMillis: Long,
    /** Kotlin STFT/iSTFT/output work done next to it on the helper thread. */
    val sideMillis: Long,
    /** Wall time since this call of [MdxVocalSeparator.separate] started. */
    val elapsedMillis: Long,
    /** Chunks run in this call (fewer than done after a resume). */
    val chunksThisRun: Int,
)

/**
 * Streams a song through an MDX-Net vocal model chunk by chunk and writes the vocals to a [StereoSink].
 *
 * Memory stays at a few chunks (~3 MB each) no matter how long the song is: the input is read
 * from a staged float file and finished output is handed to the sink as soon as no later
 * chunk can still add to it.
 *
 * The model runs on the calling thread while a helper thread prepares the next chunk (STFT)
 * and finishes the previous one (iSTFT, overlap-add, output), so the Kotlin work costs no
 * extra time as long as it is faster than the model.
 */
class MdxVocalSeparator(
    private val spec: MdxModelSpec,
    private val model: SpectrumModel,
    quality: SeparationQuality,
) {
    private val stft = Stft(spec.nFft, spec.hop, spec.dimF, spec.dimT)
    val plan: ChunkPlan = ChunkPlan.create(quality, spec.chunkSize, spec.trim)

    fun interface ProgressListener {
        fun onChunk(done: Int, total: Int, timing: ChunkTiming)
    }

    /**
     * @param input staged song (44.1 kHz stereo floats)
     * @param inputPeak peak absolute sample value of the song, used for input normalisation
     * @param resume state saved by an earlier, interrupted call (null to start from the beginning)
     * @param checkpoint called after each finished chunk with the state to save; the sink has
     *   received all output up to [SeparationState.emittedFrames] when it runs
     */
    fun separate(
        input: StereoFloatReader,
        inputPeak: Float,
        sink: StereoSink,
        cancellation: Cancellation = Cancellation.NONE,
        progress: ProgressListener = ProgressListener { _, _, _ -> },
        resume: SeparationState? = null,
        checkpoint: ((SeparationState) -> Unit)? = null,
    ) {
        val songFrames = input.frames
        val chunk = plan.chunkSize
        val step = plan.step
        val trim = plan.trim
        val total = plan.chunkCount(songFrames)

        // Like audio-separator: bring loud mixes down to a 0.9 peak before the model, undo after.
        val inputGain = if (inputPeak > 0.9f) 0.9f / inputPeak else 1f
        val outputGain = 1f / inputGain

        val mixL = FloatArray(chunk)
        val mixR = FloatArray(chunk)
        val outL = FloatArray(chunk)
        val outR = FloatArray(chunk)
        val accL = FloatArray(chunk)
        val accR = FloatArray(chunk)
        val weightSum = FloatArray(chunk)
        val specIn = Array(2) { FloatArray(stft.spectrumSize) }
        val specOut = Array(2) { FloatArray(stft.spectrumSize) }
        val emitL = FloatArray(step)
        val emitR = FloatArray(step)
        val w = plan.weights

        var start = 0
        var emitted = 0L
        if (resume != null) {
            require(resume.accL.size == chunk && resume.accR.size == chunk && resume.weightSum.size == chunk) {
                "Checkpoint does not match the chunk size"
            }
            require(resume.nextChunk in 0..total) { "Checkpoint chunk out of range" }
            start = resume.nextChunk
            emitted = resume.emittedFrames
            System.arraycopy(resume.accL, 0, accL, 0, chunk)
            System.arraycopy(resume.accR, 0, accR, 0, chunk)
            System.arraycopy(resume.weightSum, 0, weightSum, 0, chunk)
        }

        /** Reads chunk [n] of the padded song and turns it into the model's input. */
        fun prepare(n: Int) {
            // Padded position p maps to song frame p - trim.
            input.read(n.toLong() * step - trim, chunk, mixL, mixR, 0, inputGain)
            stft.analyze(mixL, mixR, 0, specIn[n % 2])
        }

        /** Turns the model output of chunk [n] back into audio, adds it in and writes what is final. */
        fun finish(n: Int) {
            stft.synthesize(specOut[n % 2], outL, outR, 0)
            for (i in 0 until chunk) {
                val wi = w[i]
                if (wi != 0f) {
                    accL[i] += outL[i] * wi
                    accR[i] += outR[i] * wi
                    weightSum[i] += wi
                }
            }
            // Positions [base, base + step) get nothing from later chunks: emit them.
            val base = n.toLong() * step
            var count = 0
            for (i in 0 until step) {
                val songFrame = base + i - trim
                if (songFrame < 0 || songFrame >= songFrames) continue
                val ws = weightSum[i]
                if (ws > 0f) {
                    emitL[count] = accL[i] / ws * outputGain
                    emitR[count] = accR[i] / ws * outputGain
                } else {
                    emitL[count] = 0f
                    emitR[count] = 0f
                }
                count++
            }
            if (count > 0) sink.write(emitL, emitR, 0, count)
            emitted += count

            // Slide the accumulators by one step.
            val keep = chunk - step
            System.arraycopy(accL, step, accL, 0, keep)
            System.arraycopy(accR, step, accR, 0, keep)
            System.arraycopy(weightSum, step, weightSum, 0, keep)
            java.util.Arrays.fill(accL, keep, chunk, 0f)
            java.util.Arrays.fill(accR, keep, chunk, 0f)
            java.util.Arrays.fill(weightSum, keep, chunk, 0f)

            checkpoint?.invoke(SeparationState(n + 1, emitted, accL, accR, weightSum))
        }

        if (start >= total) return

        val helper = Executors.newSingleThreadExecutor { r -> Thread(r, "vocal-dsp").apply { isDaemon = true } }
        // Stops a model run within a fraction of a second of a cancel, instead of after the chunk.
        val watchdog = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vocal-cancel").apply { isDaemon = true } }
        watchdog.scheduleWithFixedDelay({ if (cancellation.isCancelled()) model.abort() }, 250, 250, TimeUnit.MILLISECONDS)

        val started = System.nanoTime()
        try {
            prepare(start)
            for (n in start until total) {
                cancellation.throwIfCancelled()
                val side: Future<Long> = helper.submit<Long> {
                    val t = System.nanoTime()
                    if (n > start) finish(n - 1)
                    if (n + 1 < total) prepare(n + 1)
                    (System.nanoTime() - t) / 1_000_000
                }
                val t0 = System.nanoTime()
                try {
                    model.run(specIn[n % 2], specOut[n % 2])
                } catch (e: ModelAbortedException) {
                    throw OperationCancelledException()
                } finally {
                    // Never leave the helper touching buffers after we return or throw.
                    awaitQuietly(side)
                }
                val modelMillis = (System.nanoTime() - t0) / 1_000_000
                val sideMillis = unwrap(side)
                progress.onChunk(
                    n + 1,
                    total,
                    ChunkTiming(modelMillis, sideMillis, (System.nanoTime() - started) / 1_000_000, n + 1 - start),
                )
            }
            cancellation.throwIfCancelled()
            finish(total - 1)
        } finally {
            watchdog.shutdownNow()
            helper.shutdown()
            helper.awaitTermination(1, TimeUnit.MINUTES)
        }
    }

    private fun awaitQuietly(f: Future<*>) {
        try {
            f.get()
        } catch (_: Exception) {
            // Reported by unwrap() on the normal path.
        }
    }

    private fun unwrap(f: Future<Long>): Long = try {
        f.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }
}
