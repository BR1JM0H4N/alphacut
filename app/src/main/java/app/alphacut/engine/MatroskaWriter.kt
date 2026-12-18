package app.alphacut.engine

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.ArrayDeque

/**
 * Minimal WebM (Matroska) muxer:
 *  - one VP8/VP9 video track, optionally with an alpha channel stored as BlockAdditional (BlockAddID 1, AlphaMode 1)
 *  - one optional Opus audio track, interleaved by timestamp
 * Pure JVM, no Android dependencies.
 */
class MatroskaWriter(file: File) : Closeable {

    class VideoTrack(
        val codecId: String, val width: Int, val height: Int, val fps: Int,
        val alpha: Boolean, val matrixCoefficients: Int // 1 = BT.709, 6 = BT.601
    )

    class AudioTrack(val sampleRate: Int, val channels: Int, val opusHead: ByteArray, val codecDelayNs: Long)

    class AudioPacket(val ptsUs: Long, val data: ByteArray)

    private val raf = RandomAccessFile(file, "rw")
    private var segmentDataStart = 0L
    private var segmentSizePos = 0L
    private var cuesPatchPos = 0L
    private var durationPatchPos = 0L
    private var hasAudio = false

    private var cluster: ByteArrayOutputStream? = null
    private var clusterStartMs = 0L
    private val cues = ArrayList<LongArray>() // [timeMs, clusterPosRelativeToSegmentData]
    private var lastVideoMs = -1L
    private val audioQ = ArrayDeque<AudioPacket>()
    private var finished = false

    fun start(video: VideoTrack, audio: AudioTrack?) {
        raf.setLength(0)
        hasAudio = audio != null

        // EBML header
        val ebml = el(0x1A45DFA3L,
            uintEl(0x4286, 1) + uintEl(0x42F7, 1) + uintEl(0x42F2, 4) + uintEl(0x42F3, 8) +
                    strEl(0x4282, "webm") + uintEl(0x4287, 4) + uintEl(0x4285, 2))
        raf.write(ebml)

        // Segment with a fixed-size (patchable) size field
        raf.write(idBytes(0x18538067L))
        segmentSizePos = raf.filePointer
        raf.write(ByteArray(8) { if (it == 0) 0x01 else 0x00 })
        segmentDataStart = raf.filePointer

        // SeekHead -> Cues (position patched at the end)
        val seekPos = idBytes(0x53AC) + byteArrayOf(0x88.toByte()) + ByteArray(8)
        val seek = el(0x4DBB, el(0x53AB, idBytes(0x1C53BB6BL)) + seekPos)
        val seekHead = el(0x114D9B74L, seek)
        cuesPatchPos = raf.filePointer + seekHead.size - 8
        raf.write(seekHead)

        // Info (Duration is the last child so its 8 payload bytes are the last 8 bytes)
        val info = el(0x1549A966L,
            uintEl(0x2AD7B1, 1_000_000) + strEl(0x4D80, "AlphaCut") + strEl(0x5741, "AlphaCut") +
                    idBytes(0x4489) + byteArrayOf(0x88.toByte()) + ByteArray(8))
        durationPatchPos = raf.filePointer + info.size - 8
        raf.write(info)

        // Tracks
        val videoPayload =
            uintEl(0xB0, video.width.toLong()) + uintEl(0xBA, video.height.toLong()) +
                    (if (video.alpha) uintEl(0x53C0, 1) else ByteArray(0)) +
                    el(0x55B0, uintEl(0x55B1, video.matrixCoefficients.toLong()) + uintEl(0x55B9, 1))
        val vTrack = el(0xAE,
            uintEl(0xD7, 1) + uintEl(0x73C5, 1) + uintEl(0x83, 1) + uintEl(0x9C, 0) +
                    uintEl(0x23E383, 1_000_000_000L / video.fps.coerceAtLeast(1)) +
                    strEl(0x86, video.codecId) + el(0xE0, videoPayload))
        var tracks = vTrack
        if (audio != null) {
            tracks += el(0xAE,
                uintEl(0xD7, 2) + uintEl(0x73C5, 2) + uintEl(0x83, 2) + uintEl(0x9C, 0) +
                        strEl(0x86, "A_OPUS") + uintEl(0x56AA, audio.codecDelayNs) + uintEl(0x56BB, 80_000_000L) +
                        el(0x63A2, audio.opusHead) +
                        el(0xE1, floatEl(0xB5, audio.sampleRate.toDouble()) + uintEl(0x9F, audio.channels.toLong()) + uintEl(0x6264, 16)))
        }
        raf.write(el(0x1654AE6BL, tracks))
    }

    /** Audio packets to be interleaved with video by timestamp. */
    fun setAudioPackets(list: List<AudioPacket>) { audioQ.clear(); audioQ.addAll(list) }

