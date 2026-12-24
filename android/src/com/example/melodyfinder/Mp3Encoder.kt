package com.example.melodyfinder

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder

/**
 * m4a/AAC -> MP3。
 *
 * Android 只有 MP3 解码器、没有编码器，所以：
 *   MediaExtractor 拆容器 -> MediaCodec 解成 PCM -> LAME(jump3r 纯 Java) 编成 MP3。
 * 输出 44.1kHz / 立体声 / 192kbps CBR。
 */
object Mp3Encoder {

    class Progress(val percent: Int, val stage: String)

    fun transcode(src: File, dst: File, onProgress: ((Progress) -> Unit)? = null): File {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val enc = LameEncoderWrapper()
        try {
            extractor.setDataSource(src.absolutePath)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { trackIndex = i; format = f; break }
            }
            if (trackIndex < 0 || format == null) throw IllegalStateException("找不到音频轨")
            extractor.selectTrack(trackIndex)

            val srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val srcCh = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
                format.getLong(MediaFormat.KEY_DURATION) else 0L

            enc.init(srcRate, srcCh, 192)

            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()

            val mp3 = dst.outputStream().buffered()
            val SPF = LameEncoderWrapper.SAMPLES_PER_FRAME
            var left = IntArray(SPF * 8)
            var right = IntArray(SPF * 8)
            var pending = 0
            val frameL = IntArray(SPF)
            val frameR = IntArray(SPF)

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastPct = -1

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val n = extractor.readSampleData(inBuf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    if (info.size > 0) {
                        val outBuf = codec.getOutputBuffer(outIdx)!!
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val shorts = ShortArray(info.size / 2)
                        outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                        val frames = if (srcCh == 1) shorts.size else shorts.size / 2
                        if (pending + frames > left.size) {
                            left = left.copyOf((pending + frames) * 2)
                            right = right.copyOf((pending + frames) * 2)
                        }
                        for (i in 0 until frames) {
                            val l = if (srcCh == 1) shorts[i].toInt() else shorts[i * 2].toInt()
                            val r = if (srcCh == 1) shorts[i].toInt() else shorts[i * 2 + 1].toInt()
                            left[pending + i] = l shl 16
                            right[pending + i] = r shl 16
                        }
                        pending += frames

                        while (pending >= SPF) {
                            System.arraycopy(left, 0, frameL, 0, SPF)
                            System.arraycopy(right, 0, frameR, 0, SPF)
                            val buf = ByteArray(LameEncoderWrapper.MP3_BUF_SIZE)
                            val w = enc.encode(frameL, frameR, SPF, buf)
                            if (w > 0) mp3.write(buf, 0, w)
                            System.arraycopy(left, SPF, left, 0, pending - SPF)
                            System.arraycopy(right, SPF, right, 0, pending - SPF)
                            pending -= SPF
                        }
                        if (durationUs > 0) {
                            val pct = (info.presentationTimeUs * 100 / durationUs).toInt().coerceIn(0, 99)
                            if (pct != lastPct) { lastPct = pct; onProgress?.invoke(Progress(pct, "转码中")) }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                }
            }

            if (pending > 0) {
                System.arraycopy(left, 0, frameL, 0, pending)
                System.arraycopy(right, 0, frameR, 0, pending)
                val buf = ByteArray(LameEncoderWrapper.MP3_BUF_SIZE)
                val w = enc.encode(frameL, frameR, pending, buf)
                if (w > 0) mp3.write(buf, 0, w)
            }
            val tail = ByteArray(LameEncoderWrapper.MP3_BUF_SIZE)
            val wf = enc.flush(tail)
            if (wf > 0) mp3.write(tail, 0, wf)
            mp3.flush(); mp3.close()
            onProgress?.invoke(Progress(100, "完成"))

            if (dst.length() < 4096) throw IllegalStateException("MP3 输出过小（${dst.length()} 字节）")
            return dst
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { enc.close() }
        }
    }
}
