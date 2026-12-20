package com.ahmed.vocalextractor.core.pipeline

import com.ahmed.vocalextractor.core.audio.Mp3Encoder
import com.ahmed.vocalextractor.core.audio.StereoFloatReader
import com.ahmed.vocalextractor.core.audio.StereoFloatWriter
import com.ahmed.vocalextractor.core.audio.StereoSink
import com.ahmed.vocalextractor.core.separation.MdxModelSpec
import com.ahmed.vocalextractor.core.separation.MdxVocalSeparator
import com.ahmed.vocalextractor.core.separation.SeparationCheckpointFile
import com.ahmed.vocalextractor.core.separation.SeparationQuality
import com.ahmed.vocalextractor.core.separation.SpectrumModel
import com.ahmed.vocalextractor.core.youtube.YoutubeAudioFetcher
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties

/** Platform audio decoder (MediaCodec on Android, a WAV reader in tests). */
fun interface AudioDecoder {
    /**
     * Decodes [input] and writes it to [sink] as stereo floats at [targetRate] Hz
     * (resampling and up-mixing mono as needed).
     */
    fun decode(input: File, targetRate: Int, sink: StereoSink, cancellation: Cancellation)
}

/** Receives one line for the diagnostics log. */
fun interface JobLog {
    fun log(message: String)

    companion object {
        val NONE = JobLog { }
    }
}

enum class Stage { FETCHING_INFO, DOWNLOADING, DECODING, SEPARATING, ENCODING }

