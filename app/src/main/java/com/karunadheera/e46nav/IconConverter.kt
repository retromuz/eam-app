package com.karunadheera.e46nav

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon

/** Turns Google Maps' manoeuvre picture into the dashboard's 96x96 4-bit alpha mask. */
object IconConverter {
    private const val W = NavProtocol.ICON_W
    private const val H = NavProtocol.ICON_H

    fun fromIcon(context: Context, icon: Icon?): ByteArray? =
        icon?.let { runCatching { it.loadDrawable(context) }.getOrNull() }?.let { fromDrawable(it) }

    fun fromDrawable(drawable: Drawable): ByteArray? {
        if (drawable is BitmapDrawable && drawable.bitmap != null) return fromBitmap(drawable.bitmap)
        val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: W
        val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: H
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(Canvas(bmp))
        return fromBitmap(bmp)
    }

    /**
     * Scales the picture to fit 96x96 (centred, aspect kept) and takes the shape from it:
     * from the alpha channel if the picture is transparent around the arrow (the usual
     * case), otherwise from brightness against the corner colour (a light arrow on a dark
     * tile, or the other way round).
     */
    fun fromBitmap(source: Bitmap): ByteArray? {
        if (source.width <= 0 || source.height <= 0) return null
        val src = if (source.config == Bitmap.Config.HARDWARE) {
            source.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        } else source
        val scaled = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val scale = minOf(W.toFloat() / src.width, H.toFloat() / src.height)
        val dw = src.width * scale
        val dh = src.height * scale
        val dst = RectF((W - dw) / 2, (H - dh) / 2, (W + dw) / 2, (H + dh) / 2)
        Canvas(scaled).drawBitmap(src, Rect(0, 0, src.width, src.height), dst,
            Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))

        val px = IntArray(W * H)
        scaled.getPixels(px, 0, W, 0, 0, W, H)
        val transparent = px.count { Color.alpha(it) < 128 }
        val useAlpha = transparent > px.size / 10
        val mask = IntArray(W * H)
        if (useAlpha) {
            for (i in px.indices) mask[i] = Color.alpha(px[i])
        } else {
            // Opaque picture: the arrow is whatever differs from the background colour.
            val corner = px[dst.left.toInt().coerceIn(0, W - 1) + W * dst.top.toInt().coerceIn(0, H - 1)]
            val bgLum = luminance(corner)
            for (i in px.indices) {
                if (Color.alpha(px[i]) == 0) continue
                val d = kotlin.math.abs(luminance(px[i]) - bgLum)
                mask[i] = (d * 255 / maxOf(1, maxOf(bgLum, 255 - bgLum))).coerceIn(0, 255)
            }
        }
        // Stretch so the strongest part is solid (some arrows are drawn semi-transparent).
        val peak = mask.maxOrNull() ?: 0
        if (peak < 32) return null  // nothing there
        val out = ByteArray(NavProtocol.ICON_BYTES)
        for (y in 0 until H) {
            for (x in 0 until W step 2) {
                val a0 = (mask[y * W + x] * 15 + peak / 2) / peak
                val a1 = (mask[y * W + x + 1] * 15 + peak / 2) / peak
                out[(y * W + x) / 2] = ((a0.coerceIn(0, 15) shl 4) or a1.coerceIn(0, 15)).toByte()
            }
        }
        return out
    }

    private fun luminance(c: Int): Int =
        (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000

    /** The mask as a picture (amber on black), for the app's preview. */
    fun preview(mask: ByteArray): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val px = IntArray(W * H)
        for (i in px.indices) {
            val b = mask[i / 2].toInt() and 0xFF
            val a = if (i % 2 == 0) b shr 4 else b and 0x0F
            px[i] = Color.argb(255, 255 * a / 15, 100 * a / 15, 0)
        }
        bmp.setPixels(px, 0, W, 0, 0, W, H)
        return bmp
    }
}
