package com.ahmed.vocalextractor.core.audio

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs

/** Receives blocks of stereo float audio (planar left/right). */
fun interface StereoSink {
    fun write(left: FloatArray, right: FloatArray, offset: Int, count: Int)
}

/**
 * Writes interleaved little-endian float32 stereo frames to a raw file.
 * The whole song is staged on disk so separation can read any chunk without holding
 * 10 minutes of audio (~212 MB as floats) in the Java heap.
 *
 * With [resumeFrames] >= 0 an existing file is cut back to that many frames and extended,
 * which is how a separation that Android stopped picks up where its last checkpoint was.
 */
class StereoFloatWriter(file: File, resumeFrames: Long = -1) : StereoSink, Closeable {
    private val fileOut: FileOutputStream
    private val out: BufferedOutputStream
    private val buffer = ByteBuffer.allocate(8 * 4096).order(ByteOrder.LITTLE_ENDIAN)

    var frames: Long = 0
        private set
    var peak: Float = 0f
        private set

    init {
        if (resumeFrames >= 0) {
            require(file.length() >= resumeFrames * 8) { "Cannot resume: file shorter than checkpoint" }
            RandomAccessFile(file, "rw").use { it.setLength(resumeFrames * 8) }
            fileOut = FileOutputStream(file, true)
            frames = resumeFrames
        } else {
            fileOut = FileOutputStream(file)
        }
        out = BufferedOutputStream(fileOut, 1 shl 16)
    }

    override fun write(left: FloatArray, right: FloatArray, offset: Int, count: Int) {
        var i = 0
        while (i < count) {
            buffer.clear()
            val n = minOf(4096, count - i)
            for (j in 0 until n) {
                val l = left[offset + i + j]
                val r = right[offset + i + j]
                val a = maxOf(abs(l), abs(r))
                if (a > peak) peak = a
                buffer.putFloat(l)
                buffer.putFloat(r)
            }
            out.write(buffer.array(), 0, n * 8)
            i += n
        }
        frames += count
    }

    /** Pushes everything written so far to storage, so a checkpoint can rely on it. */
    fun sync() {
        out.flush()
        fileOut.fd.sync()
    }

    override fun close() = out.close()
}

/** Random-access reader for files written by [StereoFloatWriter]. */
class StereoFloatReader(file: File) : Closeable {
    private val raf = RandomAccessFile(file, "r")
    private val channel: FileChannel = raf.channel
    private val buffer: ByteBuffer = ByteBuffer.allocateDirect(8 * 65536).order(ByteOrder.LITTLE_ENDIAN)

    val frames: Long = raf.length() / 8

    /**
     * Reads [count] frames starting at [startFrame] (may be negative or past the end;
     * those positions are filled with silence), multiplied by [gain].
     */
    fun read(startFrame: Long, count: Int, left: FloatArray, right: FloatArray, offset: Int, gain: Float = 1f) {
        java.util.Arrays.fill(left, offset, offset + count, 0f)
        java.util.Arrays.fill(right, offset, offset + count, 0f)
        val from = maxOf(startFrame, 0L)
        val to = minOf(startFrame + count, frames)
        if (to <= from) return
        var pos = from
        while (pos < to) {
            val n = minOf((to - pos).toInt(), buffer.capacity() / 8)
            buffer.clear()
            buffer.limit(n * 8)
            var filePos = pos * 8
            while (buffer.hasRemaining()) {
                val r = channel.read(buffer, filePos)
                if (r < 0) break
                filePos += r
            }
            buffer.flip()
            val dst = offset + (pos - startFrame).toInt()
            for (j in 0 until n) {
                left[dst + j] = buffer.getFloat() * gain
                right[dst + j] = buffer.getFloat() * gain
            }
            pos += n
        }
    }

    override fun close() = raf.close()
}
