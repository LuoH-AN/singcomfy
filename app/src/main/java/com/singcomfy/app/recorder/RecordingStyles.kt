package com.singcomfy.app.recorder

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Shared Canvas rendering helpers for SingComfy recording styles on Android:
 * Floating Card Split, Corner PiP, Vinyl Card, aspect-aware Split (portrait & 16:9 landscape),
 * song pill, and fallback Depth Layer overlay.
 */
object RecordingStyles {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val rectF = RectF()
    private val clipPath = Path()
    private val blurScratch = Bitmap.createBitmap(48, 36, Bitmap.Config.ARGB_8888)
    private val blurCanvas = Canvas(blurScratch)

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun formatClock(sec: Float): String {
        val s = sec.toInt().coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    fun drawContainWithBackdrop(
        canvas: Canvas,
        bmp: Bitmap,
        dx: Float,
        dy: Float,
        dw: Float,
        dh: Float,
    ) {
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        if (bw <= 0f || bh <= 0f) return
        canvas.save()
        canvas.clipRect(dx, dy, dx + dw, dy + dh)

        blurCanvas.drawBitmap(bmp, null, Rect(0, 0, blurScratch.width, blurScratch.height), bmpPaint)
        rectF.set(dx - 14f, dy - 14f, dx + dw + 14f, dy + dh + 14f)
        canvas.drawBitmap(blurScratch, null, rectF, bmpPaint)
        fillPaint.shader = null
        fillPaint.color = Color.argb(132, 8, 7, 13)
        canvas.drawRect(dx, dy, dx + dw, dy + dh, fillPaint)

        val scale = min(dw / bw, dh / bh)
        val rw = bw * scale
        val rh = bh * scale
        val rx = dx + (dw - rw) * 0.5f
        val ry = dy + (dh - rh) * 0.5f
        rectF.set(rx, ry, rx + rw, ry + rh)
        canvas.drawBitmap(bmp, null, rectF, bmpPaint)
        canvas.restore()
    }

    fun drawBaseBackground(canvas: Canvas, w: Float, h: Float) {
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0xFF130D1E.toInt(), 0xFF0C0A12.toInt(), 0xFF160D24.toInt()),
            null, Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        fillPaint.shader = null
    }

    fun drawSongPill(canvas: Canvas, title: String, w: Float, h: Float, rightSide: Boolean) {
        val clean = title.trim()
        if (clean.isEmpty()) return
        val s = min(w, h) / 1080f
        textPaint.textSize = 22f * s
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.argb(240, 255, 255, 255)
        var text = if (clean.length > 30) "${clean.take(28)}…" else clean
        val maxTextW = w * 0.48f
        while (text.length > 6 && textPaint.measureText(text) > maxTextW) {
            text = "${text.dropLast(2)}…"
        }
        val tw = textPaint.measureText(text)
        val padX = 20f * s
        val pillH = 48f * s
        val pillW = tw + padX * 2f
        val y = 41f * s
        val x = if (rightSide) w - pillW - 34f * s else (w - pillW) * 0.5f
        rectF.set(x, y, x + pillW, y + pillH)
        fillPaint.shader = null
        fillPaint.color = Color.argb(148, 12, 10, 18)
        canvas.drawRoundRect(rectF, pillH * 0.5f, pillH * 0.5f, fillPaint)
        strokePaint.color = Color.argb(44, 255, 255, 255)
        strokePaint.strokeWidth = max(1f, 1.5f * s)
        canvas.drawRoundRect(rectF, pillH * 0.5f, pillH * 0.5f, strokePaint)
        val fm = textPaint.fontMetrics
        canvas.drawText(text, x + pillW * 0.5f, y + pillH * 0.5f - (fm.ascent + fm.descent) * 0.5f, textPaint)
    }

