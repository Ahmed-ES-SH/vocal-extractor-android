package com.ahmed.vocalextractor.core

import com.ahmed.vocalextractor.core.audio.StereoSink
import com.ahmed.vocalextractor.core.audio.StreamingResampler
import com.ahmed.vocalextractor.core.pipeline.AudioDecoder
import com.ahmed.vocalextractor.core.pipeline.Cancellation
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Test stand-in for the app's MediaCodec decoder: reads 16-bit PCM WAV (mono or stereo),
 * up-mixes mono and resamples to the target rate, the same contract as the Android decoder.
 */
class WavDecoder : AudioDecoder {
    override fun decode(input: File, targetRate: Int, sink: StereoSink, cancellation: Cancellation) {
        val bytes = input.readBytes()
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "not a WAV file" }
        var pos = 12
        var channels = 0
        var rate = 0
        var bits = 0
        var dataStart = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val len = bb.getInt(pos + 4)
            if (id == "fmt ") {
                channels = bb.getShort(pos + 10).toInt()
                rate = bb.getInt(pos + 12)
                bits = bb.getShort(pos + 22).toInt()
            } else if (id == "data") {
                dataStart = pos + 8
                dataLen = minOf(len, bytes.size - dataStart)
                break
            }
            pos += 8 + len + (len and 1)
        }
        require(dataStart >= 0 && bits == 16 && channels in 1..2) { "unsupported WAV" }
        val target: StereoSink = if (rate == targetRate) sink else StreamingResampler(rate, targetRate, sink)
        val frames = dataLen / (2 * channels)
        val block = 4096
        val l = FloatArray(block)
        val r = FloatArray(block)
        var f = 0
        while (f < frames) {
            cancellation.throwIfCancelled()
            val n = minOf(block, frames - f)
            for (i in 0 until n) {
                val p = dataStart + (f + i) * 2 * channels
                l[i] = bb.getShort(p) / 32768f
                r[i] = if (channels == 2) bb.getShort(p + 2) / 32768f else l[i]
            }
            target.write(l, r, 0, n)
            f += n
        }
        if (target is StreamingResampler) target.finish()
    }

    companion object {
        fun write(file: File, left: FloatArray, right: FloatArray, rate: Int) {
            val n = left.size
            val bb = ByteBuffer.allocate(44 + n * 4).order(ByteOrder.LITTLE_ENDIAN)
            bb.put("RIFF".toByteArray()).putInt(36 + n * 4).put("WAVE".toByteArray())
            bb.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(rate)
                .putInt(rate * 4).putShort(4).putShort(16)
            bb.put("data".toByteArray()).putInt(n * 4)
            for (i in 0 until n) {
                bb.putShort((left[i].coerceIn(-1f, 1f) * 32767).toInt().toShort())
                bb.putShort((right[i].coerceIn(-1f, 1f) * 32767).toInt().toShort())
            }
            file.writeBytes(bb.array())
        }
    }
}