    fun writeVideo(ptsUs: Long, key: Boolean, data: ByteArray, alpha: ByteArray?) {
        val tMs = (ptsUs + 500) / 1000
        flushAudio(ptsUs)
        val c = cluster
        if (c == null || (key && tMs - clusterStartMs >= 1000) || tMs - clusterStartMs > 30_000) newCluster(tMs)
        val rel = (tMs - clusterStartMs).toInt()
        val cl = cluster!!
        if (alpha != null) {
            val group = el(0xA1, blockBytes(1, rel, 0x00, data)) +
                    el(0x75A1, el(0xA6, uintEl(0xEE, 1) + el(0xA5, alpha))) +
                    (if (key) ByteArray(0) else el(0xFB, sintBytes(-(tMs - lastVideoMs).coerceAtLeast(1))))
            cl.write(el(0xA0, group))
        } else {
            cl.write(el(0xA3, blockBytes(1, rel, if (key) 0x80 else 0x00, data)))
        }
        if (key) cues.add(longArrayOf(tMs, raf.length() - segmentDataStart))
        lastVideoMs = tMs
    }

    fun finish(durationUs: Long) {
        if (finished) return
        flushAudio(Long.MAX_VALUE)
        flushCluster()

        val cuesPos = raf.length() - segmentDataStart
        val points = ByteArrayOutputStream()
        for (cp in cues) {
            points.write(el(0xBB, uintEl(0xB3, cp[0]) + el(0xB7, uintEl(0xF7, 1) + uintEl(0xF1, cp[1]))))
        }
        raf.seek(raf.length())
        raf.write(el(0x1C53BB6BL, points.toByteArray()))

        patch(cuesPatchPos, be64(cuesPos))
        patch(segmentSizePos, be64((raf.length() - segmentDataStart) or (1L shl 56)))
        patch(durationPatchPos, be64(java.lang.Double.doubleToRawLongBits(durationUs / 1000.0)))
        finished = true
        raf.close()
    }

    override fun close() {
        if (!finished) runCatching { raf.close() }
    }

    // ---------------- internals ----------------

    private fun newCluster(tMs: Long) {
        flushCluster()
        clusterStartMs = tMs
        val b = ByteArrayOutputStream()
        b.write(uintEl(0xE7, tMs))
        cluster = b
    }

    private fun flushCluster() {
        val c = cluster ?: return
        raf.seek(raf.length())
        raf.write(el(0x1F43B675L, c.toByteArray()))
        cluster = null
    }

    private fun flushAudio(upToUs: Long) {
        while (audioQ.isNotEmpty() && audioQ.first().ptsUs <= upToUs) {
            val p = audioQ.removeFirst()
            val tMs = (p.ptsUs + 500) / 1000
            if (cluster == null) newCluster(tMs)
            val rel = (tMs - clusterStartMs).toInt()
            cluster!!.write(el(0xA3, blockBytes(2, rel, 0x80, p.data)))
        }
    }

    private fun patch(pos: Long, bytes: ByteArray) {
        raf.seek(pos)
        raf.write(bytes)
    }

    private fun be64(v: Long) = ByteArray(8) { ((v ushr (8 * (7 - it))) and 0xFF).toByte() }

    private fun blockBytes(track: Int, rel: Int, flags: Int, data: ByteArray) =
        byteArrayOf((0x80 or track).toByte(), (rel shr 8).toByte(), rel.toByte(), flags.toByte()) + data

    private fun idBytes(id: Long): ByteArray {
        var n = 1
        while ((id ushr (8 * n)) != 0L) n++
        return ByteArray(n) { ((id ushr (8 * (n - 1 - it))) and 0xFF).toByte() }
    }

    private fun sizeBytes(len: Long): ByteArray {
        var n = 1
        while (len >= (1L shl (7 * n)) - 1) n++
        val v = len or (1L shl (7 * n))
        return ByteArray(n) { ((v ushr (8 * (n - 1 - it))) and 0xFF).toByte() }
    }

    private fun el(id: Long, payload: ByteArray) = idBytes(id) + sizeBytes(payload.size.toLong()) + payload
    private fun el(id: Int, payload: ByteArray) = el(id.toLong(), payload)

    private fun uintBytes(v: Long): ByteArray {
        var n = 1
        while (n < 8 && (v ushr (8 * n)) != 0L) n++
        return ByteArray(n) { ((v ushr (8 * (n - 1 - it))) and 0xFF).toByte() }
    }

    private fun sintBytes(v: Long): ByteArray {
        var n = 1
        while (n < 8 && (v < -(1L shl (8 * n - 1)) || v >= (1L shl (8 * n - 1)))) n++
        return ByteArray(n) { ((v shr (8 * (n - 1 - it))) and 0xFF).toByte() }
    }

    private fun uintEl(id: Int, v: Long) = el(id, uintBytes(v))
    private fun uintEl(id: Int, v: Int) = el(id, uintBytes(v.toLong()))
    private fun strEl(id: Int, s: String) = el(id, s.toByteArray(Charsets.US_ASCII))
    private fun floatEl(id: Int, d: Double) = el(id, be64(java.lang.Double.doubleToRawLongBits(d)))
}
