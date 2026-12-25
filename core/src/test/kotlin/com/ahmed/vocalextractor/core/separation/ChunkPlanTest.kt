package com.ahmed.vocalextractor.core.separation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkPlanTest {
    private val spec = MdxModelSpec.KIM_VOCAL_2

    @Test
    fun fastPlanUsesUvrClassicStep() {
        val plan = ChunkPlan.create(SeparationQuality.FAST, spec.chunkSize, spec.trim)
        assertEquals(261_120, plan.chunkSize)
        assertEquals(3_840, plan.trim)
        assertEquals(261_120 - 2 * 3_840, plan.step)
        assertEquals(0f, plan.weights[0])
        assertEquals(0f, plan.weights[3_839])
        assertEquals(1f, plan.weights[3_840])
        assertEquals(1f, plan.weights[261_120 - 3_841])
        assertEquals(0f, plan.weights[261_120 - 3_840])
    }

    @Test
    fun standardPlanUsesQuarterOverlapAndHanning() {
        val plan = ChunkPlan.create(SeparationQuality.STANDARD, spec.chunkSize, spec.trim)
        assertEquals((0.75 * 261_120).toInt(), plan.step)
        assertEquals(0f, plan.weights[0], 1e-7f)
        assertEquals(0f, plan.weights[plan.chunkSize - 1], 1e-7f)
        assertEquals(1f, plan.weights[(plan.chunkSize - 1) / 2], 1e-6f)
    }

    @Test
    fun everySongPositionIsCoveredByAChunkWithWeight() {
        for (quality in SeparationQuality.values()) {
            val plan = ChunkPlan.create(quality, spec.chunkSize, spec.trim)
            for (songFrames in longArrayOf(1, 1_000, 261_120, 5L * 60 * 44_100, 5L * 60 * 44_100 + 12_345, 10L * 60 * 44_100)) {
                val count = plan.chunkCount(songFrames)
                for (s in sequenceOf(0L, songFrames / 3, songFrames / 2, songFrames - 1)) {
                    val p = s + plan.trim
                    var w = 0.0
                    for (c in 0 until count) {
                        val off = p - c.toLong() * plan.step
                        if (off in 0 until plan.chunkSize) w += plan.weights[off.toInt()]
                    }
                    assertTrue("$quality frames=$songFrames pos=$s weight=$w", w > 1e-3)
                }
            }
        }
    }

    @Test
    fun fiveMinuteSongChunkCounts() {
        val frames = 5L * 60 * 44_100
        val fast = ChunkPlan.create(SeparationQuality.FAST, spec.chunkSize, spec.trim).chunkCount(frames)
        val standard = ChunkPlan.create(SeparationQuality.STANDARD, spec.chunkSize, spec.trim).chunkCount(frames)
        println("5-minute song: FAST $fast model runs, STANDARD $standard model runs")
        assertEquals(53, fast)
        assertEquals(68, standard)
    }
}
