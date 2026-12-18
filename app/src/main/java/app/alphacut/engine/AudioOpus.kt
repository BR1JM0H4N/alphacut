package app.alphacut.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/** Decodes the first audio track and re-encodes it as Opus (48 kHz): the audio format WebM needs. */
object AudioOpus {

    class Result(
        val packets: List<MatroskaWriter.AudioPacket>,
        val opusHead: ByteArray,
        val channels: Int,
        val preSkipNs: Long
    )

    /** @return null if the video has no audio track. Throws if the audio can't be converted. */
    fun transcode(context: Context, uri: Uri, check: () -> Unit): Result? {
        val ex = MediaExtractor()
        var dec: MediaCodec? = null
        var enc: MediaCodec? = null
        try {
            ex.setDataSource(context, uri, null)
            var at = -1
            for (i in 0 until ex.trackCount) {
                val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/")) { at = i; break }
            }
            if (at < 0) return null
            ex.selectTrack(at)
            val inFmt = ex.getTrackFormat(at)
            val d = MediaCodec.createDecoderByType(inFmt.getString(MediaFormat.KEY_MIME)!!)
            dec = d
            d.configure(inFmt, null, null, 0)
            d.start()

            val packets = ArrayList<MatroskaWriter.AudioPacket>()
            var opusHead: ByteArray? = null
            val dinfo = MediaCodec.BufferInfo()
            val einfo = MediaCodec.BufferInfo()

            var e: MediaCodec? = null
            var ch = 0
            var inRate = 48000
            var pend = ShortArray(48000 * 2)
            var pendLen = 0
            val frameSamples = 960                 // 20 ms at 48 kHz
            var fedFrames = 0L
            var baseUs = -1L
            var prev = FloatArray(0)
            var havePrev = false
            var tpos = 0.0

            fun ensure(extra: Int) {
                if (pendLen + extra > pend.size) pend = pend.copyOf(maxOf(pend.size * 2, pendLen + extra))
            }

            // linear resampler to 48 kHz, streaming across chunks
            fun resampleAppend(src: ShortArray, nFrames: Int) {
                if (nFrames <= 0) return
                if (inRate == 48000) {
                    ensure(nFrames * ch)
                    System.arraycopy(src, 0, pend, pendLen, nFrames * ch)
                    pendLen += nFrames * ch
                    return
                }
                val ratio = inRate / 48000.0
                val off = if (havePrev) 1 else 0
                val total = nFrames + off
                var t = tpos
                while (true) {
                    val i0 = t.toInt()
                    if (i0 + 1 >= total) break
                    val fr = (t - i0).toFloat()
                    ensure(ch)
                    for (c in 0 until ch) {
                        val a = if (havePrev && i0 == 0) prev[c] else src[(i0 - off) * ch + c].toFloat()
                        val b = src[(i0 + 1 - off) * ch + c].toFloat()
                        pend[pendLen++] = (a + (b - a) * fr).toInt().coerceIn(-32768, 32767).toShort()
                    }
                    t += ratio
                }
                if (prev.size != ch) prev = FloatArray(ch)
                for (c in 0 until ch) prev[c] = src[(nFrames - 1) * ch + c].toFloat()
                havePrev = true
                tpos = t - (total - 1)
            }

            fun parseHead(bb: ByteBuffer?) {
                if (bb == null) return
                val a = ByteArray(bb.remaining())
                bb.duplicate().get(a)
                if (a.size >= 19 && String(a, 0, 8, Charsets.US_ASCII) == "OpusHead") opusHead = a
            }

            fun feedEncoder(flush: Boolean) {
                val en = e ?: return
                val frameLen = frameSamples * ch
                while (pendLen >= frameLen || (flush && pendLen > 0)) {
                    var idx = en.dequeueInputBuffer(if (flush) 10_000 else 0)
                    if (idx < 0) { if (flush) { check(); continue } else break }
                    val buf = en.getInputBuffer(idx)!!
                    buf.clear()
                    if (buf.capacity() < frameLen * 2) throw IllegalStateException("Opus encoder input buffer too small")
                    val n = min(pendLen, frameLen)
                    val sb = buf.order(ByteOrder.nativeOrder()).asShortBuffer()
                    sb.put(pend, 0, n)
                    for (k in n until frameLen) sb.put(0.toShort())
                    val pts = baseUs + fedFrames * 1_000_000L / 48000
                    en.queueInputBuffer(idx, 0, frameLen * 2, pts, 0)
                    fedFrames += frameSamples
                    System.arraycopy(pend, n, pend, 0, pendLen - n)
                    pendLen -= n
                }
            }

            fun drainEncoder(wait: Boolean): Boolean {
                val en = e ?: return false
                while (true) {
                    val idx = en.dequeueOutputBuffer(einfo, if (wait) 10_000 else 0)
                    when {
                        idx == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> parseHead(en.outputFormat.getByteBuffer("csd-0"))
                        idx >= 0 -> {
                            val ob = en.getOutputBuffer(idx)!!
                            val data = ByteArray(einfo.size)
                            ob.position(einfo.offset)
                            ob.limit(einfo.offset + einfo.size)
                            ob.get(data)
                            if (einfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                parseHead(ByteBuffer.wrap(data))
                            } else if (einfo.size > 0) {
                                packets.add(MatroskaWriter.AudioPacket(einfo.presentationTimeUs, data))
                            }
                            en.releaseOutputBuffer(idx, false)
                            if (einfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                        }
                    }
                }
            }

            var inDone = false
            var decDone = false
            while (!decDone) {
                check()
                if (!inDone) {
                    val ii = d.dequeueInputBuffer(2000)
                    if (ii >= 0) {
                        val sz = ex.readSampleData(d.getInputBuffer(ii)!!, 0)
                        if (sz < 0) {
                            d.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            d.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = d.dequeueOutputBuffer(dinfo, 5000)
                if (oi >= 0) {
                    if (dinfo.size > 0) {
                        if (e == null) {
                            val of = d.outputFormat
                            ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            inRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (ch < 1 || ch > 2) throw IllegalStateException("$ch-channel audio isn't supported for WebM")
                            if (of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                of.getInteger(MediaFormat.KEY_PCM_ENCODING) != 2 /* ENCODING_PCM_16BIT */
                            ) throw IllegalStateException("unsupported audio sample format")
                            val ef = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, ch)
                            ef.setInteger(MediaFormat.KEY_BIT_RATE, if (ch == 1) 64_000 else 128_000)
                            val en = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                            enc = en
                            en.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            en.start()
                            e = en
                        }
                        val ob = d.getOutputBuffer(oi)!!
                        ob.position(dinfo.offset)
                        ob.limit(dinfo.offset + dinfo.size)
                        val sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val n = sb.remaining()
                        val chunk = ShortArray(n)
                        sb.get(chunk)
                        if (baseUs < 0) baseUs = dinfo.presentationTimeUs
                        resampleAppend(chunk, n / ch)
                    }
                    d.releaseOutputBuffer(oi, false)
                    if (dinfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decDone = true
                }
                if (e != null) { feedEncoder(false); drainEncoder(false) }
            }

            val en = e ?: throw IllegalStateException("no audio samples could be decoded")
            feedEncoder(true)
            while (true) {
                val idx = en.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    en.queueInputBuffer(idx, 0, 0, baseUs + fedFrames * 1_000_000L / 48000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
                check()
            }
            val deadline = System.currentTimeMillis() + 60_000
            while (!drainEncoder(true)) {
                check()
                if (System.currentTimeMillis() > deadline) throw IllegalStateException("audio encoder did not finish")
            }

            if (packets.isEmpty()) throw IllegalStateException("audio encoder produced no data")
            val head: ByteArray = opusHead ?: run {
                val b = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
                b.put("OpusHead".toByteArray(Charsets.US_ASCII))
                b.put(1.toByte()); b.put(ch.toByte()); b.putShort(312.toShort())
                b.putInt(48000); b.putShort(0.toShort()); b.put(0.toByte())
                b.array()
            }
            val preSkip = (head[10].toInt() and 0xFF) or ((head[11].toInt() and 0xFF) shl 8)
            return Result(packets, head, ch, preSkip * 1_000_000_000L / 48000)
        } finally {
            runCatching { enc?.stop() }
            runCatching { enc?.release() }
            runCatching { dec?.stop() }
            runCatching { dec?.release() }
            runCatching { ex.release() }
        }
    }
}
