package com.ahmed.vocalextractor.core.youtube

import org.junit.Assert.assertEquals
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioTrackType

class AudioStreamChooserTest {
    private fun c(format: MediaFormat?, kbps: Int, progressive: Boolean = true, url: Boolean = true, track: AudioTrackType? = null) =
        AudioCandidate(format, kbps * 1000, progressive, url, track)

    @Test
    fun prefersM4aOverHigherBitrateOpus() {
        val list = listOf(c(MediaFormat.WEBMA_OPUS, 160), c(MediaFormat.M4A, 128), c(MediaFormat.M4A, 48))
        assertEquals(1, AudioStreamChooser.choose(list))
    }

    @Test
    fun fallsBackToOpusWhenNoM4a() {
        val list = listOf(c(MediaFormat.WEBMA_OPUS, 50), c(MediaFormat.WEBMA_OPUS, 160), c(MediaFormat.WEBMA_OPUS, 70))
        assertEquals(1, AudioStreamChooser.choose(list))
    }

    @Test
    fun originalTrackBeatsDubbedAndDescriptive() {
        val list = listOf(
            c(MediaFormat.M4A, 128, track = AudioTrackType.DUBBED),
            c(MediaFormat.M4A, 128, track = AudioTrackType.DESCRIPTIVE),
            c(MediaFormat.WEBMA_OPUS, 160, track = AudioTrackType.ORIGINAL),
        )
        assertEquals(2, AudioStreamChooser.choose(list))
    }

    @Test
    fun skipsStreamsThatCannotBeDownloadedDirectly() {
        val list = listOf(
            c(MediaFormat.M4A, 128, progressive = false),
            c(MediaFormat.M4A, 128, url = false),
            c(MediaFormat.WEBMA_OPUS, 70),
        )
        assertEquals(2, AudioStreamChooser.choose(list))
        assertEquals(-1, AudioStreamChooser.choose(list.take(2)))
        assertEquals(-1, AudioStreamChooser.choose(emptyList()))
    }
}