data class PipelineProgress(
    val stage: Stage,
    /** Overall progress, 0..1. */
    val fraction: Float,
    /** Chunks done / total while separating, 0 otherwise. */
    val chunksDone: Int = 0,
    val chunksTotal: Int = 0,
    /** Estimated seconds left while separating, -1 if not known yet. */
    val etaSeconds: Long = -1,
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
 * 44.1 kHz stereo on disk, run the vocal model chunk by chunk, then encode the MP3.
 *
 * Everything lives in [jobDir], and each step leaves a marker there. If Android stops or kills
 * the job, running the pipeline again on the same [jobDir] skips finished steps and continues
 * the separation from its last checkpoint. The caller deletes [jobDir] when the job is over.
 */
class VocalExtractionPipeline(
    private val decoder: AudioDecoder,
    private val spec: MdxModelSpec,
    private val modelFactory: () -> SpectrumModel,
    private val jobDir: File,
    private val policy: DurationPolicy = DurationPolicy(),
    private val log: JobLog = JobLog.NONE,
) {
    // The decoded song is shared by all models; separation files are per model, so a
    // checkpoint of one model is never continued with another.
    private val mixFile = File(jobDir, "mix.f32")
    private fun vocalsFile(quality: SeparationQuality) = File(jobDir, "vocals-${spec.key}-$quality.f32")
    private val mp3File = File(jobDir, "vocals.mp3")
    private val metaFile = File(jobDir, "job.properties")
    private fun checkpointFile(quality: SeparationQuality) =
        SeparationCheckpointFile(File(jobDir, "separation-${spec.key}-$quality.ckpt"))

    fun runFromYoutube(
        fetcher: YoutubeAudioFetcher,
        url: String,
        quality: SeparationQuality,
        cancellation: Cancellation,
        listener: (PipelineProgress) -> Unit,
    ): ExtractionResult {
        jobDir.mkdirs()
        val meta = loadMeta()
        if (meta?.getProperty(KEY_DECODED) == "true" && mixFile.isFile) {
            log.log("Resuming: audio already downloaded and decoded")
            return separateAndEncode(meta, quality, cancellation, listener)
        }

        listener(PipelineProgress(Stage.FETCHING_INFO, 0f))
        val info = fetcher.fetchInfo(url)
        log.log("Video: ${info.durationSeconds} s, live=${info.isLive}")
        val check = fetcher.checkDuration(info)
        if (check != DurationCheck.Ok) throw DurationRejectedException(check)
        cancellation.throwIfCancelled()

        val source = File(jobDir, "source.audio")
        try {
            listener(PipelineProgress(Stage.DOWNLOADING, P_INFO))
            val t = System.nanoTime()
            fetcher.download(info, source, cancellation) { done, total ->
                val f = if (total > 0) done.toFloat() / total else 0f
                listener(PipelineProgress(Stage.DOWNLOADING, P_INFO + (P_DOWNLOAD - P_INFO) * f.coerceIn(0f, 1f)))
            }
            log.log("Downloaded ${source.length() / 1024} KiB in ${ms(t)} ms")
            val decodedMeta = decode(source, info.title, cancellation, listener)
            return separateAndEncode(decodedMeta, quality, cancellation, listener)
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
        jobDir.mkdirs()
        val existing = loadMeta()
        val meta = if (existing?.getProperty(KEY_DECODED) == "true" && mixFile.isFile) {
            log.log("Resuming: audio already decoded")
            existing
        } else {
            decode(input, title, cancellation, listener)
        }
        return separateAndEncode(meta, quality, cancellation, listener)
    }

    /** Step 1: decode to 44.1 kHz stereo floats on disk and remember length and peak. */
    private fun decode(
        input: File,
        title: String,
        cancellation: Cancellation,
        listener: (PipelineProgress) -> Unit,
    ): Properties {
        listener(PipelineProgress(Stage.DECODING, P_DOWNLOAD))
        val t = System.nanoTime()
        val writer = StereoFloatWriter(mixFile)
        try {
            writer.use { decoder.decode(input, spec.sampleRate, it, cancellation) }
        } catch (e: Throwable) {
            mixFile.delete()
            throw e
        }
        if (writer.frames == 0L) {
            mixFile.delete()
            throw IOException("The audio track is empty or could not be decoded")
        }
        val decodedCheck = policy.checkDecoded(writer.frames, spec.sampleRate)
        if (decodedCheck != DurationCheck.Ok) {
            mixFile.delete()
            throw DurationRejectedException(decodedCheck)
        }
        log.log("Decoded ${writer.frames} frames (%.1f s) in ${ms(t)} ms".format(writer.frames.toDouble() / spec.sampleRate))
        val meta = Properties().apply {
            setProperty(KEY_TITLE, title)
            setProperty(KEY_FRAMES, writer.frames.toString())
            setProperty(KEY_PEAK, writer.peak.toString())
            setProperty(KEY_DECODED, "true")
        }
        saveMeta(meta)
        return meta
    }

    /** Steps 2 and 3: separate (resumable) and encode the MP3. */
    private fun separateAndEncode(
        meta: Properties,
        quality: SeparationQuality,
        cancellation: Cancellation,
        listener: (PipelineProgress) -> Unit,
    ): ExtractionResult {
        cancellation.throwIfCancelled()
        val title = meta.getProperty(KEY_TITLE).orEmpty()
        val frames = meta.getProperty(KEY_FRAMES)?.toLongOrNull() ?: throw IOException("Job data is damaged")
        val peak = meta.getProperty(KEY_PEAK)?.toFloatOrNull() ?: 0f

        val separatedKey = "$KEY_SEPARATED.${spec.key}.${quality.name}"
        val vocalsFile = vocalsFile(quality)
        if (meta.getProperty(separatedKey) != "true" || !vocalsFile.isFile) {
            listener(PipelineProgress(Stage.SEPARATING, P_DECODE))
            separate(frames, peak, quality, cancellation, listener)
            meta.setProperty(separatedKey, "true")
            saveMeta(meta)
            checkpointFile(quality).delete()
        } else {
            log.log("Resuming: separation already finished")
        }

        encode(vocalsFile, frames, cancellation, listener)
        vocalsFile.delete()
        mixFile.delete()
        return ExtractionResult(title, mp3File, frames.toDouble() / spec.sampleRate)
    }

    private fun separate(
        frames: Long,
        peak: Float,
        quality: SeparationQuality,
        cancellation: Cancellation,
        listener: (PipelineProgress) -> Unit,
    ) {
        val t = System.nanoTime()
        val vocalsFile = vocalsFile(quality)
        val checkpointFile = checkpointFile(quality)
        modelFactory().use { model ->
            log.log("Model ready in ${ms(t)} ms")
            val separator = MdxVocalSeparator(spec, model, quality)
            StereoFloatReader(mixFile).use { reader ->
                check(reader.frames == frames) { "Decoded audio changed on disk" }
                val resume = checkpointFile.load(separator.plan, frames)
                    ?.takeIf { vocalsFile.isFile && vocalsFile.length() >= it.emittedFrames * 8 }
                if (resume != null) {
                    log.log("Resuming separation at chunk ${resume.nextChunk + 1} of ${separator.plan.chunkCount(frames)}")
                } else {
                    log.log("Separating: ${separator.plan.chunkCount(frames)} chunks, model ${spec.key}, quality $quality")
                }
                StereoFloatWriter(vocalsFile, resumeFrames = resume?.emittedFrames ?: -1).use { out ->
                    separator.separate(
                        input = reader,
                        inputPeak = peak,
                        sink = out,
                        cancellation = cancellation,
                        progress = { done, total, timing ->
                            val left = total - done
                            val eta = if (timing.chunksThisRun > 0) {
                                timing.elapsedMillis / timing.chunksThisRun * left / 1000
                            } else {
                                -1
                            }
                            log.log("Chunk $done/$total: model ${timing.modelMillis} ms, side ${timing.sideMillis} ms")
                            listener(
                                PipelineProgress(
                                    Stage.SEPARATING,
                                    P_DECODE + (P_SEPARATE - P_DECODE) * done / total,
                                    done,
                                    total,
                                    eta,
                                ),
                            )
                        },
                        resume = resume,
                        checkpoint = { state ->
                            out.sync()
                            checkpointFile.save(state, separator.plan, frames)
                        },
                    )
                }
            }
        }
        log.log("Separation finished in ${ms(t) / 1000} s")
    }

    private fun encode(vocalsFile: File, frames: Long, cancellation: Cancellation, listener: (PipelineProgress) -> Unit) {
        listener(PipelineProgress(Stage.ENCODING, P_SEPARATE))
        val t = System.nanoTime()
        val block = 44_100 * 5
        val l = FloatArray(block)
        val r = FloatArray(block)
        try {
            StereoFloatReader(vocalsFile).use { reader ->
                BufferedOutputStream(FileOutputStream(mp3File), 1 shl 16).use { fileOut ->
                    Mp3Encoder(fileOut, spec.sampleRate).use { encoder ->
                        var pos = 0L
                        while (pos < frames) {
                            cancellation.throwIfCancelled()
                            val n = minOf(block.toLong(), frames - pos).toInt()
                            reader.read(pos, n, l, r, 0)
                            encoder.write(l, r, 0, n)
                            pos += n
                            listener(PipelineProgress(Stage.ENCODING, P_SEPARATE + (1f - P_SEPARATE) * pos / frames))
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            mp3File.delete()
            throw e
        }
        log.log("MP3 encoded in ${ms(t)} ms")
    }

    private fun loadMeta(): Properties? {
        if (!metaFile.isFile) return null
        return try {
            Properties().apply { metaFile.inputStream().use { load(it) } }
        } catch (e: IOException) {
            null
        }
    }

    private fun saveMeta(meta: Properties) {
        val tmp = File(jobDir, metaFile.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            meta.store(out, null)
            out.fd.sync()
        }
        if (!tmp.renameTo(metaFile)) {
            metaFile.delete()
            check(tmp.renameTo(metaFile)) { "Cannot save job data" }
        }
    }

    private fun ms(start: Long) = (System.nanoTime() - start) / 1_000_000

    companion object {
        const val P_INFO = 0.03f
        const val P_DOWNLOAD = 0.12f
        const val P_DECODE = 0.17f
        const val P_SEPARATE = 0.97f

        private const val KEY_TITLE = "title"
        private const val KEY_FRAMES = "frames"
        private const val KEY_PEAK = "peak"
        private const val KEY_DECODED = "decoded"
        private const val KEY_SEPARATED = "separated"
    }
}
