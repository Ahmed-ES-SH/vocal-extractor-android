package com.ahmed.vocalextractor.core.audio

import com.ahmed.vocalextractor.core.CollectingSink
import com.ahmed.vocalextractor.core.TestSignals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class StreamingResamplerTest {

    private fun sine(freq: Double, rate: Int, frames: Int) =
        FloatArray(frames) { (0.5 * sin(2 * PI * freq * it / rate)).toFloat() }

    private fun resampleInPieces(input: FloatArray, inRate: Int, outRate: Int, piece: Int): CollectingSink {
        val sink = CollectingSink()
        val rs = StreamingResampler(inRate, outRate, sink)
        var i = 0
        while (i < input.size) {
            val n = minOf(piece, input.size - i)
            rs.write(input, input, i, n)
            i += n
        }
        rs.finish()
        return sink
    }

    @Test
    fun opus48kTo44kKeepsLengthAndTone() {
        val inRate = 48_000
        val outRate = 44_100
        val frames = inRate * 3 + 123
        val input = sine(1000.0, inRate, frames)
        // Odd piece size: the decoder hands over buffers of any size.
        val sink = resampleInPieces(input, inRate, outRate, 997)
        val expectedFrames = frames.toLong() * outRate / inRate
        assertTrue("frames ${sink.frames} vs $expectedFrames", kotlin.math.abs(sink.frames - expectedFrames) <= 1)

        val expected = sine(1000.0, outRate, sink.frames)
        // Ignore the filter's edges.
        val snr = TestSignals.snrDb(expected, sink.left(), 200, sink.frames - 200)
        assertTrue("SNR $snr dB", snr > 50)
    }

    @Test
    fun outputDoesNotDependOnHowInputIsSplit() {
        val input = sine(3000.0, 48_000, 20_000)
        val a = resampleInPieces(input, 48_000, 44_100, 20_000).left()
        val b = resampleInPieces(input, 48_000, 44_100, 61).left()
        assertEquals(a.size, b.size)
        for (i in a.indices) assertEquals(a[i], b[i], 1e-6f)
    }

    @Test
    fun upsamplingAlsoWorks() {
        val input = sine(440.0, 22_050, 22_050)
        val sink = resampleInPieces(input, 22_050, 44_100, 4096)
        assertTrue(kotlin.math.abs(sink.frames - 44_100) <= 1)
        val snr = TestSignals.snrDb(sine(440.0, 44_100, sink.frames), sink.left(), 200, sink.frames - 200)
        assertTrue("SNR $snr dB", snr > 50)
    }
}
