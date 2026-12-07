package com.darley.photo

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Decode/encode helpers. ImageDecoder applies EXIF orientation and colour management.
 *  No Context needed: decodes straight from the photo's bytes. */
object PhotoCodec {
    fun decode(bytes: ByteArray, maxEdge: Int): Bitmap {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        return ImageDecoder.decodeBitmap(source) { d, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val m = maxOf(w, h)
            if (m > maxEdge) {
                val f = maxEdge.toFloat() / m
                d.setTargetSize(Math.round(w * f), Math.round(h * f))
            }
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setMutableRequired(true)
        }
    }

    fun toPixels(b: Bitmap): Triple<IntArray, Int, Int> {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        return Triple(px, w, h)
    }

    fun fromPixels(px: IntArray, w: Int, h: Int): Bitmap =
        Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)

    fun encodeJpeg(b: Bitmap, quality: Int = 95): ByteArray {
        val out = ByteArrayOutputStream()
        if (!b.compress(Bitmap.CompressFormat.JPEG, quality, out)) throw java.io.IOException("encode failed")
        return out.toByteArray()
    }
}
