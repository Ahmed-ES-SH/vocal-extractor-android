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
 * Keeps the separation models in the app's private storage.
 *
 * Models are not in the APK or in git: each is downloaded once from the UVR model repository
 * on GitHub (or imported from a file the user already has) and checked against its SHA-256,
 * so a broken or wrong file is never used.
 *
 * - [MdxModelSpec.KIM_VOCAL_2] (67 MB): the default, best quality. Required.
 * - [MdxModelSpec.UVR_MDXNET_3] (30 MB): the optional quick model.
 */
class ModelManager(context: Context) {
    private val dir = File(context.filesDir, "models").apply { mkdirs() }
    private val contentResolver = context.contentResolver

    class BadModelFileException : IOException("Model file checksum does not match any known model")

    fun fileFor(spec: MdxModelSpec) = File(dir, spec.fileName)

    fun isReady(spec: MdxModelSpec): Boolean = fileFor(spec).let { it.isFile && it.length() == spec.sizeBytes }

    /** Downloads [spec]. [progress] gets bytes done / total. Blocking: call off the main thread. */
    fun download(spec: MdxModelSpec, cancellation: Cancellation, progress: (Long, Long) -> Unit) {
        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder().url(spec.url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty response")
            val total = body.contentLength().takeIf { it > 0 } ?: spec.sizeBytes
            val installed = body.byteStream().use { input -> install(input, total, cancellation, progress) }
            if (installed != spec) throw BadModelFileException()
        }
    }

    /**
     * Copies a model file the user picked (for example from Downloads). Works for either model:
     * the checksum says which one it is. Returns the model that was installed.
     */
    fun import(uri: Uri, cancellation: Cancellation, progress: (Long, Long) -> Unit): MdxModelSpec {
        val input = contentResolver.openInputStream(uri) ?: throw IOException("Cannot open file")
        return input.use { install(it, MdxModelSpec.ALL.maxOf { s -> s.sizeBytes }, cancellation, progress) }
    }

    private fun install(
        input: InputStream,
        total: Long,
        cancellation: Cancellation,
        progress: (Long, Long) -> Unit,
    ): MdxModelSpec {
        val tmp = File(dir, "incoming.part")
        val digest = MessageDigest.getInstance("SHA-256")
        val maxSize = MdxModelSpec.ALL.maxOf { it.sizeBytes }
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
                    if (done > maxSize) throw BadModelFileException()
                }
                progress(done, total)
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val spec = MdxModelSpec.ALL.firstOrNull { it.sha256 == hash } ?: throw BadModelFileException()
            val target = fileFor(spec)
            if (!tmp.renameTo(target)) throw IOException("Cannot save model file")
            return spec
        } finally {
            tmp.delete()
        }
    }
}
