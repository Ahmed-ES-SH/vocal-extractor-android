package com.ahmed.vocalextractor.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/**
 * Saves the finished MP3 to Music/VocalExtractor through MediaStore. On Android 10+ an app
 * can add its own files there without any storage permission.
 */
object Mp3Saver {
    const val FOLDER = "VocalExtractor"

    data class Saved(val uri: Uri, val displayName: String)

    fun save(context: Context, mp3: File, title: String): Saved {
        val name = fileNameFor(title)
        val resolver = context.contentResolver
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
            put(MediaStore.Audio.Media.TITLE, name.removeSuffix(".mp3"))
            put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/$FOLDER")
            put(MediaStore.Audio.Media.IS_MUSIC, 1)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore refused the file")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                mp3.inputStream().use { it.copyTo(out, 1 shl 16) }
            } ?: throw IOException("Cannot write to MediaStore")
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
        // MediaStore may add " (1)" if the name is taken; read back the real name.
        val finalName = resolver.query(uri, arrayOf(MediaStore.Audio.Media.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: name
        return Saved(uri, finalName)
    }

    /** "Song: Title | Official Video" -> "Song_ Title _ Official Video (vocals).mp3" */
    fun fileNameFor(title: String): String {
        val clean = title.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim().trimEnd('.')
        val base = clean.ifEmpty { "vocals" }.take(100)
        return "$base (vocals).mp3"
    }
}
