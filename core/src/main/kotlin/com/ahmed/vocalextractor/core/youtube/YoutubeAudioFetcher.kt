package com.ahmed.vocalextractor.core.youtube

import com.ahmed.vocalextractor.core.pipeline.Cancellation
import com.ahmed.vocalextractor.core.pipeline.DurationCheck
import com.ahmed.vocalextractor.core.pipeline.DurationPolicy
import okhttp3.OkHttpClient
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** What we learned about a video before downloading anything. */
data class VideoAudioInfo(
    val videoId: String,
    val title: String,
    val durationSeconds: Long,
    val isLive: Boolean,
    val stream: AudioStream?,
)

/** Minimal view of an audio stream, so the choice can be unit-tested without network. */
data class AudioCandidate(
    val format: MediaFormat?,
    val averageBitrate: Int,
    val progressive: Boolean,
    val hasUrl: Boolean,
    val trackType: AudioTrackType?,
)

object AudioStreamChooser {
    /**
     * Picks the stream to download: a plain HTTP file (not DASH/HLS), the original audio track
     * (not a dub or audio description), M4A/AAC first because it is usually 44.1 kHz already
     * (no resampling) and Android decodes it everywhere, then Opus, then the highest bitrate.
     * Returns the index in [candidates], or -1 if none can be downloaded.
     */
    fun choose(candidates: List<AudioCandidate>): Int {
        val usable = candidates.withIndex().filter { it.value.progressive && it.value.hasUrl }
        if (usable.isEmpty()) return -1
        val best = usable.maxWithOrNull(
            compareBy<IndexedValue<AudioCandidate>> { trackScore(it.value.trackType) }
                .thenBy { formatScore(it.value.format) }
                .thenBy { it.value.averageBitrate },
        )
        return best?.index ?: -1
    }

    private fun trackScore(type: AudioTrackType?) = when (type) {
        null, AudioTrackType.ORIGINAL -> 2
        AudioTrackType.DUBBED -> 1
        else -> 0
    }

    private fun formatScore(format: MediaFormat?) = when (format) {
        MediaFormat.M4A -> 3
        MediaFormat.WEBMA_OPUS, MediaFormat.OPUS -> 2
        MediaFormat.WEBMA -> 1
        else -> 0
    }
}

class YoutubeException(val reason: Reason, message: String, cause: Throwable? = null) :
    IOException(message, cause) {
    enum class Reason { INVALID_URL, UNAVAILABLE, NO_AUDIO, DOWNLOAD_FAILED }
}

/**
 * Reads a video's metadata with NewPipeExtractor and downloads its audio track.
 */
class YoutubeAudioFetcher(
    private val client: OkHttpClient,
    private val policy: DurationPolicy = DurationPolicy(),
) {
    init {
        initNewPipe(client)
    }

    /** Fetches title, duration and stream list. Downloads no audio. */
    fun fetchInfo(urlOrText: String): VideoAudioInfo {
        val url = YoutubeUrls.canonicalWatchUrl(urlOrText)
            ?: throw YoutubeException(YoutubeException.Reason.INVALID_URL, "Not a YouTube video link")
        val info = try {
            StreamInfo.getInfo(ServiceList.YouTube, url)
        } catch (e: Exception) {
            throw YoutubeException(YoutubeException.Reason.UNAVAILABLE, e.message ?: "Video unavailable", e)
        }
        val live = info.streamType == StreamType.LIVE_STREAM ||
            info.streamType == StreamType.AUDIO_LIVE_STREAM
        val streams = info.audioStreams.orEmpty()
        val index = AudioStreamChooser.choose(
            streams.map {
                AudioCandidate(
                    format = it.format,
                    averageBitrate = it.averageBitrate,
                    progressive = it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP,
                    hasUrl = it.isUrl,
                    trackType = it.audioTrackType,
                )
            },
        )
        return VideoAudioInfo(
            videoId = YoutubeUrls.extractVideoId(url)!!,
            title = info.name.orEmpty(),
            durationSeconds = info.duration,
            isLive = live,
            stream = streams.getOrNull(index),
        )
    }

    fun checkDuration(info: VideoAudioInfo): DurationCheck =
        policy.check(info.durationSeconds, info.isLive)

    /**
     * Downloads the chosen audio stream to [destination] in ranged pieces, which is how YouTube
     * expects clients to fetch media (large single requests get throttled).
     */
    fun download(
        info: VideoAudioInfo,
        destination: File,
        cancellation: Cancellation = Cancellation.NONE,
        progress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ) {
        val stream = info.stream
            ?: throw YoutubeException(YoutubeException.Reason.NO_AUDIO, "No downloadable audio stream")
        val url = stream.content
        val userAgent = YoutubeParsingHelper.getVisionOsUserAgent(null)
        var total = stream.itagItem?.contentLength?.takeIf { it > 0 } ?: -1L
        var position = 0L
        RandomAccessFile(destination, "rw").use { file ->
            file.setLength(0)
            val buffer = ByteArray(64 * 1024)
            while (total < 0 || position < total) {
                cancellation.throwIfCancelled()
                val end = position + CHUNK_BYTES - 1
                val request = okhttp3.Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                    .header("Range", "bytes=$position-$end")
                    .build()
                val response = try {
                    client.newCall(request).execute()
                } catch (e: IOException) {
                    throw YoutubeException(YoutubeException.Reason.DOWNLOAD_FAILED, "Network error: ${e.message}", e)
                }
                response.use {
                    when (it.code) {
                        206 -> {
                            parseTotal(it.header("Content-Range"))?.let { t -> total = t }
                        }
                        200 -> {
                            // Server ignored the range and sent the whole file.
                            if (position != 0L) {
                                throw YoutubeException(YoutubeException.Reason.DOWNLOAD_FAILED, "Server ignored the byte range")
                            }
                            total = it.body?.contentLength()?.takeIf { l -> l > 0 } ?: -1L
                        }
                        416 -> return // asked past the end: done
                        else -> throw YoutubeException(
                            YoutubeException.Reason.DOWNLOAD_FAILED,
                            "YouTube answered HTTP ${it.code} for the audio stream",
                        )
                    }
                    val body = it.body ?: throw YoutubeException(YoutubeException.Reason.DOWNLOAD_FAILED, "Empty response")
                    var received = 0L
                    body.byteStream().use { input ->
                        while (true) {
                            cancellation.throwIfCancelled()
                            val n = input.read(buffer)
                            if (n < 0) break
                            file.seek(position)
                            file.write(buffer, 0, n)
                            position += n
                            received += n
                            progress(position, total)
                        }
                    }
                    if (it.code == 200) return
                    if (received == 0L) {
                        if (total < 0) return
                        throw YoutubeException(YoutubeException.Reason.DOWNLOAD_FAILED, "Download stalled")
                    }
                }
            }
        }
    }

    private fun parseTotal(contentRange: String?): Long? =
        contentRange?.substringAfterLast('/')?.trim()?.toLongOrNull()

    companion object {
        private const val CHUNK_BYTES = 1L shl 20 // 1 MiB per request

        @Volatile
        private var initialised = false

        private fun initNewPipe(client: OkHttpClient) {
            if (initialised) return
            synchronized(this) {
                if (!initialised) {
                    NewPipe.init(NewPipeHttpDownloader(client), Localization("en", "US"))
                    initialised = true
                }
            }
        }
    }
}
