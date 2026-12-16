package com.ahmed.vocalextractor.core.separation

import com.ahmed.vocalextractor.core.audio.StereoFloatReader
import com.ahmed.vocalextractor.core.audio.StereoSink
import com.ahmed.vocalextractor.core.audio.Stft
import com.ahmed.vocalextractor.core.pipeline.Cancellation

/** Runs the network on one [4, dimF, dimT] spectrum. */
interface SpectrumModel : AutoCloseable {
    /** Reads [input] (model layout) and writes the predicted spectrum to [output]. */
    fun run(input: FloatArray, output: FloatArray)
}

/**
 * Streams a song through an MDX-Net vocal model chunk by chunk and writes the vocals to [StereoSink].
 *
 * Memory stays at a few chunks (~3 MB each) no matter how long the song is: the input is read
 * from a staged float file and finished output is handed to the sink as soon as no later
 * chunk can still add to it.
 */
class MdxVocalSeparator(
    private val spec: MdxModelSpec,
    private val model: SpectrumModel,
    quality: SeparationQuality,
) {
    private val stft = Stft(spec.nFft, spec.hop, spec.dimF, spec.dimT)
    val plan: ChunkPlan = ChunkPlan.create(quality, spec.chunkSize, spec.trim)

    fun interface ProgressListener {
        fun onChunk(done: Int, total: Int)
    }

    /**
     * @param input staged song (44.1 kHz stereo floats)
     * @param inputPeak peak absolute sample value of the song, used for input normalisation
     */
    fun separate(
        input: StereoFloatReader,
        inputPeak: Float,
        sink: StereoSink,
        cancellation: Cancellation = Cancellation.NONE,
        progress: ProgressListener = ProgressListener { _, _ -> },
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
        val specIn = FloatArray(stft.spectrumSize)
        val specOut = FloatArray(stft.spectrumSize)
        val emitL = FloatArray(step)
        val emitR = FloatArray(step)
        val w = plan.weights

        val songEnd = songFrames + trim // first padded position after the song
        var base = 0L
        var done = 0
        while (base < songEnd) {
            cancellation.throwIfCancelled()

            // Padded position p maps to song frame p - trim.
            input.read(base - trim, chunk, mixL, mixR, 0, inputGain)
            stft.analyze(mixL, mixR, 0, specIn)
            model.run(specIn, specOut)
            stft.synthesize(specOut, outL, outR, 0)

            for (i in 0 until chunk) {
                val wi = w[i]
                if (wi != 0f) {
                    accL[i] += outL[i] * wi
                    accR[i] += outR[i] * wi
                    weightSum[i] += wi
                }
            }

            // Positions [base, base + step) get nothing from later chunks: emit them.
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

            // Slide the accumulators by one step.
            val keep = chunk - step
            System.arraycopy(accL, step, accL, 0, keep)
            System.arraycopy(accR, step, accR, 0, keep)
            System.arraycopy(weightSum, step, weightSum, 0, keep)
            java.util.Arrays.fill(accL, keep, chunk, 0f)
            java.util.Arrays.fill(accR, keep, chunk, 0f)
            java.util.Arrays.fill(weightSum, keep, chunk, 0f)

            base += step
            done++
            progress.onChunk(done, total)
        }
    }
}
