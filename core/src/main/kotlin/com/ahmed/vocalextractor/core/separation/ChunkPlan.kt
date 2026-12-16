package com.ahmed.vocalextractor.core.separation

import kotlin.math.PI
import kotlin.math.cos

/**
 * Where model chunks start and how much each chunk's output counts at each position.
 *
 * Positions are in "padded mixture" frames: the song is preceded by [trim] frames of silence,
 * so song frame s is padded position s + trim (UVR does the same, which keeps the song start
 * away from the chunk edge where the STFT is least reliable).
 */
class ChunkPlan private constructor(
    val chunkSize: Int,
    val trim: Int,
    val step: Int,
    /** Weight of a chunk's output at each offset inside the chunk. */
    val weights: FloatArray,
) {
    /** Number of model runs needed for a song of [songFrames] frames. */
    fun chunkCount(songFrames: Long): Int {
        val end = songFrames + trim
        return ((end + step - 1) / step).toInt().coerceAtLeast(1)
    }

    companion object {
        fun create(quality: SeparationQuality, chunkSize: Int, trim: Int): ChunkPlan = when (quality) {
            SeparationQuality.FAST -> {
                val step = chunkSize - 2 * trim
                require(step > 0) { "Chunk too small for trim" }
                val w = FloatArray(chunkSize) { if (it >= trim && it < chunkSize - trim) 1f else 0f }
                ChunkPlan(chunkSize, trim, step, w)
            }
            SeparationQuality.STANDARD -> {
                val overlap = 0.25
                val step = ((1 - overlap) * chunkSize).toInt()
                // numpy.hanning: symmetric, zero at both ends
                val w = FloatArray(chunkSize) {
                    (0.5 - 0.5 * cos(2.0 * PI * it / (chunkSize - 1))).toFloat()
                }
                ChunkPlan(chunkSize, trim, step, w)
            }
        }
    }
}
