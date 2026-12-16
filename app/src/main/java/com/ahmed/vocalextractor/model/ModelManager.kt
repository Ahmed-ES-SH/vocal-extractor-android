package com.ahmed.vocalextractor.model

import android.content.Context
import android.net.Uri
import com.ahmed.vocalextractor.core.pipeline.Cancellation
import com.ahmed.vocalextractor.core.separation.MdxModelSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Keeps the separation model in the app's private storage.
 *
 * The 67 MB model is not in the APK or in git: it is downloaded once from the UVR model
 * repository on GitHub (or imported from a file the user already has) and checked against
 * its SHA-256, so a broken or wrong file is never used.
 */
class ModelManager(context: Context) {
    val spec: MdxModelSpec = MdxModelSpec.KIM_VOCAL_2
    private val dir = File(context.filesDir, "models").apply { mkdirs() }
    val modelFile = File(dir, spec.fileName)
    private val contentResolver = context.contentResolver

    class BadModelFileException : IOException("Model file checksum does not match")

    fun isReady(): Boolean = modelFile.isFile && modelFile.length() == spec.sizeBytes

    /** Downloads the model. [progress] gets bytes done / total. Blocking: call off the main thread. */
    fun download(cancellation: Cancellation, progress: (Long, Long) -> Unit) {
        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder().url(spec.url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty response")
            val total = body.contentLength().takeIf { it > 0 } ?: spec.sizeBytes
            body.byteStream().use { input -> install(input, total, cancellation, progress) }
        }
    }

    /** Copies a model file the user picked (for example from Downloads). */
    fun import(uri: Uri, cancellation: Cancellation, progress: (Long, Long) -> Unit) {
        val input = contentResolver.openInputStream(uri) ?: throw IOException("Cannot open file")
        input.use { install(it, spec.sizeBytes, cancellation, progress) }
    }

    private fun install(input: InputStream, total: Long, cancellation: Cancellation, progress: (Long, Long) -> Unit) {
        val tmp = File(dir, spec.fileName + ".part")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            tmp.outputStream().buffered(1 shl 16).use { out ->
                val buf = ByteArray(1 shl 16)
                var done = 0L
                var lastReport = 0L
                while (true) {
                    cancellation.throwIfCancelled()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                    done += n
                    if (done - lastReport >= 512 * 1024) {
                        progress(done, total)
                        lastReport = done
                    }
                    if (done > spec.sizeBytes) throw BadModelFileException()
                }
                progress(done, total)
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (hash != spec.sha256) throw BadModelFileException()
            if (!tmp.renameTo(modelFile)) throw IOException("Cannot save model file")
        } finally {
            tmp.delete()
        }
    }
}
