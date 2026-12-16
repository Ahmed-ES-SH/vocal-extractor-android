package com.ahmed.vocalextractor.core.pipeline

import com.ahmed.vocalextractor.core.audio.Mp3Encoder
import com.ahmed.vocalextractor.core.audio.StereoFloatReader
import com.ahmed.vocalextractor.core.audio.StereoFloatWriter
import com.ahmed.vocalextractor.core.audio.StereoSink
import com.ahmed.vocalextractor.core.separation.MdxModelSpec
import com.ahmed.vocalextractor.core.separation.MdxVocalSeparator
import com.ahmed.vocalextractor.core.separation.SeparationQuality
import com.ahmed.vocalextractor.core.separation.SpectrumModel
import com.ahmed.vocalextractor.core.youtube.YoutubeAudioFetcher
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Platform audio decoder (MediaCodec on Android, a WAV reader in tests). */
fun interface AudioDecoder {
    /**
     * Decodes [input] and writes it to [sink] as stereo floats at [targetRate] Hz
     * (resampling and up-mixing mono as needed).
     */
    fun decode(input: File, targetRate: Int, sink: StereoSink, cancellation: Cancellation)
}

enum class Stage { FETCHING_INFO, DOWNLOADING, DECODING, SEPARATING }

data class PipelineProgress(
    val stage: Stage,
    /** Overall progress, 0..1. */
    val fraction: Float,
    /** Chunks done / total while separating, 0 otherwise. */
    val chunksDone: Int = 0,
    val chunksTotal: Int = 0,
)

/** The video was refused before download (too long, live, unknown length). */
class DurationRejectedException(val check: DurationCheck) : IOException("Rejected: $check")

data class ExtractionResult(
    val title: String,
    val mp3: File,
    val durationSeconds: Double,
)

/**
 * Link → vocals MP3, step by step:
 * read metadata and refuse anything over the limit, download the audio track, decode it to
 * 44.1 kHz stereo on disk, run the vocal model chunk by chunk and encode MP3 as it goes.
 */
class VocalExtractionPipeline(
    private val decoder: AudioDecoder,
    private val spec: MdxModelSpec,
    private val modelFactory: () -> SpectrumModel,
    private val workDir: File,
    private val policy: DurationPolicy = DurationPolicy(),
) {

    fun runFromYoutube(
        fetcher: YoutubeAudioFetcher,
        url: String,
        quality: SeparationQuality,
        cancellation: Cancellation,
        listener: (PipelineProgress) -> Unit,
    ): ExtractionResult {
        workDir.mkdirs()
        listener(PipelineProgress(Stage.FETCHING_INFO, 0f))
        val info = fetcher.fetchInfo(url)
        val check = fetcher.checkDuration(info)
        if (check != DurationCheck.Ok) throw DurationRejectedException(check)
        cancellation.throwIfCancelled()

        val source = File(workDir, "source.audio")
        try {
            listener(PipelineProgress(Stage.DOWNLOADING, P_INFO))
            fetcher.download(info, source, cancellation) { done, total ->
                val f = if (total > 0) done.toFloat() / total else 0f
                listener(PipelineProgress(Stage.DOWNLOADING, P_INFO + (P_DOWNLOAD - P_INFO) * f.coerceIn(0f, 1f)))
            }
            return runFromFile(source, info.title, quality, cancellation, listener)
        } finally {
            source.delete()
        }
    }

    fun runFromFile(
        input: File,
        title: String,
        quality: SeparationQuality,
        cancellation: Cancellation,
        listener: (PipelineProgress) -> Unit,
    ): ExtractionResult {
        workDir.mkdirs()
        val mix = File(workDir, "mix.f32")
        val mp3 = File(workDir, "vocals.mp3")
        try {
            // 1. Decode to 44.1 kHz stereo floats on disk.
            listener(PipelineProgress(Stage.DECODING, P_DOWNLOAD))
            val writer = StereoFloatWriter(mix)
            writer.use { decoder.decode(input, spec.sampleRate, it, cancellation) }
            if (writer.frames == 0L) throw IOException("The audio track is empty or could not be decoded")
            val decodedCheck = policy.checkDecoded(writer.frames, spec.sampleRate)
            if (decodedCheck != DurationCheck.Ok) throw DurationRejectedException(decodedCheck)
            cancellation.throwIfCancelled()

            // 2. Separate and encode as we go.
            listener(PipelineProgress(Stage.SEPARATING, P_DECODE))
            modelFactory().use { model ->
                val separator = MdxVocalSeparator(spec, model, quality)
                StereoFloatReader(mix).use { reader ->
                    BufferedOutputStream(FileOutputStream(mp3), 1 shl 16).use { fileOut ->
                        Mp3Encoder(fileOut, spec.sampleRate).use { encoder ->
                            separator.separate(reader, writer.peak, encoder, cancellation) { done, total ->
                                listener(
                                    PipelineProgress(
                                        Stage.SEPARATING,
                                        P_DECODE + (1f - P_DECODE) * done / total,
                                        done,
                                        total,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
            return ExtractionResult(title, mp3, writer.frames.toDouble() / spec.sampleRate)
        } catch (t: Throwable) {
            mp3.delete()
            throw t
        } finally {
            mix.delete()
        }
    }

    companion object {
        const val P_INFO = 0.03f
        const val P_DOWNLOAD = 0.12f
        const val P_DECODE = 0.17f
    }
}