    fun drawSplit(
        canvas: Canvas,
        w: Float,
        h: Float,
        karaoke: Bitmap?,
        camera: Bitmap?,
        mirrorCamera: Boolean,
        palette: VisualizerPalette,
    ) {
        drawBaseBackground(canvas, w, h)
        val pal = RecorderVisualizers.colorsFor(palette)
        val landscape = w > h * 1.15f
        if (landscape) {
            val splitX = w * 0.56f
            if (karaoke != null && !karaoke.isRecycled) {
                drawContainWithBackdrop(canvas, karaoke, 0f, 0f, splitX, h)
            }
            if (camera != null && !camera.isRecycled) {
                VideoRecorderEngine.drawCover(canvas, camera, splitX, 0f, w - splitX, h, mirrorCamera, bmpPaint)
            }
            fillPaint.shader = LinearGradient(
                splitX, 0f, splitX, h,
                intArrayOf(withAlpha(pal.primary, 45), pal.primary, withAlpha(pal.secondary, 45)),
                null, Shader.TileMode.CLAMP,
            )
            canvas.drawRect(splitX - 2f, 0f, splitX + 2f, h, fillPaint)
            fillPaint.shader = null
        } else {
            val splitY = h * 0.44f
            if (karaoke != null && !karaoke.isRecycled) {
                drawContainWithBackdrop(canvas, karaoke, 0f, 0f, w, splitY)
            }
            if (camera != null && !camera.isRecycled) {
                VideoRecorderEngine.drawCover(canvas, camera, 0f, splitY, w, h - splitY, mirrorCamera, bmpPaint)
            }
            fillPaint.shader = LinearGradient(
                0f, splitY, w, splitY,
                intArrayOf(withAlpha(pal.primary, 40), pal.primary, withAlpha(pal.secondary, 40)),
                null, Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, splitY - 2f, w, splitY + 2f, fillPaint)
            fillPaint.shader = null
        }
    }

    fun drawFloatingCard(
        canvas: Canvas,
        w: Float,
        h: Float,
        camera: Bitmap?,
        mirrorCamera: Boolean,
        karaoke: Bitmap?,
        bins: FloatArray,
        songTitle: String,
        showTitle: Boolean,
        showWatermark: Boolean,
        palette: VisualizerPalette,
    ) {
        drawBaseBackground(canvas, w, h)
        val pal = RecorderVisualizers.colorsFor(palette)
        val s = min(w, h) / 1080f
        val landscape = w > h * 1.15f

        if (camera != null && !camera.isRecycled) {
            VideoRecorderEngine.drawCover(canvas, camera, 0f, 0f, w, h, mirrorCamera, bmpPaint)
        } else {
            fillPaint.shader = RadialGradient(
                w * 0.5f, h * 0.46f, max(w, h) * 0.56f,
                intArrayOf(withAlpha(pal.primary, 72), withAlpha(pal.secondary, 36), Color.TRANSPARENT),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, h, fillPaint)
            fillPaint.shader = null
        }

        // Bottom vignette for EQ ribbon legibility
        fillPaint.shader = LinearGradient(
            0f, h * 0.72f, 0f, h,
            intArrayOf(Color.TRANSPARENT, Color.argb(184, 8, 7, 13)),
            null, Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, h * 0.72f, w, h, fillPaint)
        fillPaint.shader = null

        val cardW = if (landscape) w * 0.44f else w * 0.88f
        val cardH = cardW * (9f / 16f)
        val cardX = if (landscape) w * 0.035f else (w - cardW) * 0.5f
        val cardY = (if (showWatermark) 112f else 48f) * s
        val radius = 28f * s

        // Soft drop shadow
        fillPaint.shader = null
        fillPaint.color = Color.argb(120, 0, 0, 0)
        rectF.set(cardX - 4f * s, cardY + 12f * s, cardX + cardW + 4f * s, cardY + cardH + 22f * s)
        canvas.drawRoundRect(rectF, radius * 1.1f, radius * 1.1f, fillPaint)

        rectF.set(cardX, cardY, cardX + cardW, cardY + cardH)
        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(rectF, radius, radius, Path.Direction.CW)
        canvas.clipPath(clipPath)
        if (karaoke != null && !karaoke.isRecycled) {
            drawContainWithBackdrop(canvas, karaoke, cardX, cardY, cardW, cardH)
        } else {
            fillPaint.color = Color.argb(24, 255, 255, 255)
            canvas.drawRect(rectF, fillPaint)
            textPaint.textSize = 26f * s
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = Color.argb(165, 255, 255, 255)
            canvas.drawText(songTitle.ifBlank { "Karaoke Card" }, cardX + cardW * 0.5f, cardY + cardH * 0.5f, textPaint)
        }
        canvas.restore()

        strokePaint.color = withAlpha(pal.primary, 145)
        strokePaint.strokeWidth = max(2f, 3f * s)
        canvas.drawRoundRect(rectF, radius, radius, strokePaint)

        val eqW = min(w * 0.72f, 680f * s)
        val eqH = 62f * s
        RecorderVisualizers.drawSlimEqRibbon(canvas, bins, (w - eqW) * 0.5f, h - eqH - 76f * s, eqW, eqH, palette)
        if (showTitle && songTitle.isNotBlank()) {
            textPaint.textSize = 28f * s
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = Color.argb(235, 255, 255, 255)
            val display = if (songTitle.length > 36) "${songTitle.take(34)}…" else songTitle
            canvas.drawText(display, w * 0.5f, h - 38f * s, textPaint)
        }
    }

