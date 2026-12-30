package com.singcomfy.app.recorder

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import java.util.EnumMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

object RecorderVisualizers {
    data class PaletteColors(
        val primary: Int,
        val secondary: Int,
        val accent: Int,
        val low: Int,
    )

    private val PALETTES: Map<VisualizerPalette, PaletteColors> = EnumMap<VisualizerPalette, PaletteColors>(VisualizerPalette::class.java).apply {
        put(VisualizerPalette.NEON, PaletteColors(0xFFFF3D8B.toInt(), 0xFF8B5CF6.toInt(), 0xFFFFD23F.toInt(), 0xFFFF77B3.toInt()))
        put(VisualizerPalette.CYAN, PaletteColors(0xFF22D3EE.toInt(), 0xFF3B82F6.toInt(), 0xFFA5F3FC.toInt(), 0xFF38BDF8.toInt()))
        put(VisualizerPalette.GOLD, PaletteColors(0xFFF59E0B.toInt(), 0xFFB45309.toInt(), 0xFFFEF08A.toInt(), 0xFFFBBF24.toInt()))
        put(VisualizerPalette.SUNSET, PaletteColors(0xFFFB7185.toInt(), 0xFFF97316.toInt(), 0xFFFDE047.toInt(), 0xFFF43F5E.toInt()))
        put(VisualizerPalette.MONO, PaletteColors(0xFFF8FAFC.toInt(), 0xFF94A3B8.toInt(), 0xFFE2E8F0.toInt(), 0xFFCBD5E1.toInt()))
    }

    fun colorsFor(palette: VisualizerPalette): PaletteColors =
        PALETTES[palette] ?: PALETTES.getValue(VisualizerPalette.NEON)

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rectF = RectF()
    private val path = Path()
    private val shaderMatrix = Matrix()

    // Cached unit-radius RadialGradient shaders per palette for FIREFLIES (zero per-frame allocations)
    private val fireflyShaders = EnumMap<VisualizerPalette, Array<RadialGradient>>(VisualizerPalette::class.java)

    // Reusable offscreen bitmap for transparent HORIZON sun scanline cutouts
    private var horizonBmp: Bitmap? = null
    private var horizonCanvas: Canvas? = null

    private fun getFireflyShaders(palette: VisualizerPalette): Array<RadialGradient> {
        fireflyShaders[palette]?.let { return it }
        val p = colorsFor(palette)
        val arr = arrayOf(
            RadialGradient(0f, 0f, 1f, withAlpha(p.primary, 230), Color.TRANSPARENT, Shader.TileMode.CLAMP),
            RadialGradient(0f, 0f, 1f, withAlpha(p.secondary, 220), Color.TRANSPARENT, Shader.TileMode.CLAMP),
            RadialGradient(0f, 0f, 1f, withAlpha(p.accent, 230), Color.TRANSPARENT, Shader.TileMode.CLAMP),
        )
        fireflyShaders[palette] = arr
        return arr
    }

    private fun bassOf(bins: FloatArray): Float {
        val n = min(5, bins.size)
        if (n == 0) return 0f
        var sum = 0f
        for (i in 0 until n) sum += bins[i]
        return sum / n
    }

