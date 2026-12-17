package app.alphacut.engine

import app.alphacut.RefineParams
import kotlin.math.max
import kotlin.math.min

/**
 * Turns the model's coarse 256x256 confidence mask into a clean, full-resolution alpha matte.
 *
 * Why edges look zigzag: the mask has ~4x fewer pixels than the video, so edges are staircases.
 * Pipeline (all heavy work at <=512 px, then applied to the full-res guide):
 *   1. upsample mask to working size, optional temporal blend
 *   2. blur it (smoothness) to remove the staircase
 *   3. guided filter (guide = video luma): snaps the edge to real image edges
 *   4. fold the result into per-pixel linear coefficients (A,B), upsample them to full size
 *      and evaluate  alpha = A * luma + B  against the FULL-RES luma, so edges are pixel-accurate
 *   5. contrast curve (edge position + feather) via a lookup table
 */
class EdgeRefiner(private val tw: Int, private val th: Int) {

    private val sc = min(1f, 512f / max(tw, th))
    private val ww = max(8, (tw * sc).toInt())
    private val wh = max(8, (th * sc).toInt())
    private val n = ww * wh
    private val direct = ww == tw && wh == th

    private val mW = FloatArray(n)
    private val prev = FloatArray(n)
    private var hasPrev = false
    private val tmp = FloatArray(n)
    private val scratch = FloatArray(n)
    private val t1 = FloatArray(n)
    private val iW = FloatArray(n)
    private val meanI = FloatArray(n)
    private val meanP = FloatArray(n)
    private val corrI = FloatArray(n)
    private val corrIp = FloatArray(n)
    private val aW = FloatArray(n)
    private val bW = FloatArray(n)
    private val lut = ByteArray(1024)

    // mask -> working-size tables (rebuilt if the mask size changes)
    private var tmw = 0
    private var tmh = 0
    private val mx0 = IntArray(ww); private val mx1 = IntArray(ww); private val mxw = FloatArray(ww)
    private val my0 = IntArray(wh); private val my1 = IntArray(wh); private val myw = FloatArray(wh)

    // working-size -> output tables
    private val ox0 = IntArray(tw); private val ox1 = IntArray(tw); private val oxw = FloatArray(tw)
    private val oy0 = IntArray(th); private val oy1 = IntArray(th); private val oyw = FloatArray(th)

    init {
        axis(tw, ww, ox0, ox1, oxw)
        axis(th, wh, oy0, oy1, oyw)
    }

    fun reset() { hasPrev = false }