    fun drawCornerPip(
        canvas: Canvas,
        w: Float,
        h: Float,
        karaoke: Bitmap?,
        camera: Bitmap?,
        mirrorCamera: Boolean,
        corner: PipCorner,
        bins: FloatArray,
        bass: Float,
        timeSec: Float,
        songTitle: String,
        showWatermark: Boolean,
        palette: VisualizerPalette,
    ) {
        drawBaseBackground(canvas, w, h)
        val pal = RecorderVisualizers.colorsFor(palette)
        val s = min(w, h) / 1080f
        val landscape = w > h * 1.15f

        if (karaoke != null && !karaoke.isRecycled) {
            drawContainWithBackdrop(canvas, karaoke, 0f, 0f, w, h)
        } else {
            fillPaint.shader = RadialGradient(
                w * 0.5f, h * 0.46f, max(w, h) * 0.56f,
                intArrayOf(withAlpha(pal.primary, 68), withAlpha(pal.secondary, 34), Color.TRANSPARENT),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, h, fillPaint)
            fillPaint.shader = null
        }

        val pipR = (if (landscape) h else w) * 0.165f
        val marginX = 48f * s
        val marginTop = (if (showWatermark) 128f else 56f) * s
        val marginBot = 138f * s
        val cx = when (corner) {
            PipCorner.BOTTOM_LEFT, PipCorner.TOP_LEFT -> marginX + pipR
            PipCorner.BOTTOM_RIGHT, PipCorner.TOP_RIGHT -> w - marginX - pipR
        }
        val cy = when (corner) {
            PipCorner.TOP_LEFT, PipCorner.TOP_RIGHT -> marginTop + pipR
            PipCorner.BOTTOM_LEFT, PipCorner.BOTTOM_RIGHT -> h - marginBot - pipR
        }

        // Glow ring
        strokePaint.color = withAlpha(pal.primary, (110 + bass * 90).toInt())
        strokePaint.strokeWidth = max(8f, (16f + bass * 10f) * s)
        canvas.drawCircle(cx, cy, pipR + 5f * s, strokePaint)
        strokePaint.color = pal.primary
        strokePaint.strokeWidth = max(4f, (6f + bass * 4f) * s)
        canvas.drawCircle(cx, cy, pipR + 4f * s, strokePaint)

        // Circular camera bubble
        canvas.save()
        clipPath.reset()
        clipPath.addCircle(cx, cy, pipR, Path.Direction.CW)
        canvas.clipPath(clipPath)
        if (camera != null && !camera.isRecycled) {
            VideoRecorderEngine.drawCover(canvas, camera, cx - pipR, cy - pipR, pipR * 2f, pipR * 2f, mirrorCamera, bmpPaint)
        } else {
            fillPaint.shader = null
            fillPaint.color = 0xFF14111D.toInt()
            canvas.drawCircle(cx, cy, pipR, fillPaint)
            textPaint.textSize = 22f * s
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = Color.argb(140, 255, 255, 255)
            canvas.drawText("CAM", cx, cy + 8f * s, textPaint)
        }
        canvas.restore()

        if (songTitle.isNotBlank()) {
            drawSongPill(canvas, songTitle, w, h, showWatermark)
        }

        val wfW = min(w * 0.78f, 760f * s)
        val wfH = 62f * s
        RecorderVisualizers.drawSlimWaveform(canvas, bins, (w - wfW) * 0.5f, h - wfH - 36f * s, wfW, wfH, timeSec, palette)
    }