    fun draw(
        canvas: Canvas,
        style: VisualizerStyle,
        bins: FloatArray,
        w: Float,
        h: Float,
        timeSec: Float,
        palette: VisualizerPalette = VisualizerPalette.NEON,
        peaks: FloatArray? = null,
        bassOverride: Float? = null,
        centerYRatio: Float = 0.48f,
    ) {
        if (style == VisualizerStyle.OFF || bins.isEmpty()) return
        val pal = colorsFor(palette)
        val cx = w * 0.5f
        val cy = h * centerYRatio
        val count = bins.size
        var sum = 0f
        for (b in bins) sum += b
        val energy = sum / count
        val bass = bassOverride ?: bassOf(bins)
        val minSide = min(w, h)
        val s = minSide / 1080f
        val pulse = 1f + bass * 0.08f

        canvas.save()
        when (style) {
            VisualizerStyle.BARS -> {
                val boxW = min(w * 0.84f, minSide * 0.96f)
                val boxH = min(h * 0.34f, 420f * s)
                val x0 = (w - boxW) * 0.5f
                val gap = max(4f, 10f * s)
                val barW = max(5f, (boxW - gap * (count - 1)) / count)
                // Soft aura glow behind bars
                fillPaint.shader = null
                fillPaint.color = withAlpha(pal.primary, (42 + bass * 38).roundToInt())
                val pad = 5f * s
                for (i in 0 until count) {
                    val amp = bins[i].coerceIn(0.05f, 1f)
                    val bh = max(12f * s, amp * boxH)
                    val bx = x0 + i * (barW + gap)
                    rectF.set(bx - pad, cy - bh * 0.5f - pad, bx + barW + pad, cy + bh * 0.5f + pad)
                    canvas.drawRoundRect(rectF, barW * 0.7f, barW * 0.7f, fillPaint)
                }
                // Crisp gradient bar bodies
                fillPaint.shader = LinearGradient(
                    x0, cy - boxH * 0.5f, x0 + boxW, cy + boxH * 0.5f,
                    intArrayOf(pal.primary, pal.low, pal.secondary), null, Shader.TileMode.CLAMP,
                )
                for (i in 0 until count) {
                    val amp = bins[i].coerceIn(0.05f, 1f)
                    val bh = max(12f * s, amp * boxH)
                    val bx = x0 + i * (barW + gap)
                    rectF.set(bx, cy - bh * 0.5f, bx + barW, cy + bh * 0.5f)
                    canvas.drawRoundRect(rectF, barW * 0.5f, barW * 0.5f, fillPaint)
                }
                fillPaint.shader = null
                if (peaks != null) {
                    fillPaint.color = pal.accent
                    val capH = max(3f, 5f * s)
                    for (i in 0 until min(count, peaks.size)) {
                        val ph = peaks[i].coerceIn(0.06f, 1f) * boxH
                        val bx = x0 + i * (barW + gap)
                        rectF.set(bx, cy - ph * 0.5f - capH - 3f * s, bx + barW, cy - ph * 0.5f - 3f * s)
                        canvas.drawRoundRect(rectF, capH * 0.5f, capH * 0.5f, fillPaint)
                        rectF.set(bx, cy + ph * 0.5f + 3f * s, bx + barW, cy + ph * 0.5f + 3f * s + capH)
                        canvas.drawRoundRect(rectF, capH * 0.5f, capH * 0.5f, fillPaint)
                    }
                }
            }

            VisualizerStyle.MIRROR -> {
                val boxW = min(w * 0.86f, minSide * 0.98f)
                val x0 = (w - boxW) * 0.5f
                val halfH = min(h * 0.19f, 230f * s)
                val gap = max(4f, 8f * s)
                val barW = max(5f, (boxW - gap * (count - 1)) / count)
                val topGrad = LinearGradient(0f, cy - halfH, 0f, cy, intArrayOf(pal.accent, pal.primary, pal.secondary), null, Shader.TileMode.CLAMP)
                val botGrad = LinearGradient(0f, cy, 0f, cy + halfH, withAlpha(pal.secondary, 185), withAlpha(pal.primary, 24), Shader.TileMode.CLAMP)
                for (i in 0 until count) {
                    val amp = bins[i].coerceIn(0.05f, 1f)
                    val bh = max(10f * s, amp * halfH)
                    val bx = x0 + i * (barW + gap)
                    fillPaint.shader = topGrad
                    rectF.set(bx, cy - bh - 3f * s, bx + barW, cy - 3f * s)
                    canvas.drawRoundRect(rectF, 5f * s, 5f * s, fillPaint)
                    fillPaint.shader = botGrad
                    rectF.set(bx, cy + 3f * s, bx + barW, cy + 3f * s + bh * 0.72f)
                    canvas.drawRoundRect(rectF, 5f * s, 5f * s, fillPaint)
                }
                fillPaint.shader = null
                if (peaks != null) {
                    fillPaint.color = pal.accent
                    val capH = max(3f, 4f * s)
                    for (i in 0 until min(count, peaks.size)) {
                        val bh = max(10f * s, peaks[i].coerceIn(0f, 1f) * halfH)
                        val bx = x0 + i * (barW + gap)
                        canvas.drawRect(bx, cy - bh - 9f * s, bx + barW, cy - bh - 9f * s + capH, fillPaint)
                    }
                }
                fillPaint.color = Color.argb(102, 255, 255, 255)
                canvas.drawRect(x0, cy - 1.5f * s, x0 + boxW, cy + 1.5f * s, fillPaint)
            }

            VisualizerStyle.CIRCLE -> {
                val baseR = 175f * s * pulse
                val maxLen = 195f * s
                val spokes = count * 2
                canvas.translate(cx, cy)
                canvas.rotate(timeSec * 8f)
                // Soft inner glow
                fillPaint.shader = null
                fillPaint.color = withAlpha(pal.primary, (28 + bass * 38).roundToInt())
                canvas.drawCircle(0f, 0f, baseR * 1.15f, fillPaint)
                glowPaint.strokeWidth = max(7f, 16f * s)
                strokePaint.strokeWidth = max(4f, 10f * s)
                for (i in 0 until spokes) {
                    val angle = (i.toDouble() / spokes) * PI * 2.0
                    val binIdx = if (i < count) i else spokes - 1 - i
                    val amp = bins[binIdx].coerceIn(0.06f, 1f)
                    val len = 18f * s + amp * maxLen
                    val col = if (i % 2 == 0) pal.primary else pal.secondary
                    val ca = cos(angle).toFloat()
                    val sa = sin(angle).toFloat()
                    glowPaint.color = withAlpha(col, 48)
                    canvas.drawLine(ca * baseR, sa * baseR, ca * (baseR + len), sa * (baseR + len), glowPaint)
                    strokePaint.color = col
                    canvas.drawLine(ca * baseR, sa * baseR, ca * (baseR + len), sa * (baseR + len), strokePaint)
                }
                strokePaint.strokeWidth = max(2f, 3f * s)
                strokePaint.color = withAlpha(pal.accent, 90)
                canvas.drawCircle(0f, 0f, baseR - 14f * s, strokePaint)
            }

            VisualizerStyle.WAVE -> {
                val padX = w * 0.065f
                val span = w - padX * 2f
                val maxAmp = min(h * 0.16f, 200f * s) * pulse
                val specs = arrayOf(
                    Triple(withAlpha(pal.secondary, 140), 1.15f, 0f to 7f * s),
                    Triple(withAlpha(pal.primary, 230), 1.0f, 1.1f to 8f * s),
                    Triple(withAlpha(pal.accent, 198), 0.72f, 2.3f to 5f * s),
                )
                for ((col, scale, phaseWidth) in specs) {
                    path.reset()
                    for (i in 0..80) {
                        val t = i / 80f
                        val x = padX + t * span
                        val bIdx = min(count - 1, (t * count).toInt())
                        val amp = (0.08f + bins[bIdx] * 0.92f) * maxAmp * scale
                        val env = sin(t * PI).toFloat()
                        val y = cy + sin(t * PI * 5.0 + timeSec * 4.2 + phaseWidth.first).toFloat() * amp * env
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    glowPaint.color = withAlpha(col, 48)
                    glowPaint.strokeWidth = phaseWidth.second * 2.2f
                    canvas.drawPath(path, glowPaint)
                    strokePaint.color = col
                    strokePaint.strokeWidth = max(2.5f, phaseWidth.second)
                    canvas.drawPath(path, strokePaint)
                }
            }

            VisualizerStyle.ORB -> {
                val r = (135f + energy * 125f + bass * 55f) * s
                strokePaint.strokeWidth = max(2f, 4f * s)
                for (ring in 3 downTo 1) {
                    val rr = r + ring * 52f * s + sin(timeSec * 2.4 + ring).toFloat() * 12f * s
                    strokePaint.color = withAlpha(pal.primary, 86 / ring)
                    canvas.drawCircle(cx, cy, rr, strokePaint)
                }
                fillPaint.shader = RadialGradient(
                    cx - 28f * s, cy - 28f * s, max(10f, r),
                    intArrayOf(pal.accent, pal.primary, pal.secondary, Color.TRANSPARENT),
                    floatArrayOf(0f, 0.45f, 0.85f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(cx, cy, r, fillPaint)
                fillPaint.shader = null
            }

            VisualizerStyle.DOTS -> {
                val cols = 18
                val rows = 14
                val boxW = min(w * 0.84f, minSide * 0.96f)
                val boxH = min(h * 0.34f, 420f * s)
                val startX = (w - boxW) * 0.5f
                val startY = cy - boxH * 0.5f
                val cellW = boxW / cols
                val cellH = boxH / rows
                val dotR = min(cellW, cellH) * 0.34f
                fillPaint.shader = null
                for (c in 0 until cols) {
                    val bIdx = min(count - 1, (c * count) / cols)
                    val lit = max(1, (bins[bIdx] * rows).roundToInt())
                    val peakRow = if (peaks != null) {
                        min(rows - 1, max(lit - 1, (peaks[min(peaks.lastIndex, bIdx)] * rows).roundToInt() - 1))
                    } else -1
                    for (r in 0 until rows) {
                        val fromBottom = rows - 1 - r
                        val ratio = fromBottom.toFloat() / rows
                        fillPaint.color = when {
                            fromBottom == peakRow && peakRow >= lit -> pal.accent
                            fromBottom < lit -> when {
                                ratio > 0.72f -> pal.accent
                                ratio > 0.38f -> pal.primary
                                else -> pal.secondary
                            }
                            else -> Color.argb(22, 255, 255, 255)
                        }
                        canvas.drawCircle(startX + (c + 0.5f) * cellW, startY + (r + 0.5f) * cellH, dotR, fillPaint)
                    }
                }
            }

            VisualizerStyle.DNA -> {
                val steps = 30
                val spanH = min(h * 0.44f, 580f * s)
                val startY = cy - spanH * 0.5f
                strokePaint.color = Color.argb(56, 255, 255, 255)
                strokePaint.strokeWidth = max(1.5f, 3f * s)
                fillPaint.shader = null
                for (i in 0 until steps) {
                    val t = i.toFloat() / (steps - 1)
                    val y = startY + t * spanH
                    val bIdx = min(count - 1, (t * count).toInt())
                    val widthAmp = (120f + bins[bIdx] * 175f) * s * pulse
                    val phase = t * PI * 3.5 + timeSec * 2.8
                    val x1 = cx + sin(phase).toFloat() * widthAmp
                    val x2 = cx - sin(phase).toFloat() * widthAmp
                    canvas.drawLine(x1, y, x2, y, strokePaint)
                    val r = (9f + bins[bIdx] * 8f) * s
                    fillPaint.color = withAlpha(pal.primary, 52)
                    canvas.drawCircle(x1, y, r * 1.6f, fillPaint)
                    fillPaint.color = pal.primary
                    canvas.drawCircle(x1, y, r, fillPaint)
                    fillPaint.color = withAlpha(pal.secondary, 52)
                    canvas.drawCircle(x2, y, r * 1.6f, fillPaint)
                    fillPaint.color = pal.secondary
                    canvas.drawCircle(x2, y, r, fillPaint)
                }
            }

            VisualizerStyle.PEAKS -> {
                val baseY = cy + min(h * 0.16f, 190f * s)
                val padX = w * 0.06f
                val maxH = min(h * 0.28f, 360f * s)
                val layers = arrayOf(
                    Triple(0, withAlpha(pal.secondary, 88) to pal.secondary, maxH),
                    Triple(4, withAlpha(pal.primary, 108) to pal.primary, maxH * 0.8f),
                    Triple(8, withAlpha(pal.accent, 68) to pal.accent, maxH * 0.58f),
                )
                strokePaint.strokeWidth = max(2f, 3.5f * s)
                fillPaint.shader = null
                for ((shift, colors, mult) in layers) {
                    path.reset()
                    path.moveTo(padX, baseY)
                    for (i in 0 until count) {
                        val t = i.toFloat() / (count - 1)
                        val x = padX + t * (w - padX * 2f)
                        val env = sin(t * PI).toFloat()
                        val amp = bins[(i + shift) % count] * mult * (0.35f + env * 0.65f)
                        path.lineTo(x, baseY - 14f * s - amp)
                    }
                    path.lineTo(w - padX, baseY)
                    path.close()
                    fillPaint.color = colors.first
                    canvas.drawPath(path, fillPaint)
                    strokePaint.color = colors.second
                    canvas.drawPath(path, strokePaint)
                }
            }

            VisualizerStyle.RING -> {
                val points = 72
                val baseR = 205f * s * pulse
                fun drawLoop(scale: Float, col: Int, width: Float, phaseOff: Float) {
                    path.reset()
                    for (i in 0..points) {
                        val t = i.toFloat() / points
                        val angle = t * PI * 2.0 + timeSec * 0.45 + phaseOff
                        val bIdx = (abs(sin(t * PI * 2.0)) * (count - 1)).toInt().coerceIn(0, count - 1)
                        val r = baseR + bins[bIdx] * 145f * s * scale
                        val x = cx + cos(angle).toFloat() * r
                        val y = cy + sin(angle).toFloat() * r
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    path.close()
                    glowPaint.color = withAlpha(col, 48)
                    glowPaint.strokeWidth = width * 2.1f
                    canvas.drawPath(path, glowPaint)
                    strokePaint.color = col
                    strokePaint.strokeWidth = max(2f, width)
                    canvas.drawPath(path, strokePaint)
                }
                drawLoop(1.15f, withAlpha(pal.secondary, 140), 6f * s, 0.5f)
                drawLoop(1.0f, pal.primary, 8f * s, 0f)
                drawLoop(0.65f, withAlpha(pal.accent, 198), 4f * s, -0.4f)
            }

            VisualizerStyle.FIREFLIES -> {
                // Zero per-frame RadialGradient allocations: reuse 3 unit-radius shaders positioned via Matrix
                val shaders = getFireflyShaders(palette)
                val particles = 42
                val spreadX = min(w * 0.36f, 360f * s)
                val spreadY = min(h * 0.28f, 320f * s)
                for (i in 0 until particles) {
                    val amp = bins[i % count]
                    val px = cx + sin(timeSec * (0.45 + (i % 5) * 0.12) + i * 6.47).toFloat() * (spreadX + amp * 90f * s)
                    val py = cy + cos(timeSec * (0.38 + (i % 7) * 0.10) + i * 8.15).toFloat() * (spreadY + amp * 110f * s)
                    val r = max(4f, (6f + amp * 28f + (i % 3) * 3f) * s)
                    val shader = shaders[i % 3]
                    shaderMatrix.reset()
                    shaderMatrix.setScale(r, r)
                    shaderMatrix.postTranslate(px, py)
                    shader.setLocalMatrix(shaderMatrix)
                    fillPaint.shader = shader
                    canvas.drawCircle(px, py, r, fillPaint)
                }
                fillPaint.shader = null
            }

            VisualizerStyle.BLOCKS -> {
                val cols = 16
                val segs = 14
                val boxW = min(w * 0.86f, minSide * 0.98f)
                val boxH = min(h * 0.32f, 400f * s)
                val x0 = (w - boxW) * 0.5f
                val y0 = cy - boxH * 0.5f
                val colGap = max(4f, 10f * s)
                val rowGap = max(3f, 6f * s)
                val segW = (boxW - colGap * (cols - 1)) / cols
                val segH = (boxH - rowGap * (segs - 1)) / segs
                fillPaint.shader = null
                for (c in 0 until cols) {
                    val bIdx = min(count - 1, (c * count) / cols)
                    val lit = max(1, (bins[bIdx] * segs).roundToInt())
                    for (k in 0 until lit) {
                        val bx = x0 + c * (segW + colGap)
                        val by = y0 + boxH - (k + 1) * segH - k * rowGap
                        val ratio = k.toFloat() / segs
                        fillPaint.color = when {
                            ratio > 0.78f -> pal.primary
                            ratio > 0.48f -> pal.accent
                            else -> pal.secondary
                        }
                        rectF.set(bx, by, bx + segW, by + segH)
                        canvas.drawRoundRect(rectF, 4f * s, 4f * s, fillPaint)
                    }
                    if (peaks != null) {
                        val peakIdx = min(peaks.lastIndex, bIdx)
                        val peakSeg = min(segs - 1, max(lit, (peaks[peakIdx] * segs).roundToInt() - 1))
                        val bx = x0 + c * (segW + colGap)
                        val by = y0 + boxH - (peakSeg + 1) * segH - peakSeg * rowGap
                        fillPaint.color = pal.accent
                        rectF.set(bx, by, bx + segW, by + segH * 0.65f)
                        canvas.drawRoundRect(rectF, 3f * s, 3f * s, fillPaint)
                    }
                }
            }

            VisualizerStyle.HORIZON -> {
                // Transparent scanline cutout slices using offscreen Bitmap + PorterDuff.Mode.CLEAR
                val sunR = (155f + energy * 38f + bass * 24f) * s
                val sunY = cy - 40f * s
                val bmpSize = max(64, ceil(sunR * 2.4f).toInt())
                var hb = horizonBmp
                if (hb == null || hb.width != bmpSize || hb.height != bmpSize) {
                    hb = Bitmap.createBitmap(bmpSize, bmpSize, Bitmap.Config.ARGB_8888)
                    horizonBmp = hb
                    horizonCanvas = Canvas(hb)
                }
                val hc = horizonCanvas!!
                val sc = bmpSize * 0.5f
                hb.eraseColor(Color.TRANSPARENT)
                fillPaint.shader = LinearGradient(
                    sc, sc - sunR, sc, sc + sunR,
                    intArrayOf(pal.accent, pal.primary, pal.secondary), null, Shader.TileMode.CLAMP,
                )
                hc.drawCircle(sc, sc, sunR, fillPaint)
                fillPaint.shader = null
                for (i in 0 until 6) {
                    val ly = sc + (16f + i * 23f) * s
                    val lh = (4f + i * 1.6f) * s
                    hc.drawRect(sc - sunR - 6f, ly, sc + sunR + 6f, ly + lh, clearPaint)
                }
                canvas.drawBitmap(hb, cx - sc, sunY - sc, bmpPaint)

                val baseY = sunY + sunR + 26f * s
                val padX = w * 0.055f
                val span = w - padX * 2f
                path.reset()
                for (i in 0 until count) {
                    val x = padX + (i.toFloat() / (count - 1)) * span
                    val y = baseY - bins[i] * 140f * s
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                glowPaint.color = withAlpha(pal.primary, 65)
                glowPaint.strokeWidth = max(6f, 12f * s)
                canvas.drawPath(path, glowPaint)
                strokePaint.color = pal.primary
                strokePaint.strokeWidth = max(3f, 6f * s)
                canvas.drawPath(path, strokePaint)

                val gridBottom = min(h - 40f * s, baseY + 320f * s)
                strokePaint.color = withAlpha(pal.secondary, 112)
                strokePaint.strokeWidth = max(1f, 2f * s)
                for (r in 1..6) {
                    val gy = baseY + r * r * 9f * s
                    if (gy > gridBottom) break
                    canvas.drawLine(padX, gy, w - padX, gy, strokePaint)
                }
                for (c in -5..5) {
                    canvas.drawLine(cx + c * 68f * s, baseY, cx + c * 195f * s, gridBottom, strokePaint)
                }
            }

            VisualizerStyle.OFF -> Unit
        }
        canvas.restore()
    }

    /** Slim horizontal EQ ribbon used in Floating Card Split bottom edge. */
    fun drawSlimEqRibbon(
        canvas: Canvas,
        bins: FloatArray,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        palette: VisualizerPalette,
    ) {
        if (bins.isEmpty()) return
        val pal = colorsFor(palette)
        val count = bins.size
        val gap = max(3f, w * 0.009f)
        val barW = max(4f, (w - gap * (count - 1)) / count)
        fillPaint.shader = LinearGradient(
            x, y, x + w, y,
            intArrayOf(pal.secondary, pal.primary, pal.accent), null, Shader.TileMode.CLAMP,
        )
        for (i in 0 until count) {
            val amp = bins[i].coerceIn(0.08f, 1f)
            val bh = max(4f, amp * h)
            val bx = x + i * (barW + gap)
            rectF.set(bx, y + h - bh, bx + barW, y + h)
            canvas.drawRoundRect(rectF, barW * 0.5f, barW * 0.5f, fillPaint)
        }
        fillPaint.shader = null
    }

    /** Slim centered waveform used at the bottom of Corner PiP mode. */
    fun drawSlimWaveform(
        canvas: Canvas,
        bins: FloatArray,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        timeSec: Float,
        palette: VisualizerPalette,
    ) {
        if (bins.isEmpty()) return
        val pal = colorsFor(palette)
        val midY = y + h * 0.5f
        val count = bins.size
        path.reset()
        for (i in 0..56) {
            val t = i / 56f
            val px = x + t * w
            val idx = min(count - 1, (t * count).toInt())
            val env = sin(t * PI).toFloat()
            val amp = (0.1f + bins[idx] * 0.9f) * h * 0.48f * env
            val py = midY + sin(t * PI * 6.0 + timeSec * 5.0).toFloat() * amp
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        glowPaint.color = withAlpha(pal.primary, 64)
        glowPaint.strokeWidth = max(5f, h * 0.16f)
        canvas.drawPath(path, glowPaint)
        strokePaint.shader = LinearGradient(
            x, y, x + w, y,
            intArrayOf(pal.secondary, pal.primary, pal.accent), null, Shader.TileMode.CLAMP,
        )
        strokePaint.strokeWidth = max(2.5f, h * 0.08f)
        canvas.drawPath(path, strokePaint)
        strokePaint.shader = null
    }
}
