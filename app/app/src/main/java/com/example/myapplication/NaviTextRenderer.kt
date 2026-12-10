package com.example.myapplication

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import kotlin.math.ceil

/**
 * 中文文字 -> 2-bit 灰度位图渲染器（FFE2 通道用）。
 *
 * 做法：用 Android Canvas 以 2x 超采样绘制文字，再按 2x2 像素块降采样，
 * 按覆盖率量化为 4 级灰度，供 ESP32 在前景和背景色之间插值。
 *
 * 输出为行优先、MSB-first 的位图数据，每像素 2 bit，每字节 4 像素。
 */
object NaviTextRenderer {

    /** 超采样倍数 */
    private const val SUPERSAMPLE = 2

    /** 超长文本截断后缀 */
    private const val ELLIPSIS = "..."

    /** 1-bit 位图结果 */
    data class Bitmap2Bit(val width: Int, val height: Int, val mask: ByteArray) {
        val isEmpty: Boolean get() = width <= 0 || height <= 0 || mask.isEmpty()
    }

    /** ARGB -> RGB565（位图包头里的 fg/bg） */
    fun rgb565(color: Int): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
    }

    /**
     * 渲染单行文字。
     *
     * @param textSizePx 目标字号（1x 像素）
     * @param maxWidth   最大输出宽度（1x 像素），超宽会截断并加 "..."
     * @param height     输出高度（1x 像素），文字垂直居中
     */
    fun render(
        text: String,
        textSizePx: Float,
        bold: Boolean,
        maxWidth: Int,
        height: Int
    ): Bitmap2Bit {
        if (text.isEmpty() || maxWidth <= 0 || height <= 0) {
            return Bitmap2Bit(0, 0, ByteArray(0))
        }

        val paint = createPaint(textSizePx, bold)

        val maxWidthHi = maxWidth * SUPERSAMPLE
        val strokeInset = if (bold) paint.strokeWidth / 2f else 0f
        // 给拉丁字符的负左侧 bearing 和描边预留完整像素，避免首字母被裁掉。
        val edgeInset = strokeInset + SUPERSAMPLE
        val contentWidthHi = (maxWidthHi - edgeInset * 2f).coerceAtLeast(1f)
        val fitted = fitText(paint, text, contentWidthHi.toInt())
        val textWidthHi = ceil(paint.measureText(fitted) + edgeInset * 2f)
            .toInt()
            .coerceAtLeast(1)
        val outWidth = ((textWidthHi + SUPERSAMPLE - 1) / SUPERSAMPLE).coerceIn(1, maxWidth)
        val bitmapWidth = outWidth * SUPERSAMPLE
        val bitmapHeight = height * SUPERSAMPLE

        val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val metrics = paint.fontMetrics
        val baseline = (bitmapHeight - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
        canvas.drawText(fitted, edgeInset, baseline, paint)

        val pixels = IntArray(bitmapWidth * bitmapHeight)
        bitmap.getPixels(pixels, 0, bitmapWidth, 0, 0, bitmapWidth, bitmapHeight)
        bitmap.recycle()

        return maskFromPixels(pixels, bitmapWidth, outWidth, height)
    }

    /**
     * 渲染最多多行的文字，中文按像素宽度自动换行，超出最大行数时加 "...".
     * 输出宽度固定为 maxWidth，便于 ESP32 将各行统一居中。
     */
    fun renderWrapped(
        text: String,
        textSizePx: Float,
        bold: Boolean,
        maxWidth: Int,
        height: Int,
        lineHeight: Int
    ): Bitmap2Bit {
        val normalized = text.replace("\r", " ").trim()
        if (normalized.isEmpty() || maxWidth <= 0 || height <= 0 || lineHeight <= 0) {
            return Bitmap2Bit(0, 0, ByteArray(0))
        }

        val paint = createPaint(textSizePx, bold)
        val maxWidthHi = maxWidth * SUPERSAMPLE
        val strokeInset = if (bold) paint.strokeWidth / 2f else 0f
        val edgeInset = strokeInset + SUPERSAMPLE
        val contentWidthHi = (maxWidthHi - edgeInset * 2f).coerceAtLeast(1f)
        val metrics = paint.fontMetrics
        val minSafeLineHeight =
            ceil((metrics.descent - metrics.ascent) / SUPERSAMPLE).toInt() + 2
        val safeLineHeight = maxOf(lineHeight, minSafeLineHeight)
        val maxLines = (height / safeLineHeight).coerceAtLeast(1)
        val lines = wrapText(paint, normalized, contentWidthHi.toInt(), maxLines)
        if (lines.isEmpty()) return Bitmap2Bit(0, 0, ByteArray(0))

        val bitmapWidth = maxWidth * SUPERSAMPLE
        val bitmapHeight = height * SUPERSAMPLE
        val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val contentHeight = lines.size * safeLineHeight
        val top = ((height - contentHeight) / 2).coerceAtLeast(0)
        for ((index, line) in lines.withIndex()) {
            val lineTopHi = (top + index * safeLineHeight) * SUPERSAMPLE
            val baseline = lineTopHi +
                (safeLineHeight * SUPERSAMPLE - (metrics.descent - metrics.ascent)) / 2f -
                metrics.ascent
            val x = (bitmapWidth - paint.measureText(line)) / 2f
            canvas.drawText(line, x, baseline, paint)
        }

        val pixels = IntArray(bitmapWidth * bitmapHeight)
        bitmap.getPixels(pixels, 0, bitmapWidth, 0, 0, bitmapWidth, bitmapHeight)
        bitmap.recycle()
        return maskFromPixels(pixels, bitmapWidth, maxWidth, height)
    }

    private fun createPaint(textSizePx: Float, bold: Boolean): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = textSizePx * SUPERSAMPLE
            typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
            textAlign = Paint.Align.LEFT
            isSubpixelText = true
            if (bold) {
                // Android 的部分中文字体没有真正的粗体字重，额外描边可保证
                // 转成 1-bit 位图后笔画仍然清晰。
                style = Paint.Style.FILL_AND_STROKE
                strokeWidth = 0.45f * SUPERSAMPLE
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            }
        }

    private fun maskFromPixels(
        pixels: IntArray,
        bitmapWidth: Int,
        outWidth: Int,
        height: Int
    ): Bitmap2Bit {
        val bytesPerRow = (outWidth + 3) / 4
        val mask = ByteArray(bytesPerRow * height)
        for (oy in 0 until height) {
            val rowBase = oy * bytesPerRow
            for (ox in 0 until outWidth) {
                var alphaSum = 0
                for (dy in 0 until SUPERSAMPLE) {
                    val srcRow = (oy * SUPERSAMPLE + dy) * bitmapWidth
                    for (dx in 0 until SUPERSAMPLE) {
                        val px = pixels[srcRow + ox * SUPERSAMPLE + dx]
                        alphaSum += (px ushr 24) and 0xFF
                    }
                }
                val averageAlpha = (alphaSum + 2) / 4
                val level = ((averageAlpha * 3 + 127) / 255).coerceIn(0, 3)
                if (level > 0) {
                    val index = rowBase + (ox shr 2)
                    val shift = 6 - ((ox and 3) shl 1)
                    mask[index] = (
                        mask[index].toInt() or (level shl shift)
                    ).toByte()
                }
            }
        }
        return Bitmap2Bit(outWidth, height, mask)
    }

    private fun wrapText(paint: Paint, text: String, maxWidthHi: Int, maxLines: Int): List<String> {
        val lines = ArrayList<String>(maxLines)
        var current = StringBuilder()
        var currentWidth = 0f

        fun flushLine() {
            lines.add(current.toString().trim())
            current = StringBuilder()
            currentWidth = 0f
        }

        for (index in text.indices) {
            val ch = text[index]
            if (ch == '\n') {
                flushLine()
                if (lines.size >= maxLines) return lines
                continue
            }
            val charWidth = paint.measureText(ch.toString())
            if (currentWidth + charWidth <= maxWidthHi) {
                current.append(ch)
                currentWidth += charWidth
                continue
            }
            if (lines.size == maxLines - 1) {
                val rest = (current.toString() + text.substring(index)).trim()
                lines.add(fitText(paint, rest, maxWidthHi))
                return lines
            }
            if (current.isNotEmpty()) flushLine()
            current.append(ch)
            currentWidth = charWidth
        }
        if (current.isNotEmpty() && lines.size < maxLines) flushLine()
        return lines
    }

    /** 按像素宽度截断，超宽时保留前缀并追加 "..." */
    private fun fitText(paint: Paint, text: String, maxWidthHi: Int): String {
        if (paint.measureText(text) <= maxWidthHi) return text
        val ellipsisWidth = paint.measureText(ELLIPSIS)
        val builder = StringBuilder()
        var width = 0f
        for (ch in text) {
            val charWidth = paint.measureText(ch.toString())
            if (width + charWidth + ellipsisWidth > maxWidthHi) break
            builder.append(ch)
            width += charWidth
        }
        val head = builder.toString().trimEnd()
        if (head.isEmpty()) return ELLIPSIS
        return head + ELLIPSIS
    }
}
