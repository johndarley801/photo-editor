package com.darley.photo

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Kotlin port of the v10 desktop-JVM ImageOps tests (the 6 pure-JVM cases from
 * UiTest.java; the Robolectric UI cases have no v11 equivalent yet).
 * ImageOps is pure JVM, so these run as ordinary unit tests.
 */
class ImageOpsTest {

    private fun grayRamp(w: Int): IntArray {
        val px = IntArray(w)
        for (i in 0 until w) {
            val v = 32 + i * 28
            px[i] = -0x1000000 or (v shl 16) or (v shl 8) or v
        }
        return px
    }

    @Test
    fun cropAspectModes() {
        // aspect windows fit inside the frame; 5x zoom shrinks them uniformly
        val w = 400
        val h = 300
        val px = IntArray(w * h)
        for (i in px.indices) px[i] = -0x1000000 or i
        // 4:5 portrait window fits by height: 240x300 at full scale
        val p45 = ImageOps.process(px, w, h, FloatArray(4), 0, 1f, 0.5f, 0.5f, 4, 5)
        assertEquals(240, p45.w)
        assertEquals(300, p45.h)
        // 9:16 fits by height: 168x300
        val p916 = ImageOps.process(px, w, h, FloatArray(4), 0, 1f, 0.5f, 0.5f, 9, 16)
        assertEquals(168, p916.w)
        assertEquals(300, p916.h)
        // 5x zoom on 4:5: 48x60, centred
        val z5 = ImageOps.process(px, w, h, FloatArray(4), 0, 0.2f, 0.5f, 0.5f, 4, 5)
        assertEquals(48, z5.w)
        assertEquals(60, z5.h)
        val x0 = (w - 48) / 2
        val y0 = (h - 60) / 2
        assertEquals(px[y0 * w + x0], z5.px[0], "5x window not centred")
        // 4:5 on a portrait photo fits by width: 300x375 window on 300x400
        val port = IntArray(300 * 400)
        for (i in port.indices) port[i] = -0x1000000 or i
        val pp = ImageOps.process(port, 300, 400, FloatArray(4), 0, 1f, 0.5f, 0.5f, 4, 5)
        assertEquals(300, pp.w)
        assertEquals(375, pp.h)
        // default args keep the photo's own aspect, full frame untouched
        val orig = ImageOps.process(px, w, h, FloatArray(4), 0, 1f, 0.5f, 0.5f)
        assertEquals(400, orig.w)
        assertEquals(300, orig.h)
    }

    @Test
    fun neutralIdentity() {
        // zero settings + full frame: output pixels identical to input, same size
        val w = 64
        val h = 48
        val px = IntArray(w * h)
        val r = java.util.Random(7)
        for (i in px.indices) px[i] = -0x1000000 or r.nextInt(0xFFFFFF)
        val o = ImageOps.process(px, w, h, FloatArray(4), 0, 1f, 0.5f, 0.5f)
        assertEquals(w, o.w, "size changed")
        assertEquals(h, o.h, "size changed")
        for (i in px.indices) assertEquals(px[i], o.px[i], "pixel changed at $i")
    }

    @Test
    fun cropKeepsAspect() {
        // crop at several scales: aspect ratio always the photo's own
        val w = 400
        val h = 300
        val px = IntArray(w * h)
        for (i in px.indices) px[i] = -0x1000000 or i
        for (s in floatArrayOf(1f, 0.8f, 0.6f, 0.5f)) {
            val o = ImageOps.process(px, w, h, FloatArray(4), 0, s, 0.5f, 0.5f)
            assertTrue(abs(o.w / o.h.toFloat() - w / h.toFloat()) <= 0.02f, "aspect changed at $s")
        }
        // corner pan: window contents must match the source corner
        val c = ImageOps.process(px, w, h, FloatArray(4), 0, 0.5f, 1f, 1f)
        val cw = c.w
        val ch = c.h
        val x0 = w - cw
        val y0 = h - ch
        for (y in 0 until ch) for (x in 0 until cw) {
            assertEquals(px[(y + y0) * w + (x + x0)], c.px[y * cw + x], "corner crop pixel mismatch")
        }
    }

    @Test
    fun cropClamps() {
        // pan out of range clamps, never crashes
        val w = 100
        val h = 80
        val px = IntArray(w * h)
        val o = ImageOps.process(px, w, h, FloatArray(4), 0, 0.5f, 9f, -3f)
        assertTrue(o.w > 0 && o.h > 0)
    }

