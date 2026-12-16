package com.example.melodyfinder

import de.sciss.jump3r.mp3.BitStream
import de.sciss.jump3r.mp3.GainAnalysis
import de.sciss.jump3r.mp3.ID3Tag
import de.sciss.jump3r.mp3.Lame
import de.sciss.jump3r.mp3.LameGlobalFlags
import de.sciss.jump3r.mp3.MPEGMode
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

/**
 * jump3r(LAME 纯 Java 移植) 的模块装配。
 * 必须与 de.sciss.jump3r.Main 的初始化顺序一致，否则 lame_init_params 会 NPE。
 */
class LameEncoderWrapper {

    private val lame = Lame()
    private var gfp: LameGlobalFlags? = null

    companion object {
        const val SAMPLES_PER_FRAME = 1152
        const val MP3_BUF_SIZE = 7200 * 2
    }

    /** 初始化编码器。输出固定 44.1kHz / 立体声 / CBR 192kbps。 */
    fun init(inSampleRate: Int, inChannels: Int, bitrate: Int = 192): LameGlobalFlags {
        // ---- 模块装配（照 Main.run 的顺序） ----
        val ga = GainAnalysis()
        val bs = BitStream()
        val p = Presets()
        val qupvt = QuantizePVT()
        val qu = Quantize()
        val vbr = VBRTag()
        val ver = Version()
        val id3 = ID3Tag()
        val mpg = MPGLib()
        val intf = Interface()
        val common = Common()
        val rv = Reservoir()
        val tak = Takehiro()

        lame.setModules(ga, bs, p, qupvt, qu, vbr, ver, id3, mpg)
        bs.setModules(ga, mpg, ver, vbr)
        id3.setModules(bs, ver)
        p.setModules(lame)
        qu.setModules(bs, rv, qupvt, tak)
        qupvt.setModules(tak, rv, lame.enc.psy)
        rv.setModules(bs)
        tak.setModules(qupvt)
        vbr.setModules(lame, bs, ver)
        mpg.setModules(intf, common)
        intf.setModules(vbr, common)

        // ---- 参数 ----
        val g = lame.lame_init()
        g.in_samplerate = inSampleRate
        g.num_channels = inChannels
        g.out_samplerate = 44100
        g.brate = bitrate
        g.mode = MPEGMode.JOINT_STEREO
        g.quality = 5
        g.bWriteVbrTag = false
        g.write_id3tag_automatic = false

        val rc = lame.lame_init_params(g)
        if (rc < 0) throw IllegalStateException("LAME 初始化失败 rc=$rc")
        gfp = g
        return g
    }

    /** 编入 1152 个采样，返回写入 mp3buf 的字节数。 */
    fun encode(left: IntArray, right: IntArray, n: Int, out: ByteArray): Int {
        val g = gfp ?: throw IllegalStateException("未初始化")
        return lame.lame_encode_buffer_int(g, left, right, n, out, 0, out.size)
    }

    fun flush(out: ByteArray): Int {
        val g = gfp ?: return 0
        return lame.lame_encode_flush(g, out, 0, out.size)
    }

    fun close() {
        gfp?.let { runCatching { lame.lame_close(it) } }
        gfp = null
    }
}
