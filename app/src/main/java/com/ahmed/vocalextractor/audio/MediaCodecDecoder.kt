package com.ahmed.vocalextractor.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.ahmed.vocalextractor.core.audio.StereoSink
import com.ahmed.vocalextractor.core.audio.StreamingResampler
import com.ahmed.vocalextractor.core.pipeline.AudioDecoder
import com.ahmed.vocalextractor.core.pipeline.Cancellation
import java.io.File
import java.io.IOException
import java.nio.ByteOrder

/**
 * Decodes the downloaded track (M4A/AAC or WebM/Opus) with the phone's own decoders and hands
 * 44.1 kHz stereo floats to the pipeline. Mono is copied to both channels; more than two
 * channels keep the first two; other sample rates (Opus is 48 kHz) are resampled.
 */
class MediaCodecDecoder : AudioDecoder {

    override fun decode(input: File, targetRate: Int, sink: StereoSink, cancellation: Cancellation) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(input.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("No audio track in file")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!

            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(format, null, null, 0)
            c.start()

            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var floatPcm = false
            var target: StereoSink? = null
            fun targetSink(): StereoSink =
                target ?: (if (rate == targetRate) sink else StreamingResampler(rate, targetRate, sink)).also { target = it }

            var left = FloatArray(8192)
            var right = FloatArray(8192)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                cancellation.throwIfCancelled()
                if (!inputDone) {
                    val inIndex = c.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buf = c.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            c.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            c.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = c.dequeueOutputBuffer(info, 10_000)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = c.outputFormat
                        val newRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        // Some decoders repeat the format; a real rate change after output started is not supported.
                        if (target != null && newRate != rate) throw IOException("Sample rate changed mid-stream")
                        rate = newRate
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    outIndex >= 0 -> {
                        if (info.size > 0) {
                            val buf = c.getOutputBuffer(outIndex)!!.order(ByteOrder.nativeOrder())
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val bytesPerSample = if (floatPcm) 4 else 2
                            val frames = info.size / (bytesPerSample * channels)
                            if (frames > left.size) {
                                left = FloatArray(frames)
                                right = FloatArray(frames)
                            }
                            if (floatPcm) {
                                val fb = buf.asFloatBuffer()
                                for (i in 0 until frames) {
                                    val base = i * channels
                                    left[i] = fb.get(base)
                                    right[i] = if (channels > 1) fb.get(base + 1) else left[i]
                                }
                            } else {
                                val sb = buf.asShortBuffer()
                                for (i in 0 until frames) {
                                    val base = i * channels
                                    left[i] = sb.get(base) / 32768f
                                    right[i] = if (channels > 1) sb.get(base + 1) / 32768f else left[i]
                                }
                            }
                            targetSink().write(left, right, 0, frames)
                        }
                        c.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            (target as? StreamingResampler)?.finish()
        } finally {
            try { codec?.stop() } catch (_: Exception) { }
            codec?.release()
            extractor.release()
        }
    }
}
