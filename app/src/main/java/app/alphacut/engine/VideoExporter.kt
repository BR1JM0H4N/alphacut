package app.alphacut.engine

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import app.alphacut.ExportResult
import app.alphacut.OutputMode
import app.alphacut.RefineParams
import app.alphacut.SizeOption
import app.alphacut.VideoInfo
import app.alphacut.mimeFor
import app.alphacut.outputDir
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.min

private class Pkt(val pts: Long, val key: Boolean, val data: ByteArray)

/**
 * Sequential hardware decode -> ML Kit mask -> edge refiner -> encode.
 *  MATTE / GREEN / PACKED : H.264 MP4 (GREEN and PACKED carry the original sound, copied without re-encoding)
 *  WEBM                   : VP8 colour stream + VP8 alpha stream muxed as a transparent WebM, sound re-encoded to Opus
 */
object VideoExporter {

    suspend fun export(
        context: Context,
        info: VideoInfo,
        mode: OutputMode,
        sizeOpt: SizeOption,
        params: RefineParams,
        withAudio: Boolean,
        onPhase: (String) -> Unit,
        onProgress: (frame: Int, total: Int, elapsedMs: Long) -> Unit
    ): ExportResult {
        val t0 = System.currentTimeMillis()
        val webm = mode == OutputMode.WEBM
        val encMime = if (webm) MediaFormat.MIMETYPE_VIDEO_VP8 else MediaFormat.MIMETYPE_VIDEO_AVC
        val job = currentCoroutineContext()[Job]

        val dir = outputDir()
        dir.mkdirs()
        val base = info.name.substringBeforeLast('.')
            .replace(Regex("[^A-Za-z0-9_-]+"), "_").take(40).ifEmpty { "video" }
        val outFile = File(dir, "${base}_${mode.prefix}_${System.currentTimeMillis()}.${mode.ext}")

        var note: String? = null
        var exRef: MediaExtractor? = null
        var decRef: MediaCodec? = null
        var encRef: MediaCodec? = null
        var encARef: MediaCodec? = null
        var muxRef: MediaMuxer? = null
        var writerRef: MatroskaWriter? = null
        var segRef: Segmenter? = null
        var audioEx: MediaExtractor? = null
        var muxing = false
        var ok = false

        try {
            // ---------- input ----------
            val ex = MediaExtractor()
            exRef = ex
            ex.setDataSource(context, info.uri, null)
            var vt = -1
            for (i in 0 until ex.trackCount) {
                val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/")) { vt = i; break }
            }
            if (vt < 0) throw IllegalStateException("No video track")
            ex.selectTrack(vt)
            val inFmt = ex.getTrackFormat(vt)
            val mime = inFmt.getString(MediaFormat.KEY_MIME)!!
            val dw = inFmt.getInteger(MediaFormat.KEY_WIDTH)
            val dh = inFmt.getInteger(MediaFormat.KEY_HEIGHT)
            val rot = if (inFmt.containsKey(MediaFormat.KEY_ROTATION)) inFmt.getInteger(MediaFormat.KEY_ROTATION) else 0
            val fps = info.fps
            val estTotal = (info.durationUs / 1_000_000.0 * fps).toInt()

            val stdSrc = if (inFmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) inFmt.getInteger(MediaFormat.KEY_COLOR_STANDARD)
            else if (max(dw, dh) >= 1280) MediaFormat.COLOR_STANDARD_BT709 else MediaFormat.COLOR_STANDARD_BT601_NTSC
            val bt601 = stdSrc == MediaFormat.COLOR_STANDARD_BT601_NTSC || stdSrc == MediaFormat.COLOR_STANDARD_BT601_PAL
            val tagStd = if (bt601) MediaFormat.COLOR_STANDARD_BT601_NTSC else MediaFormat.COLOR_STANDARD_BT709
            val gY = if (bt601) 145 else 173   // pure green in limited-range YUV
            val gU = if (bt601) 54 else 42
            val gV = if (bt601) 34 else 26

            val (rw, rh) = if (rot == 90 || rot == 270) dh to dw else dw to dh

            // ---------- sound ----------
            val wantAudio = withAudio && mode != OutputMode.MATTE
            var audioFmt: MediaFormat? = null                       // MP4: copied as-is
            var audioPackets: List<MatroskaWriter.AudioPacket> = emptyList()   // WebM: Opus
            var audioTrackInfo: MatroskaWriter.AudioTrack? = null
            if (wantAudio && webm) {
                onPhase("Converting sound…")
                try {
                    val r = AudioOpus.transcode(context, info.uri) { job?.ensureActive() }
                    if (r != null) {
                        audioPackets = r.packets
                        audioTrackInfo = MatroskaWriter.AudioTrack(48000, r.channels, r.opusHead, r.preSkipNs)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    note = "Sound was not included: ${e.message ?: e.javaClass.simpleName}"
                }
                onPhase("")
            } else if (wantAudio) {
                try {
                    val aex = MediaExtractor()
                    aex.setDataSource(context, info.uri, null)
                    var at = -1
                    for (i in 0 until aex.trackCount) {
                        val m = aex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                        if (m.startsWith("audio/")) { at = i; break }
                    }
                    if (at >= 0) {
                        val af = aex.getTrackFormat(at)
                        val am = af.getString(MediaFormat.KEY_MIME)
                        if (am == MediaFormat.MIMETYPE_AUDIO_AAC || am == MediaFormat.MIMETYPE_AUDIO_AMR_NB ||
                            am == MediaFormat.MIMETYPE_AUDIO_AMR_WB
                        ) {
                            aex.selectTrack(at)
                            audioFmt = af
                            audioEx = aex
                        } else {
                            aex.release()
                            note = "Sound was not included: $am audio can't be copied into an MP4."
                        }
                    } else {
                        aex.release()
                    }
                } catch (e: Exception) {
                    note = "Sound was not included: ${e.message ?: e.javaClass.simpleName}"
                }
            }

            // ---------- encoder(s) + output size ----------
            val enc = MediaCodec.createEncoderByType(encMime)
            encRef = enc
            val vc = enc.codecInfo.getCapabilitiesForType(encMime).videoCapabilities
            val wa = max(2, vc.widthAlignment)
            val ha = max(2, vc.heightAlignment)
            var sc = min(1f, sizeOpt.maxSide.toFloat() / max(rw, rh))
            var tw0 = 2
            var th0 = 2
            while (true) {
                tw0 = max(wa, (rw * sc).toInt() / wa * wa)
                th0 = max(ha, (rh * sc).toInt() / ha * ha)
                val ow0 = if (mode == OutputMode.PACKED) tw0 * 2 else tw0
                if (vc.isSizeSupported(ow0, th0) || sc < 0.05f) break
                sc *= 0.85f
            }
            val tw = tw0
            val th = th0
            val ow = if (mode == OutputMode.PACKED) tw * 2 else tw
            val cw = ow / 2
            val ch = th / 2

            fun videoFormat(bpp: Double): MediaFormat {
                val brRaw = (ow.toLong() * th * fps * bpp).toLong().coerceIn(500_000L, 200_000_000L).toInt()
                return MediaFormat.createVideoFormat(encMime, ow, th).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                    setInteger(MediaFormat.KEY_BIT_RATE, vc.bitrateRange.clamp(brRaw))
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, tagStd)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    if (webm) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
            }

            val colorBpp = when (mode) {
                OutputMode.MATTE -> 0.08
                OutputMode.GREEN, OutputMode.PACKED -> 0.2
                OutputMode.WEBM -> 0.12
            }
            enc.configure(videoFormat(colorBpp), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            val encA: MediaCodec? = if (webm) {
                val ea = MediaCodec.createEncoderByType(encMime)
                encARef = ea
                ea.configure(videoFormat(0.05), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                ea.start()
                ea
            } else null

            val muxer: MediaMuxer? = if (!webm) {
                MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxRef = it }
            } else null
            val writer: MatroskaWriter? = if (webm) MatroskaWriter(outFile).also { writerRef = it } else null
            writer?.start(
                MatroskaWriter.VideoTrack("V_VP8", tw, th, fps, true, if (bt601) 6 else 1),
                audioTrackInfo
            )
            writer?.setAudioPackets(audioPackets)

            // ---------- decoder ----------
            inFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val dec = MediaCodec.createDecoderByType(mime)
            decRef = dec
            dec.configure(inFmt, null, null, 0)
            dec.start()

            // ---------- MP4 output (with optional sound passthrough) ----------
            val einfo = MediaCodec.BufferInfo()
            var track = -1
            var audioTrack = -1
            var audioDone = false
            val abuf = ByteBuffer.allocate(1 shl 20)
            val ainfo = MediaCodec.BufferInfo()

            fun pumpAudio(upToUs: Long) {
                val a = audioEx ?: return
                if (audioDone || !muxing || audioTrack < 0) return
                try {
                    val m = muxer!!
                    while (true) {
                        val t = a.sampleTime
                        if (t < 0) { audioDone = true; return }
                        if (t > upToUs) return
                        abuf.clear()
                        val sz = a.readSampleData(abuf, 0)
                        if (sz < 0) { audioDone = true; return }
                        val fl = if ((a.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        ainfo.set(0, sz, t, fl)
                        m.writeSampleData(audioTrack, abuf, ainfo)
                        a.advance()
                    }
                } catch (e: Exception) {
                    audioDone = true
                    note = "Sound may be cut short: ${e.message ?: e.javaClass.simpleName}"
                }
            }

            fun drainMp4(end: Boolean) {
                val m = muxer!!
                while (true) {
                    val idx = enc.dequeueOutputBuffer(einfo, if (end) 10_000 else 0)
                    when {
                        idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end) return
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            track = m.addTrack(enc.outputFormat)
                            val af = audioFmt
                            if (af != null) {
                                try {
                                    audioTrack = m.addTrack(af)
                                } catch (e: Exception) {
                                    audioTrack = -1
                                    note = "Sound was not included: ${e.message ?: e.javaClass.simpleName}"
                                }
                            }
                            m.start(); muxing = true
                        }
                        idx >= 0 -> {
                            val buf = enc.getOutputBuffer(idx)!!
                            if (einfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) einfo.size = 0
                            if (einfo.size > 0 && muxing) {
                                m.writeSampleData(track, buf, einfo)
                                pumpAudio(einfo.presentationTimeUs)
                            }
                            enc.releaseOutputBuffer(idx, false)
                            if (einfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                        }
                    }
                }
            }

            // ---------- WebM output: pair colour + alpha packets by timestamp ----------
            val colorQ = ArrayDeque<Pkt>()
            val alphaQ = ArrayDeque<Pkt>()
            val pinfo = MediaCodec.BufferInfo()

            fun pull(e: MediaCodec, q: ArrayDeque<Pkt>, wait: Boolean): Boolean {
                while (true) {
                    val idx = e.dequeueOutputBuffer(pinfo, if (wait) 10_000 else 0)
                    when {
                        idx == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                        idx >= 0 -> {
                            val buf = e.getOutputBuffer(idx)!!
                            if (pinfo.size > 0 && (pinfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                val b = ByteArray(pinfo.size)
                                buf.position(pinfo.offset)
                                buf.limit(pinfo.offset + pinfo.size)
                                buf.get(b)
                                q.addLast(Pkt(pinfo.presentationTimeUs, (pinfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0, b))
                            }
                            e.releaseOutputBuffer(idx, false)
                            if (pinfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                        }
                    }
                }
            }

            fun pair() {
                val w = writer!!
                while (!colorQ.isEmpty() && !alphaQ.isEmpty()) {
                    val c = colorQ.peekFirst()!!
                    val a = alphaQ.peekFirst()!!
                    if (c.pts == a.pts) {
                        w.writeVideo(c.pts, c.key, c.data, a.data)
                        colorQ.removeFirst(); alphaQ.removeFirst()
                    } else if (c.pts < a.pts) colorQ.removeFirst() else alphaQ.removeFirst()
                }
            }

            fun drainWebm(end: Boolean) {
                val ea = encA!!
                if (!end) {
                    pull(enc, colorQ, false)
                    pull(ea, alphaQ, false)
                    pair()
                    return
                }
                val deadline = System.currentTimeMillis() + 180_000
                var ce = false
                var ae = false
                while (!(ce && ae)) {
                    if (!ce) ce = pull(enc, colorQ, true)
                    if (!ae) ae = pull(ea, alphaQ, true)
                    pair()
                    if (System.currentTimeMillis() > deadline) throw IllegalStateException("The video encoder did not finish")
                }
                pair()
            }

            fun drainAll(end: Boolean) { if (webm) drainWebm(end) else drainMp4(end) }

            fun nextInput(e: MediaCodec): Int {
                while (true) {
                    val i = e.dequeueInputBuffer(10_000)
                    if (i >= 0) return i
                    drainAll(false)
                }
            }

            // ---------- segmentation + refiner ----------
            val seg = Segmentation.getClient(
                SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                    .enableRawSizeMask()
                    .build()
            )
            segRef = seg
            val refiner = EdgeRefiner(tw, th)

            val xmap = IntArray(tw) { ((it.toLong() * rw) / tw).toInt() }
            val ymap = IntArray(th) { ((it.toLong() * rh) / th).toInt() }
            // upright (ux,uy) -> decoded frame (sx,sy): sx = sx0 + sxx*ux + sxy*uy ; sy = sy0 + syx*ux + syy*uy
            val rc = when (rot) {
                90 -> intArrayOf(0, 0, 1, dh - 1, -1, 0)
                180 -> intArrayOf(dw - 1, -1, 0, dh - 1, 0, -1)
                270 -> intArrayOf(dw - 1, 0, -1, 0, 1, 0)
                else -> intArrayOf(0, 1, 0, 0, 0, 1)
            }
            val sx0 = rc[0]; val sxx = rc[1]; val sxy = rc[2]
            val sy0 = rc[3]; val syx = rc[4]; val syy = rc[5]

            val am = ByteArray(tw * th)
            val lumaOut = ByteArray(tw * th)
            val yo = ByteArray(ow * th)
            val uo = ByteArray(cw * ch)
            val vo = ByteArray(cw * ch)
            val chroma128 = ByteArray(ow) { 128.toByte() }
            val xoffY = IntArray(tw)
            var maskArr = FloatArray(0)
            var sY = ByteArray(0)
            var sU = ByteArray(0)
            var sV = ByteArray(0)

            fun grab(p: Image.Plane, cur: ByteArray): ByteArray {
                val b = p.buffer
                b.rewind()
                val len = b.remaining()
                val a = if (cur.size >= len) cur else ByteArray(len)
                b.get(a, 0, len)
                return a
            }

            // copy a plane set into an encoder input image (u/v == null -> neutral chroma)
            fun feed(e: MediaCodec, yArr: ByteArray, uArr: ByteArray?, vArr: ByteArray?, w: Int, pts: Long) {
                val idx = nextInput(e)
                val ei = e.getInputImage(idx) ?: throw IllegalStateException("This phone's encoder doesn't accept flexible YUV input")
                val yp = ei.planes[0]
                val yb = yp.buffer
                if (yp.rowStride == w) {
                    yb.position(0)
                    yb.put(yArr, 0, w * th)
                } else {
                    for (r in 0 until th) {
                        yb.position(r * yp.rowStride)
                        yb.put(yArr, r * w, w)
                    }
                }
                val cwid = w / 2
                for (p in 1..2) {
                    val pl = ei.planes[p]
                    val pb = pl.buffer
                    val ps = pl.pixelStride
                    val rs = pl.rowStride
                    val src = if (p == 1) uArr else vArr
                    if (src == null) {
                        val rowBytes = (cwid - 1) * ps + 1
                        for (r in 0 until ch) {
                            pb.position(r * rs)
                            pb.put(chroma128, 0, rowBytes)
                        }
                    } else if (ps == 1) {
                        for (r in 0 until ch) {
                            pb.position(r * rs)
                            pb.put(src, r * cwid, cwid)
                        }
                    } else {
                        for (r in 0 until ch) {
                            val b0 = r * rs
                            val sb = r * cwid
                            for (c in 0 until cwid) pb.put(b0 + c * ps, src[sb + c])
                        }
                    }
                }
                e.queueInputBuffer(idx, 0, w * th * 3 / 2, pts, 0)
            }

            fun frame(img: Image, pts: Long) {
                val p0 = img.planes[0]
                val p1 = img.planes[1]
                val p2 = img.planes[2]
                sY = grab(p0, sY); sU = grab(p1, sU); sV = grab(p2, sV)
                val yrs = p0.rowStride; val yps = p0.pixelStride
                val urs = p1.rowStride; val ups = p1.pixelStride
                val vrs = p2.rowStride; val vps = p2.pixelStride

                // 1) upright luma at output size (also the guide for edge refinement)
                val c0 = sy0 * yrs + sx0 * yps
                val cxc = syx * yrs + sxx * yps
                val cyc = syy * yrs + sxy * yps
                for (x in 0 until tw) xoffY[x] = cxc * xmap[x]
                val sy_ = sY
                for (y in 0 until th) {
                    val rb = c0 + cyc * ymap[y]
                    val ob = y * tw
                    for (x in 0 until tw) lumaOut[ob + x] = sy_[rb + xoffY[x]]
                }

                // 2) mask -> refined alpha
                val mask = Tasks.await(seg.process(InputImage.fromMediaImage(img, rot)))
                val mlen = mask.width * mask.height
                if (maskArr.size != mlen) maskArr = FloatArray(mlen)
                val mb = mask.buffer
                mb.rewind()
                mb.asFloatBuffer().get(maskArr)
                refiner.refine(maskArr, mask.width, mask.height, lumaOut, params, true, am)

                // 3) Y plane
                when (mode) {
                    OutputMode.MATTE -> {
                        for (i in 0 until tw * th) {
                            val a = am[i].toInt() and 0xFF
                            yo[i] = (16 + a * 219 / 255).toByte()
                        }
                    }
                    OutputMode.GREEN -> {
                        for (i in 0 until tw * th) {
                            val a = am[i].toInt() and 0xFF
                            val ys = lumaOut[i].toInt() and 0xFF
                            yo[i] = ((a * ys + (255 - a) * gY) / 255).toByte()
                        }
                    }
                    OutputMode.PACKED -> {
                        for (y in 0 until th) {
                            val ob = y * ow
                            val ab = y * tw
                            for (x in 0 until tw) {
                                yo[ob + x] = lumaOut[ab + x]
                                val a = am[ab + x].toInt() and 0xFF
                                yo[ob + tw + x] = (16 + a * 219 / 255).toByte()
                            }
                        }
                    }
                    OutputMode.WEBM -> {}  // colour stream uses lumaOut directly, alpha stream uses am
                }

                // 4) chroma (matte mode is neutral grey; WebM keeps the original colours untouched)
                if (mode != OutputMode.MATTE) {
                    val su_ = sU
                    val sv_ = sV
                    val cwl = tw / 2
                    for (r in 0 until ch) {
                        val y = r * 2
                        val uy = ymap[y]
                        val sxBase = sx0 + sxy * uy
                        val syBase = sy0 + syy * uy
                        val ob = r * cw
                        for (c in 0 until cwl) {
                            val ux = xmap[c * 2]
                            val sx = sxBase + sxx * ux
                            val sy = syBase + syx * ux
                            val ui = (sy shr 1) * urs + (sx shr 1) * ups
                            val vi = (sy shr 1) * vrs + (sx shr 1) * vps
                            var u = su_[ui].toInt() and 0xFF
                            var v = sv_[vi].toInt() and 0xFF
                            if (mode == OutputMode.GREEN) {
                                val i = y * tw + c * 2
                                val a = ((am[i].toInt() and 0xFF) + (am[i + 1].toInt() and 0xFF) +
                                        (am[i + tw].toInt() and 0xFF) + (am[i + tw + 1].toInt() and 0xFF)) shr 2
                                u = (a * u + (255 - a) * gU) / 255
                                v = (a * v + (255 - a) * gV) / 255
                            }
                            uo[ob + c] = u.toByte()
                            vo[ob + c] = v.toByte()
                        }
                        if (mode == OutputMode.PACKED) {
                            for (c in cwl until cw) {
                                uo[ob + c] = 128.toByte()
                                vo[ob + c] = 128.toByte()
                            }
                        }
                    }
                }

                // 5) hand to the encoder(s)
                if (webm) {
                    feed(enc, lumaOut, uo, vo, tw, pts)
                    feed(encA!!, am, null, null, tw, pts)   // alpha plane goes in as luma (0..255), neutral chroma
                } else if (mode == OutputMode.MATTE) {
                    feed(enc, yo, null, null, ow, pts)
                } else {
                    feed(enc, yo, uo, vo, ow, pts)
                }
                drainAll(false)
            }

            // ---------- main loop ----------
            val dinfo = MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            var n = 0
            var lastPts = 0L
            while (!outDone) {
                currentCoroutineContext().ensureActive()
                if (!inDone) {
                    val ii = dec.dequeueInputBuffer(2000)
                    if (ii >= 0) {
                        val sz = ex.readSampleData(dec.getInputBuffer(ii)!!, 0)
                        if (sz < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            dec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = dec.dequeueOutputBuffer(dinfo, 2000)
                if (oi >= 0) {
                    if (dinfo.size > 0) {
                        val img = dec.getOutputImage(oi)
                        if (img != null) {
                            lastPts = dinfo.presentationTimeUs
                            frame(img, lastPts)
                            n++
                            if (n % 3 == 0) onProgress(n, max(estTotal, n), System.currentTimeMillis() - t0)
                        }
                    }
                    dec.releaseOutputBuffer(oi, false)
                    if (dinfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                }
            }
            if (n == 0) throw IllegalStateException("No frames could be decoded from this video")

            onPhase("Finishing…")
            val e1 = nextInput(enc)
            enc.queueInputBuffer(e1, 0, 0, lastPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            if (encA != null) {
                val e2 = nextInput(encA)
                encA.queueInputBuffer(e2, 0, 0, lastPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drainAll(true)
            if (webm) {
                writer!!.finish(lastPts + 1_000_000L / max(fps, 1))
            } else {
                pumpAudio(Long.MAX_VALUE)
                if (muxing) { muxer!!.stop(); muxing = false }
            }
            onProgress(n, n, System.currentTimeMillis() - t0)
            ok = true
        } finally {
            runCatching { segRef?.close() }
            runCatching { decRef?.stop() }
            runCatching { decRef?.release() }
            runCatching { encRef?.stop() }
            runCatching { encRef?.release() }
            runCatching { encARef?.stop() }
            runCatching { encARef?.release() }
            runCatching { if (muxing) muxRef?.stop() }
            runCatching { muxRef?.release() }
            runCatching { writerRef?.close() }
            runCatching { audioEx?.release() }
            runCatching { exRef?.release() }
            if (!ok) outFile.delete()
        }

        MediaScannerConnection.scanFile(context, arrayOf(outFile.path), arrayOf(mimeFor(outFile)), null)
        return ExportResult(outFile, note)
    }
}