    fun drawVinylCard(
        canvas: Canvas,
        w: Float,
        h: Float,
        artwork: Bitmap?,
        bins: FloatArray,
        bass: Float,
        timeSec: Float,
        durationSec: Float,
        songTitle: String,
        palette: VisualizerPalette,
    ) {
        drawBaseBackground(canvas, w, h)
        val pal = RecorderVisualizers.colorsFor(palette)
        val s = min(w, h) / 1080f
        val landscape = w > h * 1.15f

        if (artwork != null && !artwork.isRecycled) {
            drawContainWithBackdrop(canvas, artwork, 0f, 0f, w, h)
            fillPaint.shader = null
            fillPaint.color = Color.argb(148, 10, 8, 16)
            canvas.drawRect(0f, 0f, w, h, fillPaint)
        } else {
            fillPaint.shader = RadialGradient(
                w * 0.5f, h * 0.45f, max(w, h) * 0.68f,
                intArrayOf(withAlpha(pal.primary, 62), withAlpha(pal.secondary, 32), Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, h, fillPaint)
            fillPaint.shader = null
        }

        val discR = (if (landscape) min(w, h) * 0.29f else min(w, h) * 0.31f) * (1f + bass * 0.03f)
        val sleeveSize = discR * 1.88f
        val centerY = if (landscape) h * 0.48f else h * 0.43f
        val sleeveX = if (landscape) w * 0.5f - sleeveSize * 0.72f else w * 0.5f - sleeveSize * 0.5f
        val sleeveY = if (landscape) centerY - sleeveSize * 0.5f else centerY - sleeveSize * 0.76f
        val discCx = if (landscape) sleeveX + sleeveSize * 0.94f else w * 0.5f
        val discCy = if (landscape) centerY else sleeveY + sleeveSize * 0.92f

        // Radial pulse spokes
        val spokes = max(24, bins.size * 2)
        canvas.save()
        canvas.translate(discCx, discCy)
        canvas.rotate(timeSec * 10f)
        strokePaint.strokeWidth = max(3f, 6f * s)
        for (i in 0 until spokes) {
            val ang = (i.toDouble() / spokes) * PI * 2.0
            val bIdx = if (bins.isNotEmpty()) {
                if (i < bins.size) i % bins.size else (spokes - 1 - i) % bins.size
            } else 0
            val amp = if (bins.isNotEmpty()) bins[bIdx].coerceIn(0.05f, 1f) else 0.15f
            val len = (14f + amp * 92f) * s
            strokePaint.color = if (i % 2 == 0) withAlpha(pal.primary, 198) else withAlpha(pal.accent, 165)
            val ca = cos(ang).toFloat()
            val sa = sin(ang).toFloat()
            canvas.drawLine(ca * (discR + 8f * s), sa * (discR + 8f * s), ca * (discR + 8f * s + len), sa * (discR + 8f * s + len), strokePaint)
        }
        canvas.restore()

        // Disc body
        fillPaint.shader = null
        fillPaint.color = Color.argb(140, 0, 0, 0)
        canvas.drawCircle(discCx, discCy + 10f * s, discR * 1.01f, fillPaint)
        fillPaint.color = 0xFF0E0C14.toInt()
        canvas.drawCircle(discCx, discCy, discR, fillPaint)

        // Rotating grooves & label
        canvas.save()
        canvas.translate(discCx, discCy)
        canvas.rotate(timeSec * 48f)
        strokePaint.color = Color.argb(16, 255, 255, 255)
        strokePaint.strokeWidth = max(1f, 1.4f * s)
        var r = discR * 0.42f
        val step = max(5f, 10f * s)
        while (r < discR * 0.96f) {
            canvas.drawCircle(0f, 0f, r, strokePaint)
            r += step
        }
        val labelR = discR * 0.34f
        fillPaint.shader = LinearGradient(
            -labelR, -labelR, labelR, labelR,
            intArrayOf(pal.primary, pal.secondary), null, Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(0f, 0f, labelR, fillPaint)
        fillPaint.shader = null
        strokePaint.color = Color.argb(90, 255, 255, 255)
        strokePaint.strokeWidth = max(2f, 3f * s)
        canvas.drawCircle(0f, 0f, labelR, strokePaint)
        fillPaint.color = 0xFF0C0A12.toInt()
        canvas.drawCircle(0f, 0f, labelR * 0.2f, fillPaint)
        canvas.restore()

        // Framed cover art / gradient sleeve
        val radius = 28f * s
        fillPaint.shader = null
        fillPaint.color = Color.argb(135, 0, 0, 0)
        rectF.set(sleeveX - 4f * s, sleeveY + 12f * s, sleeveX + sleeveSize + 4f * s, sleeveY + sleeveSize + 20f * s)
        canvas.drawRoundRect(rectF, radius, radius, fillPaint)

        rectF.set(sleeveX, sleeveY, sleeveX + sleeveSize, sleeveY + sleeveSize)
        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(rectF, radius, radius, Path.Direction.CW)
        canvas.clipPath(clipPath)
        if (artwork != null && !artwork.isRecycled) {
            VideoRecorderEngine.drawCover(canvas, artwork, sleeveX, sleeveY, sleeveSize, sleeveSize, false, bmpPaint)
        } else {
            fillPaint.shader = LinearGradient(
                sleeveX, sleeveY, sleeveX + sleeveSize, sleeveY + sleeveSize,
                intArrayOf(pal.primary, pal.secondary, 0xFF120E20.toInt()), null, Shader.TileMode.CLAMP,
            )
            canvas.drawRect(rectF, fillPaint)
            fillPaint.shader = null
            textPaint.textSize = sleeveSize * 0.36f
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = Color.argb(215, 255, 255, 255)
            val fm = textPaint.fontMetrics
            canvas.drawText("♪", sleeveX + sleeveSize * 0.5f, sleeveY + sleeveSize * 0.5f - (fm.ascent + fm.descent) * 0.5f, textPaint)
        }
        canvas.restore()

        strokePaint.color = Color.argb(56, 255, 255, 255)
        strokePaint.strokeWidth = max(2f, 3f * s)
        canvas.drawRoundRect(rectF, radius, radius, strokePaint)

        // Title, subtitle & progress bar
        val infoY = if (landscape) h * 0.85f else h * 0.81f
        val cleanTitle = songTitle.trim().ifEmpty { "SingComfy Cover" }
        textPaint.textSize = (if (landscape) 42f else 44f) * s
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.argb(245, 255, 255, 255)
        var titleText = cleanTitle
        while (titleText.length > 8 && textPaint.measureText(titleText) > w * 0.82f) {
            titleText = "${titleText.dropLast(2)}…"
        }
        canvas.drawText(titleText, w * 0.5f, infoY, textPaint)

        textPaint.textSize = 22f * s
        textPaint.color = withAlpha(pal.accent, 224)
        canvas.drawText("SINGCOMFY COVER", w * 0.5f, infoY + 38f * s, textPaint)

        val frac = if (durationSec > 0f) (timeSec / durationSec).coerceIn(0f, 1f) else (sin(timeSec * 0.25f) * 0.5f + 0.5f)
        val barW = min(w * 0.72f, 680f * s)
        val barX = (w - barW) * 0.5f
        val barY = infoY + 74f * s
        val barH = max(5f, 8f * s)
        rectF.set(barX, barY, barX + barW, barY + barH)
        fillPaint.shader = null
        fillPaint.color = Color.argb(42, 255, 255, 255)
        canvas.drawRoundRect(rectF, barH * 0.5f, barH * 0.5f, fillPaint)
        val fw = max(barH, barW * frac)
        rectF.set(barX, barY, barX + fw, barY + barH)
        fillPaint.shader = LinearGradient(barX, barY, barX + barW, barY, intArrayOf(pal.secondary, pal.primary), null, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(rectF, barH * 0.5f, barH * 0.5f, fillPaint)
        fillPaint.shader = null

        textPaint.textSize = 20f * s
        textPaint.color = Color.argb(168, 255, 255, 255)
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(formatClock(timeSec), barX, barY + 28f * s, textPaint)
        textPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(if (durationSec > 0f) formatClock(durationSec) else "--:--", barX + barW, barY + 28f * s, textPaint)
    }
}
