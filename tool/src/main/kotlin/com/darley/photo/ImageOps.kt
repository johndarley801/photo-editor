package com.darley.photo

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM image pipeline (no Android classes) so it can be tested on a desktop JVM.
 * Pixels are ARGB ints. Same math as the v10 desktop-tested pipeline.
 */
object ImageOps {

    class Result {
        var px: IntArray = IntArray(0)
        var w = 0
        var h = 0
    }

    private fun sat(x: Float): Float = if (x < 0f) 0f else if (x > 1f) 1f else x

    /**
     * p: [0] exposure EV -2..2, [1] temperature -1..1 (+=warmer), [2] tint -1..1 (+=magenta/-=green),
     * [3] brilliance -1..1, [4] contrast -1..1, [5] saturation -1..1, [6] straighten degrees -5..5.
     * Shorter arrays are zero-padded. Straighten runs first (auto-cropped to the largest centred
     * rectangle with the photo's own aspect, so no blank corners), then crop, then tone.
     * crop: scale 1.0 = full crop window down to 0.2 (5x zoom); fx,fy pan position 0..1 (0.5 = centred).
     * aspectWIn/aspectHIn choose the crop window's shape: 0/0 keeps the photo's own aspect;
     * otherwise the window is the largest rectangle of that aspect that fits the frame.
     */
    fun process(srcIn: IntArray, wIn: Int, hIn: Int, p: FloatArray, vmode: Int, scaleIn: Float, fxIn: Float, fyIn: Float, aspectWIn: Int = 0, aspectHIn: Int = 0): Result {
        val P = FloatArray(7)
        for (i in p.indices) if (i < 7) P[i] = p[i]
        var src = srcIn
        var w = wIn
        var h = hIn

        // --- Straighten: rotate about the centre (bilinear), then keep the largest centred rectangle
        // with the original aspect ratio that holds no blank corners. 0 degrees = pixels untouched. ---
        var deg = P[6]
        if (deg < -5f) deg = -5f
        if (deg > 5f) deg = 5f
        if (abs(deg) > 0.01f) {
            val th = Math.toRadians(deg.toDouble())
            val c = cos(th)
            val s = sin(th)
            val cx = (w - 1) / 2.0
            val cy = (h - 1) / 2.0
            val rot = IntArray(w * h)
            for (y in 0 until h) {
                val ry = y - cy
                for (x in 0 until w) {
                    val rx = x - cx
                    var sx = c * rx + s * ry + cx
                    var sy = -s * rx + c * ry + cy
                    if (sx < 0) sx = 0.0
                    if (sx > w - 1.001) sx = (w - 1.001)
                    if (sy < 0) sy = 0.0
                    if (sy > h - 1.001) sy = (h - 1.001)
                    val x0 = sx.toInt()
                    val y0 = sy.toInt()
                    rot[y * w + x] = bilin(src, w, x0, y0, sx - x0, sy - y0)
                }
            }
            val ac = cos(abs(th))
            val asin = sin(abs(th))
            val lam = min(w / (w * ac + h * asin), h / (w * asin + h * ac))
            val iw = max(1, floor(w * lam).toInt())
            val ih = max(1, floor(h * lam).toInt())
            val ix = (w - iw) / 2
            val iy = (h - ih) / 2
            val tmp = IntArray(iw * ih)
            for (y in 0 until ih) System.arraycopy(rot, (y + iy) * w + ix, tmp, y * iw, iw)
            src = tmp
            w = iw
            h = ih
        }

        // --- Crop: the window is the largest rectangle of the chosen aspect that fits
        // the frame; uniform scale within it means the window can never distort. ---
        var scale = scaleIn
        if (scale < 0.05f) scale = 0.05f
        if (scale > 1f) scale = 1f
        val aw = if (aspectWIn > 0) aspectWIn else w
        val ah = if (aspectHIn > 0) aspectHIn else h
        var bw = w
        var bh = (w.toLong() * ah / aw).toInt()
        if (bh > h) {
            bh = h
            bw = (h.toLong() * aw / ah).toInt()
        }
        val ow = max(1, round(bw * scale).toInt())
        val oh = max(1, round(bh * scale).toInt())
        var fx = fxIn
        var fy = fyIn
        if (fx < 0f) fx = 0f
        if (fx > 1f) fx = 1f
        if (fy < 0f) fy = 0f
        if (fy > 1f) fy = 1f
        val x0 = round(fx * (w - ow)).toInt()
        val y0 = round(fy * (h - oh)).toInt()
        val out = IntArray(ow * oh)
        for (y in 0 until oh) System.arraycopy(src, (y + y0) * w + x0, out, y * ow, ow)

        // --- Colour/tone. ---
        val ex = 2.0.pow(P[0].toDouble()).toFloat()           // exposure, EV
        val wr = 1f + 0.25f * P[1]
        val wb = 1f - 0.25f * P[1]                            // temperature: warm = more red, less blue
        val tg = 1f - 0.20f * P[2]
        val tr = 1f + 0.10f * P[2]
        val tb = 1f + 0.10f * P[2]                            // tint: +=magenta (r,b up, g down), -=green
        val br = P[3]                                         // brilliance
        var ck = 1f + 0.9f * P[4]
        if (ck < 0.05f) ck = 0.05f                            // contrast slope about mid grey
        val lut = IntArray(256)
        for (i in 0 until 256) {
            var x = sat(i / 255f * ex)
            // brilliance: lift shadows, ease highlights, gentle S-curve; reversed when negative
            x += br * 0.55f * (1 - x) * (1 - x) * (1 - x) * sqrt(x)  // shadow lift
            x -= br * 0.30f * x * x * x * (1 - x)                     // highlight recovery
            x = sat(x)
            if (br > 0) {
                val k = 1f + 0.10f * br * (1 - x)
                x = sat((x - 0.5f) * k + 0.5f)                // gentle punch, eased off near white
            }
            x = sat((x - 0.5f) * ck + 0.5f)                   // contrast
            lut[i] = round(x * 255f).toInt()
        }
        val vib = 1f + 0.30f * max(0f, br)                    // vibrance: saturation lift, strongest on dull pixels
        var sak = 1f + P[5]
        if (sak < 0f) sak = 0f
        if (sak > 2f) sak = 2f                                // saturation scale
        for (i in out.indices) {
            val q = out[i]
            var r = (q shr 16) and 255
            var g = (q shr 8) and 255
            var b = q and 255
            r = min(255, round(r * wr * tr).toInt())
            g = min(255, round(g * tg).toInt())
            b = min(255, round(b * wb * tb).toInt())
            r = lut[r]
            g = lut[g]
            b = lut[b]
            if (vib != 1f) {
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val grey = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val s = if (mx == 0) 0f else (mx - mn) / mx.toFloat()
                val k = 1f + (vib - 1f) * (1f - s)
                r = min(255, max(0, round(grey + (r - grey) * k).toInt()))
                g = min(255, max(0, round(grey + (g - grey) * k).toInt()))
                b = min(255, max(0, round(grey + (b - grey) * k).toInt()))
            }
            if (sak != 1f) {
                val grey = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = min(255, max(0, round(grey + (r - grey) * sak).toInt()))
                g = min(255, max(0, round(grey + (g - grey) * sak).toInt()))
                b = min(255, max(0, round(grey + (b - grey) * sak).toInt()))
            }
            if (vmode > 0) {
                var y = round(0.2126f * r + 0.7152f * g + 0.0722f * b).toInt()
                if (vmode == 2) y = round(min(4, y / 51.2f.toInt()) * 255f / 4f).toInt()
                r = y
                g = y
                b = y
            }
            out[i] = -0x1000000 or (r shl 16) or (g shl 8) or b
        }
        val res = Result()
        res.px = out
        res.w = ow
        res.h = oh
        return res
    }

    private fun bilin(src: IntArray, w: Int, x0: Int, y0: Int, fx: Double, fy: Double): Int {
        val p00 = src[y0 * w + x0]
        val p10 = src[y0 * w + x0 + 1]
        val p01 = src[(y0 + 1) * w + x0]
        val p11 = src[(y0 + 1) * w + x0 + 1]
        val w00 = (1 - fx) * (1 - fy)
        val w10 = fx * (1 - fy)
        val w01 = (1 - fx) * fy
        val w11 = fx * fy
        val r = (((p00 shr 16) and 255) * w00 + ((p10 shr 16) and 255) * w10 + ((p01 shr 16) and 255) * w01 + ((p11 shr 16) and 255) * w11).roundToInt()
        val g = (((p00 shr 8) and 255) * w00 + ((p10 shr 8) and 255) * w10 + ((p01 shr 8) and 255) * w01 + ((p11 shr 8) and 255) * w11).roundToInt()
        val b = ((p00 and 255) * w00 + (p10 and 255) * w10 + (p01 and 255) * w01 + (p11 and 255) * w11).roundToInt()
        return -0x1000000 or (r shl 16) or (g shl 8) or b
    }
}