    /**
     * @param mask  model confidence, mw*mh floats in 0..1
     * @param guide full-res luma (tw*th bytes), limited or full range both fine
     * @param temporal true while exporting a sequence (uses [RefineParams.stability])
     * @param out   tw*th alpha bytes
     */
    fun refine(
        mask: FloatArray, mw: Int, mh: Int,
        guide: ByteArray, p: RefineParams, temporal: Boolean, out: ByteArray
    ) {
        if (mw != tmw || mh != tmh) {
            tmw = mw; tmh = mh
            axis(ww, mw, mx0, mx1, mxw)
            axis(wh, mh, my0, my1, myw)
        }

        // 1. mask -> working size
        for (y in 0 until wh) {
            val r0 = my0[y] * mw
            val r1 = my1[y] * mw
            val wy = myw[y]
            val ob = y * ww
            for (x in 0 until ww) {
                val a0 = mx0[x]; val a1 = mx1[x]; val wx = mxw[x]
                val top = mask[r0 + a0] * (1f - wx) + mask[r0 + a1] * wx
                val bot = mask[r1 + a0] * (1f - wx) + mask[r1 + a1] * wx
                mW[ob + x] = top * (1f - wy) + bot * wy
            }
        }

        // 2. temporal blend
        val k = if (temporal) p.stability.coerceIn(0f, 1f) * 0.8f else 0f
        if (k > 0f && hasPrev) {
            for (i in 0 until n) mW[i] = mW[i] * (1f - k) + prev[i] * k
        }
        if (temporal) { System.arraycopy(mW, 0, prev, 0, n); hasPrev = true }

        // 3. smoothing (two box passes ~ gaussian)
        val rs = (p.smooth.coerceIn(0f, 1f) * 0.02f * ww).toInt()
        if (rs >= 1) {
            box(mW, tmp, scratch, rs)
            box(tmp, mW, scratch, rs)
        }

        // 4. guide at working size
        if (direct) {
            for (i in 0 until n) iW[i] = (guide[i].toInt() and 0xFF) / 255f
        } else {
            for (y in 0 until wh) {
                val y0 = y * th / wh
                val y1 = max(y0 + 1, (y + 1) * th / wh)
                for (x in 0 until ww) {
                    val x0 = x * tw / ww
                    val x1 = max(x0 + 1, (x + 1) * tw / ww)
                    var s = 0
                    var c = 0
                    for (yy in y0 until y1) {
                        val rb = yy * tw
                        for (xx in x0 until x1) { s += guide[rb + xx].toInt() and 0xFF; c++ }
                    }
                    iW[y * ww + x] = s / (255f * c)
                }
            }
        }

        // 5. guided filter -> coefficients A,B (already blended with the plain mask by 'snap')
        val snap = p.snap.coerceIn(0f, 1f)
        if (snap > 0.001f) {
            val r = max(2, (ww * 0.02f).toInt())
            val eps = 1e-3f
            box(iW, meanI, scratch, r)
            box(mW, meanP, scratch, r)
            for (i in 0 until n) t1[i] = iW[i] * iW[i]
            box(t1, corrI, scratch, r)
            for (i in 0 until n) t1[i] = iW[i] * mW[i]
            box(t1, corrIp, scratch, r)
            for (i in 0 until n) {
                val mi = meanI[i]
                val mp = meanP[i]
                val varI = corrI[i] - mi * mi
                val cov = corrIp[i] - mi * mp
                val a = cov / (varI + eps)
                aW[i] = a
                bW[i] = mp - a * mi
            }
            box(aW, tmp, scratch, r)
            box(bW, t1, scratch, r)
            for (i in 0 until n) {
                aW[i] = snap * tmp[i]
                bW[i] = snap * t1[i] + (1f - snap) * mW[i]
            }
        } else {
            for (i in 0 until n) { aW[i] = 0f; bW[i] = mW[i] }
        }

        // 6. curve: edge position + feather
        val center = 0.5f - p.shift.coerceIn(-1f, 1f) * 0.25f
        val width = 0.04f + p.feather.coerceIn(0f, 1f) * 0.5f
        val lo = center - width / 2f
        val inv = 1f / width
        for (i in 0 until 1024) {
            val c = i / 1023f
            val x = ((c - lo) * inv).coerceIn(0f, 1f)
            lut[i] = (x * x * (3f - 2f * x) * 255f + 0.5f).toInt().toByte()
        }

        // 7. evaluate at full resolution
        val k255 = 1f / 255f
        if (direct) {
            for (o in 0 until n) {
                val g = (guide[o].toInt() and 0xFF) * k255
                var c = aW[o] * g + bW[o]
                c = if (c < 0f) 0f else if (c > 1f) 1f else c
                out[o] = lut[(c * 1023f + 0.5f).toInt()]
            }
        } else {
            var o = 0
            for (y in 0 until th) {
                val r0 = oy0[y] * ww
                val r1 = oy1[y] * ww
                val wy = oyw[y]
                val wy1 = 1f - wy
                for (x in 0 until tw) {
                    val a0 = ox0[x]; val a1 = ox1[x]; val wx = oxw[x]
                    val wx1 = 1f - wx
                    val a = (aW[r0 + a0] * wx1 + aW[r0 + a1] * wx) * wy1 + (aW[r1 + a0] * wx1 + aW[r1 + a1] * wx) * wy
                    val b = (bW[r0 + a0] * wx1 + bW[r0 + a1] * wx) * wy1 + (bW[r1 + a0] * wx1 + bW[r1 + a1] * wx) * wy
                    val g = (guide[o].toInt() and 0xFF) * k255
                    var c = a * g + b
                    c = if (c < 0f) 0f else if (c > 1f) 1f else c
                    out[o] = lut[(c * 1023f + 0.5f).toInt()]
                    o++
                }
            }
        }
    }

    private fun axis(count: Int, m: Int, i0: IntArray, i1: IntArray, w: FloatArray) {
        for (i in 0 until count) {
            val s = ((i + 0.5f) * m / count - 0.5f).coerceIn(0f, (m - 1).toFloat())
            val a = s.toInt()
            i0[i] = a
            i1[i] = min(a + 1, m - 1)
            w[i] = s - a
        }
    }

    // mean filter with edge-clamped window, O(n) via running sums. src, dst, scratch must differ.
    private fun box(src: FloatArray, dst: FloatArray, scr: FloatArray, r: Int) {
        for (y in 0 until wh) {
            val row = y * ww
            var sum = 0f
            for (x in 0..min(r, ww - 1)) sum += src[row + x]
            for (x in 0 until ww) {
                val lo = max(x - r, 0)
                val hi = min(x + r, ww - 1)
                scr[row + x] = sum / (hi - lo + 1)
                val add = x + r + 1
                if (add < ww) sum += src[row + add]
                val rem = x - r
                if (rem >= 0) sum -= src[row + rem]
            }
        }
        for (x in 0 until ww) {
            var sum = 0f
            for (y in 0..min(r, wh - 1)) sum += scr[y * ww + x]
            for (y in 0 until wh) {
                val lo = max(y - r, 0)
                val hi = min(y + r, wh - 1)
                dst[y * ww + x] = sum / (hi - lo + 1)
                val add = y + r + 1
                if (add < wh) sum += scr[add * ww + x]
                val rem = y - r
                if (rem >= 0) sum -= scr[rem * ww + x]
            }
        }
    }
}
