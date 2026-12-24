package com.roundmap.link175

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import kotlin.math.ceil

/**
 * 2x supersampled 2-bit anti-aliased Chinese text renderer for FFE2 "NB" v2 type=1 bitmaps.
 * Used on areaId=4 to render arbitrary Chinese street names (e.g. "南五大街") crisply on the 1.75" AMOLED.
 */
object TextBitmapRenderer {
    private const val SUPERSAMPLE = 2
    private const val ELLIPSIS = "..."

    data class Bitmap2Bit(val width: Int, val height: Int, val mask: ByteArray) {
        val isEmpty: Boolean get() = width <= 0 || height <= 0 || mask.isEmpty()
    }

    fun rgb565(color: Int): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
    }

    fun render(text: String, textSizePx: Float, bold: Boolean, maxWidth: Int, height: Int): Bitmap2Bit {
        if (text.isEmpty() || maxWidth <= 0 || height <= 0) return Bitmap2Bit(0, 0, ByteArray(0))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = textSizePx * SUPERSAMPLE
            typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
            textAlign = Paint.Align.LEFT
            isSubpixelText = true
            if (bold) {
                style = Paint.Style.FILL_AND_STROKE
                strokeWidth = 0.45f * SUPERSAMPLE
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            }
        }
        val maxWidthHi = maxWidth * SUPERSAMPLE
        val edgeInset = (if (bold) paint.strokeWidth / 2f else 0f) + SUPERSAMPLE
        val contentWidthHi = (maxWidthHi - edgeInset * 2f).coerceAtLeast(1f)
        val fitted = fitText(paint, text, contentWidthHi.toInt())
        val textWidthHi = ceil(paint.measureText(fitted) + edgeInset * 2f).toInt().coerceAtLeast(1)
        val outWidth = ((textWidthHi + SUPERSAMPLE - 1) / SUPERSAMPLE).coerceIn(1, maxWidth)
        val bw = outWidth * SUPERSAMPLE
        val bh = height * SUPERSAMPLE

        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val fm = paint.fontMetrics
        val baseline = (bh - (fm.descent - fm.ascent)) / 2f - fm.ascent
        canvas.drawText(fitted, edgeInset, baseline, paint)

        val pixels = IntArray(bw * bh)
        bmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)
        bmp.recycle()

        val bpr = (outWidth + 3) / 4
        val mask = ByteArray(bpr * height)
        for (y in 0 until height) {
            val rowOff = y * bpr
            val sy0 = (y * 2) * bw
            val sy1 = (y * 2 + 1) * bw
            for (x in 0 until outWidth) {
                val sx = x * 2
                val sum =
                    ((pixels[sy0 + sx] ushr 24) and 0xFF) +
                    ((pixels[sy0 + sx + 1] ushr 24) and 0xFF) +
                    ((pixels[sy1 + sx] ushr 24) and 0xFF) +
                    ((pixels[sy1 + sx + 1] ushr 24) and 0xFF)
                val lvl = when {
                    sum >= 768 -> 3
                    sum >= 420 -> 2
                    sum >= 160 -> 1
                    else -> 0
                }
                if (lvl != 0) {
                    val idx = rowOff + (x shr 2)
                    val shift = 6 - ((x and 3) shl 1)
                    mask[idx] = (mask[idx].toInt() or (lvl shl shift)).toByte()
                }
            }
        }
        return Bitmap2Bit(outWidth, height, mask)
    }

    private fun fitText(paint: Paint, text: String, maxPx: Int): String {
        if (paint.measureText(text) <= maxPx) return text
        val ellW = paint.measureText(ELLIPSIS)
        var end = text.length
        while (end > 0 && paint.measureText(text, 0, end) + ellW > maxPx) end--
        return if (end <= 0) ELLIPSIS else text.substring(0, end) + ELLIPSIS
    }
}
