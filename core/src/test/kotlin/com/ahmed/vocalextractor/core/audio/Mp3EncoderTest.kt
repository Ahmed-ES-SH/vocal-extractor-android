package com.ahmed.vocalextractor.core.audio

import com.ahmed.vocalextractor.core.TestSignals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Mp3EncoderTest {

    private data class Frame(val bitrateKbps: Int, val sampleRate: Int, val length: Int)

    /** Walks the MPEG-1 Layer III frames of [mp3] and returns their headers. */
    private fun parseFrames(mp3: ByteArray): List<Frame> {
        val bitrates = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
        val rates = intArrayOf(44_100, 48_000, 32_000)
        val frames = ArrayList<Frame>()
        var p = 0
        while (p + 4 <= mp3.size) {
            val b1 = mp3[p + 1].toInt() and 0xFF
            val b2 = mp3[p + 2].toInt() and 0xFF
            check((mp3[p].toInt() and 0xFF) == 0xFF && (b1 and 0xE0) == 0xE0) { "lost frame sync at byte $p" }
            check((b1 shr 3) and 3 == 3) { "not MPEG-1" }
            check((b1 shr 1) and 3 == 1) { "not Layer III" }
            val br = bitrates[b2 shr 4]
            val sr = rates[(b2 shr 2) and 3]
            val padding = (b2 shr 1) and 1
            val len = 144_000 * br / sr + padding
            frames += Frame(br, sr, len)
            p += len
        }
        assertEquals("trailing bytes", mp3.size, p)
        return frames
    }

    private fun encode(l: FloatArray, r: FloatArray, piece: Int): ByteArray {
        val out = ByteArrayOutputStream()
        Mp3Encoder(out, 44_100).use { enc ->
            var i = 0
            while (i < l.size) {
                val n = minOf(piece, l.size - i)
                enc.write(l, r, i, n)
                i += n
            }
        }
        return out.toByteArray()
    }

    @Test
    fun producesValidConstantBitrateStereoMp3() {
        val seconds = 3
        val (l, r) = TestSignals.music(44_100 * seconds)
        val mp3 = encode(l, r, 5_000)
        val frames = parseFrames(mp3)
        assertTrue(frames.all { it.bitrateKbps == 192 && it.sampleRate == 44_100 })
        // 1152 samples per frame, plus LAME's encoder delay and flush padding.
        val expected = 44_100.0 * seconds / 1152
        assertTrue("frame count ${frames.size}", frames.size >= expected && frames.size <= expected + 4)
        // ~192 kbps
        val kbps = mp3.size * 8.0 / seconds / 1000
        assertEquals(192.0, kbps, 8.0)
    }

    @Test
    fun emptyInputStillCloses() {
        val out = ByteArrayOutputStream()
        Mp3Encoder(out, 44_100).close()
        parseFrames(out.toByteArray())
    }

    @Test
    fun decodedAudioMatchesInput() {
        val ffmpeg = File("/usr/bin/ffmpeg")
        assumeTrue("ffmpeg not installed", ffmpeg.canExecute())
        val (l, r) = TestSignals.music(44_100 * 4)
        val mp3File = File.createTempFile("enc", ".mp3")
        val rawFile = File.createTempFile("dec", ".f32")
        try {
            mp3File.writeBytes(encode(l, r, 1152 * 3 + 7))
            val proc = ProcessBuilder(
                ffmpeg.path, "-v", "error", "-y", "-i", mp3File.path,
                "-f", "f32le", "-acodec", "pcm_f32le", "-ac", "2", "-ar", "44100", rawFile.path,
            ).redirectErrorStream(true).start()
            val log = proc.inputStream.readBytes().decodeToString()
            assertEquals(log, 0, proc.waitFor())

            val buf = ByteBuffer.wrap(rawFile.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val n = buf.remaining() / 2
            val dl = FloatArray(n)
            val dr = FloatArray(n)
            for (i in 0 until n) { dl[i] = buf.get(); dr[i] = buf.get() }

            // Find the encoder/decoder delay, then compare.
            var bestLag = 0
            var bestScore = Double.NEGATIVE_INFINITY
            for (lag in 0..3000) {
                var s = 0.0
                for (i in 10_000 until 30_000) s += l[i].toDouble() * dl[i + lag]
                if (s > bestScore) { bestScore = s; bestLag = lag }
            }
            val from = 5_000
            val to = l.size - 5_000
            val shiftedL = FloatArray(l.size) { dl.getOrElse(it + bestLag) { 0f } }
            val shiftedR = FloatArray(r.size) { dr.getOrElse(it + bestLag) { 0f } }
            val snrL = TestSignals.snrDb(l, shiftedL, from, to)
            val snrR = TestSignals.snrDb(r, shiftedR, from, to)
            println("MP3 round trip: delay $bestLag samples, SNR L ${"%.1f".format(snrL)} dB, R ${"%.1f".format(snrR)} dB")
            assertTrue("left SNR $snrL", snrL > 20)
            assertTrue("right SNR $snrR", snrR > 20)
        } finally {
            mp3File.delete()
            rawFile.delete()
        }
    }
}
