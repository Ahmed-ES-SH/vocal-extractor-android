package com.ahmed.vocalextractor.core.youtube

import java.net.URI

/**
 * Turns the many shapes of YouTube links (watch, youtu.be, shorts, music, embed, live, mobile)
 * into one canonical watch URL, or returns null for anything that is not a single video.
 */
object YoutubeUrls {
    private val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val HOSTS = setOf(
        "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com",
        "youtube-nocookie.com", "www.youtube-nocookie.com",
    )

    fun extractVideoId(input: String): String? {
        val text = input.trim()
        if (text.isEmpty()) return null
        // Shared text from the YouTube app can carry words around the link.
        val candidate = Regex("""https?://\S+""").find(text)?.value ?: text
        val uri = try {
            URI(if (candidate.contains("://")) candidate else "https://$candidate")
        } catch (e: Exception) {
            return null
        }
        val host = uri.host?.lowercase() ?: return null
        val segments = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }

        val id = when {
            host == "youtu.be" || host == "www.youtu.be" -> segments.firstOrNull()
            host in HOSTS -> when (segments.firstOrNull()) {
                "watch" -> queryParam(uri.rawQuery, "v")
                "shorts", "embed", "live", "v", "e" -> segments.getOrNull(1)
                else -> null
            }
            else -> null
        }
        return id?.takeIf { VIDEO_ID.matches(it) }
    }

    fun canonicalWatchUrl(input: String): String? =
        extractVideoId(input)?.let { "https://www.youtube.com/watch?v=$it" }

    private fun queryParam(rawQuery: String?, name: String): String? =
        rawQuery?.split('&')
            ?.map { it.split('=', limit = 2) }
            ?.firstOrNull { it[0] == name && it.size == 2 }
            ?.get(1)
}
