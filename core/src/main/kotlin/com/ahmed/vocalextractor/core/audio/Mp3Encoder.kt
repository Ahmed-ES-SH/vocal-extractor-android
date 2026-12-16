package com.ahmed.vocalextractor.core.audio

import de.sciss.jump3r.mp3.BitStream
import de.sciss.jump3r.mp3.GainAnalysis
import de.sciss.jump3r.mp3.GetAudio
import de.sciss.jump3r.mp3.ID3Tag
import de.sciss.jump3r.mp3.Lame
import de.sciss.jump3r.mp3.LameGlobalFlags
import de.sciss.jump3r.mp3.MPEGMode
import de.sciss.jump3r.mp3.Parse
import de.sciss.jump3r.mp3.Presets
import de.sciss.jump3r.mp3.Quantize
import de.sciss.jump3r.mp3.QuantizePVT
import de.sciss.jump3r.mp3.Reservoir
import de.sciss.jump3r.mp3.Takehiro
import de.sciss.jump3r.mp3.VBRTag
import de.sciss.jump3r.mp3.Version
import de.sciss.jump3r.mpg.Common
import de.sciss.jump3r.mpg.Interface
import de.sciss.jump3r.mpg.MPGLib
import java.io.Closeable
import java.io.OutputStream
import kotlin.math.roundToInt

/**
 * Stereo MP3 encoder on top of jump3r, a pure-Java port of LAME (LGPL).
 *
 * jump3r's convenience class `LameEncoder` needs `javax.sound.sampled`, which Android does not
 * have, so this wires LAME's modules up directly (the same way LameEncoder does) and feeds it
 * 32-bit integer samples. Pure Java means no NDK is needed to build the app.
 */
class Mp3Encoder(
    private val out: OutputStream,
    sampleRate: Int,
    bitrateKbps: Int = 192,
    /** LAME -q value, 0 (best, slowest) to 9 (fastest). 5 is LAME's default trade-off. */
    quality: Int = 5,
) : StereoSink, Closeable {

    private val lame = Lame()
    private val gfp: LameGlobalFlags

    private val blockFrames = 1152 * 8
    private val pcmL = IntArray(blockFrames)
    private val pcmR = IntArray(blockFrames)
    // Worst case from lame.h: 1.25 * samples + 7200
    private val mp3Buffer = ByteArray((1.25 * blockFrames).toInt() + 7200)
    private var closed = false

    init {
        val ga = GainAnalysis()
        val bs = BitStream()
        val presets = Presets()
        val qupvt = QuantizePVT()
        val qu = Quantize()
        val vbr = VBRTag()
        val ver = Version()
        val id3 = ID3Tag()
        val rv = Reservoir()
        val tak = Takehiro()
        val parse = Parse()
        val mpg = MPGLib()
        val intf = Interface()
        val common = Common()
        val gaud = GetAudio()

        lame.setModules(ga, bs, presets, qupvt, qu, vbr, ver, id3, mpg)
        bs.setModules(ga, mpg, ver, vbr)
        id3.setModules(bs, ver)
        presets.setModules(lame)
        qu.setModules(bs, rv, qupvt, tak)
        qupvt.setModules(tak, rv, lame.enc.psy)
        rv.setModules(bs)
        tak.setModules(qupvt)
        vbr.setModules(lame, bs, ver)
        gaud.setModules(parse, mpg)
        parse.setModules(ver, id3, presets)
        mpg.setModules(intf, common)
        intf.setModules(vbr, common)

        gfp = lame.lame_init()
        gfp.num_channels = 2
        gfp.in_samplerate = sampleRate
        gfp.out_samplerate = sampleRate
        gfp.mode = MPEGMode.JOINT_STEREO
        gfp.brate = bitrateKbps
        gfp.quality = quality
        id3.id3tag_init(gfp)
        gfp.write_id3tag_automatic = false
        gfp.findReplayGain = false
        val rc = lame.lame_init_params(gfp)
        require(rc >= 0) { "LAME rejected the parameters (code $rc)" }
    }

    override fun write(left: FloatArray, right: FloatArray, offset: Int, count: Int) {
        check(!closed) { "Encoder already closed" }
        var i = 0
        while (i < count) {
            val n = minOf(blockFrames, count - i)
            for (j in 0 until n) {
                pcmL[j] = toPcm(left[offset + i + j])
                pcmR[j] = toPcm(right[offset + i + j])
            }
            val bytes = lame.lame_encode_buffer_int(gfp, pcmL, pcmR, n, mp3Buffer, 0, mp3Buffer.size)
            check(bytes >= 0) { "LAME encode error $bytes" }
            if (bytes > 0) out.write(mp3Buffer, 0, bytes)
            i += n
        }
    }

    /** Writes the last frames and releases the encoder. Does not close [out]. */
    override fun close() {
        if (closed) return
        closed = true
        val bytes = lame.lame_encode_flush(gfp, mp3Buffer, 0, mp3Buffer.size)
        if (bytes > 0) out.write(mp3Buffer, 0, bytes)
        out.flush()
        lame.lame_close(gfp)
    }

    private fun toPcm(sample: Float): Int {
        // Hard limit; the vocal stem rarely reaches full scale.
        val s = sample.coerceIn(-1f, 1f)
        return (s * 32767f).roundToInt() shl 16
    }
}
