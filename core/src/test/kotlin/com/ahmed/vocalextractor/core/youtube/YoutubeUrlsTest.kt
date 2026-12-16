package com.ahmed.vocalextractor.core.youtube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YoutubeUrlsTest {
    private val id = "dQw4w9WgXcQ"

    @Test
    fun acceptsCommonLinkShapes() {
        for (link in listOf(
            "https://www.youtube.com/watch?v=$id",
            "https://youtube.com/watch?v=$id&t=42s",
            "https://m.youtube.com/watch?feature=share&v=$id",
            "https://music.youtube.com/watch?v=$id&list=RDAMVM",
            "https://youtu.be/$id",
            "https://youtu.be/$id?si=AbCdEf123",
            "https://www.youtube.com/shorts/$id",
            "https://www.youtube.com/embed/$id",
            "https://www.youtube.com/live/$id?feature=shared",
            "https://www.youtube-nocookie.com/embed/$id",
            "www.youtube.com/watch?v=$id",
            "youtu.be/$id",
            "  https://youtu.be/$id  ",
            "Check this out! https://youtu.be/$id?si=x shared from the YouTube app",
        )) {
            assertEquals(link, id, YoutubeUrls.extractVideoId(link))
        }
        assertEquals("https://www.youtube.com/watch?v=$id", YoutubeUrls.canonicalWatchUrl("https://youtu.be/$id"))
    }

    @Test
    fun rejectsEverythingElse() {
        for (bad in listOf(
            "", "   ", "hello", "https://vimeo.com/123456",
            "https://www.youtube.com/", "https://www.youtube.com/watch?v=short",
            "https://www.youtube.com/playlist?list=PL123", "https://www.youtube.com/@channel",
            "https://evil-youtube.com/watch?v=$id", "https://youtube.com.evil.com/watch?v=$id",
        )) {
            assertNull(bad, YoutubeUrls.extractVideoId(bad))
        }
    }
}