    @Test
    fun toneControls() {
        // each control moves pixels the expected direction; zero is identity (covered above)
        val w = 8
        val px = grayRamp(w)

        val warm = floatArrayOf(0f, 1f, 0f, 0f)
        val t = ImageOps.process(px.copyOf(), w, 1, warm, 0, 1f, 0.5f, 0.5f)
        val tr = (t.px[4] shr 16) and 255
        val tb = t.px[4] and 255
        assertTrue(tr > tb, "warm should make red>blue (r=$tr b=$tb)")

        val mag = floatArrayOf(0f, 0f, 1f, 0f)
        val g = ImageOps.process(px.copyOf(), w, 1, mag, 0, 1f, 0.5f, 0.5f)
        val gg = (g.px[4] shr 8) and 255
        val gr = (g.px[4] shr 16) and 255
        assertTrue(gg < gr, "magenta should push green below red (g=$gg r=$gr)")

        val br = floatArrayOf(0f, 0f, 0f, 1f)
        val bril = ImageOps.process(px.copyOf(), w, 1, br, 0, 1f, 0.5f, 0.5f)
        val dark0 = px[1] and 255
        val dark1 = bril.px[1] and 255
        val hi0 = px[7] and 255
        val hi1 = bril.px[7] and 255
        assertTrue(dark1 > dark0, "brilliance should lift shadows ($dark0->$dark1)")
        assertTrue(hi1 <= hi0, "brilliance should not push highlights up ($hi0->$hi1)")

        val con = floatArrayOf(0f, 0f, 0f, 0f, 1f, 0f, 0f)
        val co = ImageOps.process(px.copyOf(), w, 1, con, 0, 1f, 0.5f, 0.5f)
        val lo1 = co.px[1] and 255
        val hi2 = co.px[6] and 255
        assertTrue(lo1 < (px[1] and 255), "contrast should spread darks down")
        assertTrue(hi2 > (px[6] and 255), "contrast should spread brights up")

        val desat = floatArrayOf(0f, 0f, 0f, 0f, 0f, -1f, 0f)
        val rgb = IntArray(w)
        for (i in 0 until w) rgb[i] = -0x1000000 or (200 shl 16) or (40 shl 8) or (90 + i * 10)
        val ds = ImageOps.process(rgb, w, 1, desat, 0, 1f, 0.5f, 0.5f)
        val dr = (ds.px[3] shr 16) and 255
        val dg = (ds.px[3] shr 8) and 255
        val db = ds.px[3] and 255
        assertTrue(dr == dg && dg == db, "saturation -1 should give pure grey (r=$dr g=$dg b=$db)")

        val over = floatArrayOf(0f, 0f, 0f, 0f, 0f, 1f, 0f)
        val ov = ImageOps.process(rgb.copyOf(), w, 1, over, 0, 1f, 0.5f, 0.5f)
        assertTrue(((ov.px[3] shr 16) and 255) > 200, "saturation +1 should strengthen the dominant channel")
    }

    @Test
    fun straightenKeepsAspectAndCorners() {
        // rotation auto-crops: original aspect kept, no blank corners
        val w = 400
        val h = 300
        val px = IntArray(w * h)
        val rnd = java.util.Random(3)
        for (i in px.indices) px[i] = -0x1000000 or rnd.nextInt(0xFFFFFF)

        val p = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 3f)
        val o = ImageOps.process(px, w, h, p, 0, 1f, 0.5f, 0.5f)
        assertFalse(o.w >= w || o.h >= h, "straighten should auto-crop smaller (${o.w}x${o.h})")
        assertTrue(abs(o.w / o.h.toFloat() - w / h.toFloat()) <= 0.02f, "straighten changed aspect ratio")
        for (i in o.px.indices) assertFalse(o.px[i] == -0x1000000, "blank black corner pixel leaked at $i")

        val cl = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 99f)
        val c2 = ImageOps.process(px, w, h, cl, 0, 1f, 0.5f, 0.5f) // clamped to 5 deg, never crashes
        assertTrue(c2.w > 0 && c2.h > 0)

        val id = ImageOps.process(px, w, h, FloatArray(7), 0, 1f, 0.5f, 0.5f)
        for (i in px.indices) assertEquals(px[i], id.px[i], "zero straighten not identity")
    }
}
