package com.ahmed.vocalextractor.core.separation

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Saves [SeparationState] to disk after every chunk (about 3 MB), atomically, so a job that
 * Android stopped or killed can continue from the last finished chunk instead of from zero.
 */
class SeparationCheckpointFile(private val file: File) {

    fun save(state: SeparationState, plan: ChunkPlan, songFrames: Long) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { fos ->
            val out = DataOutputStream(fos.buffered(1 shl 16))
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeInt(plan.chunkSize)
            out.writeInt(plan.step)
            out.writeLong(songFrames)
            out.writeInt(state.nextChunk)
            out.writeLong(state.emittedFrames)
            val bytes = ByteBuffer.allocate(plan.chunkSize * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (arr in arrayOf(state.accL, state.accR, state.weightSum)) {
                bytes.clear()
                bytes.asFloatBuffer().put(arr)
                out.write(bytes.array())
            }
            out.flush()
            fos.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "Cannot save checkpoint" }
        }
    }

    /** Returns the saved state if it belongs to this song and chunk layout, else null. */
    fun load(plan: ChunkPlan, songFrames: Long): SeparationState? {
        if (!file.isFile) return null
        return try {
            DataInputStream(file.inputStream().buffered(1 shl 16)).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION) return null
                if (input.readInt() != plan.chunkSize || input.readInt() != plan.step) return null
                if (input.readLong() != songFrames) return null
                val next = input.readInt()
                val emitted = input.readLong()
                val bytes = ByteArray(plan.chunkSize * 4)
                fun readArray(): FloatArray {
                    input.readFully(bytes)
                    val arr = FloatArray(plan.chunkSize)
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(arr)
                    return arr
                }
                SeparationState(next, emitted, readArray(), readArray(), readArray())
            }
        } catch (e: java.io.IOException) {
            null
        }
    }

    fun delete() {
        file.delete()
    }

    private companion object {
        const val MAGIC = 0x56584350 // "VXCP"
        const val VERSION = 1
    }
}
