package app.alphacut.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import app.alphacut.PreviewBg
import app.alphacut.PreviewView
import app.alphacut.RefineParams
import app.alphacut.VideoInfo
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/** Single-frame segmentation + live rendering for the editor preview. */
class PreviewEngine(private val context: Context) {

    class Frame(
        val w: Int, val h: Int,
        val argb: IntArray, val luma: ByteArray,
        val mask: FloatArray, val mw: Int, val mh: Int
    )

    private val seg = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .enableRawSizeMask()
            .build()
    )
    private val frameLock = Mutex()
    private val renderLock = Mutex()
    private var refiner: EdgeRefiner? = null
    private var refW = 0
    private var refH = 0
    private var alpha = ByteArray(0)

    suspend fun loadFrame(info: VideoInfo, timeUs: Long): Frame = frameLock.withLock {
        withContext(Dispatchers.Default) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, info.uri)
                val raw = mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: throw IllegalStateException("Could not read this frame")
                val s = min(1f, 1080f / max(raw.width, raw.height))
                var bmp = raw
                if (s < 1f) {
                    bmp = Bitmap.createScaledBitmap(
                        raw, max(2, (raw.width * s).toInt()), max(2, (raw.height * s).toInt()), true
                    )
                }
                if (bmp.config != Bitmap.Config.ARGB_8888) bmp = bmp.copy(Bitmap.Config.ARGB_8888, false)

                val w = bmp.width
                val h = bmp.height
                val argb = IntArray(w * h)
                bmp.getPixels(argb, 0, w, 0, 0, w, h)
                // limited-range luma (16..235) to match what the video decoder gives the exporter
                val luma = ByteArray(w * h)
                for (i in argb.indices) {
                    val c = argb[i]
                    val y = (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) shr 8
                    luma[i] = (16 + y * 219 / 255).toByte()
                }

                val m = Tasks.await(seg.process(InputImage.fromBitmap(bmp, 0)))
                val arr = FloatArray(m.width * m.height)
                val bb = m.buffer
                bb.rewind()
                bb.asFloatBuffer().get(arr)
                Frame(w, h, argb, luma, arr, m.width, m.height)
            } finally {
                mmr.release()
            }
        }
    }

    suspend fun render(f: Frame, p: RefineParams, view: PreviewView, bg: PreviewBg): Bitmap =
        renderLock.withLock {
            withContext(Dispatchers.Default) {
                val w = f.w
                val h = f.h
                val out = IntArray(w * h)
                if (view == PreviewView.ORIGINAL) {
                    System.arraycopy(f.argb, 0, out, 0, w * h)
                } else {
                    var r = refiner
                    if (r == null || refW != w || refH != h) {
                        r = EdgeRefiner(w, h)
                        refiner = r
                        refW = w; refH = h
                        alpha = ByteArray(w * h)
                    }
                    r.refine(f.mask, f.mw, f.mh, f.luma, p, false, alpha)

                    if (view == PreviewView.MATTE) {
                        for (i in 0 until w * h) {
                            val a = alpha[i].toInt() and 0xFF
                            out[i] = (0xFF shl 24) or (a shl 16) or (a shl 8) or a
                        }
                    } else {
                        var br = 0; var bgc = 0; var bb = 0
                        when (bg) {
                            PreviewBg.GREEN -> { br = 0; bgc = 255; bb = 0 }
                            PreviewBg.BLACK -> { br = 0; bgc = 0; bb = 0 }
                            PreviewBg.WHITE -> { br = 255; bgc = 255; bb = 255 }
                            PreviewBg.CHECKER -> {}
                        }
                        for (y in 0 until h) {
                            for (x in 0 until w) {
                                val i = y * w + x
                                if (bg == PreviewBg.CHECKER) {
                                    val g = if ((((x shr 4) + (y shr 4)) and 1) == 0) 0xE6 else 0xBD
                                    br = g; bgc = g; bb = g
                                }
                                val a = alpha[i].toInt() and 0xFF
                                val c = f.argb[i]
                                val rr = (a * ((c shr 16) and 0xFF) + (255 - a) * br) / 255
                                val gg = (a * ((c shr 8) and 0xFF) + (255 - a) * bgc) / 255
                                val b2 = (a * (c and 0xFF) + (255 - a) * bb) / 255
                                out[i] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or b2
                            }
                        }
                    }
                }
                Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
            }
        }

    fun close() {
        runCatching { seg.close() }
    }
}
