package com.singcomfy.app.recorder

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.util.Log
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offscreen EGL 1.4 + OpenGL ES 3.0 GPU camera effects renderer for Android.
 * Owns a dedicated single-thread GL executor so the EGL context stays permanently bound
 * on one thread regardless of coroutine dispatcher thread hopping, and reuses double-buffered
 * output Bitmaps + FBOs + textures to avoid per-frame allocations and CPU pixel loops.
 */
internal class CameraGlRenderer : Closeable {
    companion object {
        private const val TAG = "CameraGlRenderer"
        private const val MASK_SIZE = 256
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040

        private val FACE_OVAL = intArrayOf(
            10, 338, 297, 332, 284, 251, 389, 356, 454, 323, 361, 288, 397, 365, 379, 378, 400, 377,
            152, 148, 176, 149, 150, 136, 172, 58, 132, 93, 234, 127, 162, 21, 54, 103, 67, 109,
        )
        private val LEFT_EYE = intArrayOf(33, 246, 161, 160, 159, 158, 157, 173, 133, 155, 154, 153, 145, 144, 163, 7)
        private val RIGHT_EYE = intArrayOf(362, 398, 384, 385, 386, 387, 388, 466, 263, 249, 390, 373, 374, 380, 381, 382)
        private val LEFT_BROW = intArrayOf(70, 63, 105, 66, 107, 55, 65, 52, 53, 46)
        private val RIGHT_BROW = intArrayOf(336, 296, 334, 293, 300, 276, 283, 282, 295, 285)
        private val OUTER_LIPS = intArrayOf(61, 185, 40, 39, 37, 0, 267, 269, 270, 409, 291, 375, 321, 405, 314, 17, 84, 181, 91, 146)
        private val INNER_LIPS = intArrayOf(78, 191, 80, 81, 82, 13, 312, 311, 310, 415, 308, 324, 318, 402, 317, 14, 87, 178, 88, 95)
    }

    private data class FboTarget(
        val fbo: Int,
        val tex: Int,
        var width: Int,
        var height: Int,
    )

    private data class FaceAnchors(
        val centerX: Float, val centerY: Float,
        val sizeW: Float, val sizeH: Float,
        val leftEyeX: Float, val leftEyeY: Float,
        val rightEyeX: Float, val rightEyeY: Float,
        val leftJawX: Float, val leftJawY: Float,
        val rightJawX: Float, val rightJawY: Float,
        val chinX: Float, val chinY: Float,
    )

    private val glExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SingComfy-CameraGL").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)
    @Volatile var available: Boolean = false
        private set

    // EGL state (owned exclusively by glExecutor thread)
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    // GL programs & VAO
    private var beautyProg = 0
    private var matteProg = 0
    private var bokehProg = 0
    private var compositeProg = 0
    private var vaoId = 0

    // Persistent textures
    private var cameraTex = 0
    private var faceMaskTex = 0
    private var segMaskTex = 0
    private var backdropTex = 0
    private var depthLayerTex = 0
    private val lutTextures = EnumMap<CameraLook, Int>(CameraLook::class.java)

    private var depthBmp: Bitmap? = null
    private var lastDepthKey: String = ""
    private var hasDepthTex = false

    // Persistent FBOs
    private var beautyFbo: FboTarget? = null
    private var matteFbo: FboTarget? = null
    private var bokehFbo: FboTarget? = null
    private var outputFbo: FboTarget? = null

    // Reusable double-buffered output Bitmaps + direct readback ByteBuffer (zero per-frame allocations)
    private val outBitmaps = arrayOfNulls<Bitmap>(2)
    private var outIndex = 0
    private var readbackBuf: ByteBuffer? = null
    private var curWidth = 0
    private var curHeight = 0

    // Reusable 256x256 face mask rasterization buffers (only updated when landmarks reference changes)
    private val maskTmpBmp = Bitmap.createBitmap(MASK_SIZE, MASK_SIZE, Bitmap.Config.ARGB_8888)
    private val maskTmpCanvas = Canvas(maskTmpBmp)
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val maskPixels = IntArray(MASK_SIZE * MASK_SIZE)
    private val faceMaskBuf: ByteBuffer = ByteBuffer.allocateDirect(MASK_SIZE * MASK_SIZE * 4).order(ByteOrder.nativeOrder())
    private var lastLandmarksRef: List<NormalizedLandmark>? = null
    private var anchors: FaceAnchors? = null
    private var hasFaceMask = false

    // Segmentation mask upload tracking
    private var lastMaskGen = -1L
    private var hasSegMask = false
    private var lastBackdropRef: Bitmap? = null

    init {
        available = runCatching {
            glExecutor.submit<Boolean> { initGlOnThread() }.get(5, TimeUnit.SECONDS)
        }.getOrElse {
            Log.w(TAG, "OpenGL ES 3.0 init failed, will use fallback", it)
            false
        }
    }

    private fun initGlOnThread(): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val es3Attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE,
        )
        var ok = EGL14.eglChooseConfig(eglDisplay, es3Attribs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0
        if (!ok) {
            val es2Attribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE,
            )
            ok = EGL14.eglChooseConfig(eglDisplay, es2Attribs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0
        }
        val config = configs[0] ?: return false

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) return false

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, config, pbufAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) return false

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false

        beautyProg = createProgram(CameraShaders.QUAD_VERT, CameraShaders.BEAUTY_FRAG)
        matteProg = createProgram(CameraShaders.QUAD_VERT, CameraShaders.MATTE_FRAG)
        bokehProg = createProgram(CameraShaders.QUAD_VERT, CameraShaders.BOKEH_FRAG)
        compositeProg = createProgram(CameraShaders.QUAD_VERT, CameraShaders.COMPOSITE_FRAG)
        if (beautyProg == 0 || matteProg == 0 || bokehProg == 0 || compositeProg == 0) {
            releaseGlOnThread()
            return false
        }

        val vaoArr = IntArray(1)
        GLES30.glGenVertexArrays(1, vaoArr, 0)
        vaoId = vaoArr[0]

        cameraTex = createTex2D()
        faceMaskTex = createTex2D()
        segMaskTex = createTex2D()
        backdropTex = createTex2D()
        depthLayerTex = createTex2D()
        return true
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        if (shader == 0) return 0
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Shader compile error: ${GLES30.glGetShaderInfoLog(shader)}")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun createProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        if (vs == 0 || fs == 0) {
            if (vs != 0) GLES30.glDeleteShader(vs)
            if (fs != 0) GLES30.glDeleteShader(fs)
            return 0
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Program link error: ${GLES30.glGetProgramInfoLog(prog)}")
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun createTex2D(): Int {
        val arr = IntArray(1)
        GLES30.glGenTextures(1, arr, 0)
        val tex = arr[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return tex
    }

    private fun createFbo(width: Int, height: Int): FboTarget {
        val tex = createTex2D()
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, width, height, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null,
        )
        val fboArr = IntArray(1)
        GLES30.glGenFramebuffers(1, fboArr, 0)
        val fbo = fboArr[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return FboTarget(fbo, tex, width, height)
    }

    private fun resizeFbo(target: FboTarget, width: Int, height: Int) {
        if (target.width == width && target.height == height) return
        target.width = width
        target.height = height
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, target.tex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, width, height, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null,
        )
    }

    private fun ensureSize(w: Int, h: Int) {
        val halfW = max(2, (w / 2f).roundToInt())
        val halfH = max(2, (h / 2f).roundToInt())
        if (beautyFbo == null) {
            beautyFbo = createFbo(w, h)
            matteFbo = createFbo(halfW, halfH)
            bokehFbo = createFbo(halfW, halfH)
            outputFbo = createFbo(w, h)
        } else {
            resizeFbo(beautyFbo!!, w, h)
            resizeFbo(matteFbo!!, halfW, halfH)
            resizeFbo(bokehFbo!!, halfW, halfH)
            resizeFbo(outputFbo!!, w, h)
        }
        if (curWidth != w || curHeight != h) {
            curWidth = w
            curHeight = h
            // Drop references without calling recycle() so Compose/encoder never sees a recycled Bitmap
            outBitmaps[0] = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            outBitmaps[1] = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            readbackBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        }
    }

    private fun getLutTexture(look: CameraLook): Int {
        lutTextures[look]?.let { return it }
        val arr = IntArray(1)
        GLES30.glGenTextures(1, arr, 0)
        val tex = arr[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, tex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        val data = CameraLut.getLut3D(look)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8,
            CameraLut.LUT_SIZE, CameraLut.LUT_SIZE, CameraLut.LUT_SIZE,
            0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, data,
        )
        lutTextures[look] = tex
        return tex
    }

    /**
     * Rasterizes MediaPipe 468-point face landmarks into an un-premultiplied 256x256 RGBA8 texture:
     * R = skin oval minus eyes/brows/lips, G = eyes, B = lips (outer minus inner), A = inner mouth/teeth.
     */
    private fun updateFaceMask(points: List<NormalizedLandmark>?) {
        if (points === lastLandmarksRef) return
        lastLandmarksRef = points
        if (points == null || points.size < 468) {
            hasFaceMask = false
            anchors = null
            return
        }

        val sz = MASK_SIZE.toFloat()
        var minX = 1f
        var maxX = 0f
        var minY = 1f
        var maxY = 0f
        for (idx in FACE_OVAL) {
            val pt = points[idx]
            if (pt.x() < minX) minX = pt.x()
            if (pt.x() > maxX) maxX = pt.x()
            if (pt.y() < minY) minY = pt.y()
            if (pt.y() > maxY) maxY = pt.y()
        }
        val faceW = max(0.04f, maxX - minX)
        val faceH = max(0.04f, maxY - minY)
        val centerX = (minX + maxX) * 0.5f
        val centerY = (minY + maxY) * 0.5f

        fun avgX(vararg ids: Int): Float = ids.sumOf { points[it].x().toDouble() }.toFloat() / ids.size
        fun avgY(vararg ids: Int): Float = ids.sumOf { points[it].y().toDouble() }.toFloat() / ids.size

        anchors = FaceAnchors(
            centerX = centerX,
            centerY = centerY,
            sizeW = faceW,
            sizeH = faceH,
            leftEyeX = avgX(33, 133, 159, 145),
            leftEyeY = avgY(33, 133, 159, 145),
            rightEyeX = avgX(362, 263, 386, 374),
            rightEyeY = avgY(362, 263, 386, 374),
            leftJawX = points[172].x(),
            leftJawY = points[172].y(),
            rightJawX = points[397].x(),
            rightJawY = points[397].y(),
            chinX = points[152].x(),
            chinY = points[152].y(),
        )

        fun trace(indices: IntArray, scale: Float = 1f): Path = Path().apply {
            for (i in indices.indices) {
                val pt = points[indices[i]]
                val px = (centerX + (pt.x() - centerX) * scale) * sz
                val py = (centerY + (pt.y() - centerY) * scale) * sz
                if (i == 0) moveTo(px, py) else lineTo(px, py)
            }
            close()
        }

        val featherSkin = max(2f, faceW * sz * 0.085f)
        val featherFeat = max(1f, faceW * sz * 0.025f)
        val count = MASK_SIZE * MASK_SIZE
        val buf = faceMaskBuf

        fun renderChannel(channelOffset: Int, blurRadius: Float, draw: (Canvas, Paint) -> Unit) {
            maskTmpBmp.eraseColor(Color.BLACK)
            maskPaint.reset()
            maskPaint.isAntiAlias = true
            maskPaint.style = Paint.Style.FILL
            maskPaint.maskFilter = if (blurRadius > 0.5f) {
                BlurMaskFilter(blurRadius, BlurMaskFilter.Blur.NORMAL)
            } else {
                null
            }
            draw(maskTmpCanvas, maskPaint)
            maskTmpBmp.getPixels(maskPixels, 0, MASK_SIZE, 0, 0, MASK_SIZE, MASK_SIZE)
            var idx = channelOffset
            for (i in 0 until count) {
                buf.put(idx, ((maskPixels[i] shr 16) and 0xFF).toByte())
                idx += 4
            }
        }

        // R: face oval (inset slightly) minus eyes, brows, and lips
        renderChannel(0, featherSkin) { c, p ->
            p.color = Color.WHITE
            c.drawPath(trace(FACE_OVAL, 0.94f), p)
            p.color = Color.BLACK
            p.style = Paint.Style.FILL_AND_STROKE
            p.strokeWidth = max(2f, faceW * sz * 0.032f)
            p.strokeJoin = Paint.Join.ROUND
            p.maskFilter = BlurMaskFilter(featherFeat, BlurMaskFilter.Blur.NORMAL)
            c.drawPath(trace(LEFT_EYE), p)
            c.drawPath(trace(RIGHT_EYE), p)
            c.drawPath(trace(LEFT_BROW), p)
            c.drawPath(trace(RIGHT_BROW), p)
            c.drawPath(trace(OUTER_LIPS), p)
        }

        // G: eyes
        renderChannel(1, featherFeat) { c, p ->
            p.color = Color.WHITE
            c.drawPath(trace(LEFT_EYE), p)
            c.drawPath(trace(RIGHT_EYE), p)
        }

        // B: outer lips minus inner opening
        renderChannel(2, featherFeat) { c, p ->
            p.color = Color.WHITE
            c.drawPath(trace(OUTER_LIPS), p)
            p.color = Color.BLACK
            c.drawPath(trace(INNER_LIPS), p)
        }

        // A: inner mouth / teeth
        renderChannel(3, featherFeat * 0.7f) { c, p ->
            p.color = Color.WHITE
            c.drawPath(trace(INNER_LIPS), p)
        }

        buf.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, faceMaskTex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, MASK_SIZE, MASK_SIZE, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf,
        )
        hasFaceMask = true
    }

    internal data class SegMaskFrame(
        val buffer: ByteBuffer,
        val width: Int,
        val height: Int,
        val generation: Long,
    )

    internal data class DepthLayerSpec(
        val title: String,
        val palette: VisualizerPalette,
        val energy: Float,
        val timeSec: Float,
    )

    private fun updateDepthLayer(spec: DepthLayerSpec?, w: Int, h: Int) {
        if (spec == null || depthLayerTex == 0) {
            hasDepthTex = false
            return
        }
        val cleanTitle = spec.title.trim().ifEmpty { "SINGCOMFY" }.uppercase()
        val key = "$cleanTitle|${w}x$h|${spec.palette.name}"
        if (key == lastDepthKey && hasDepthTex) return
        lastDepthKey = key

        val targetW = min(1024, max(512, w))
        val targetH = max(256, (targetW * h) / max(1, w))
        val bmp = depthBmp?.takeIf { !it.isRecycled && it.width == targetW && it.height == targetH }
            ?: Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888).also {
                depthBmp = it
            }
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp)
        val pal = RecorderVisualizers.colorsFor(spec.palette)
        val maxTextW = targetW * 0.86f
        var fontSize = min(targetW * 0.145f, targetH * 0.155f)
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            style = Paint.Style.FILL
        }

        fun layoutLines(sz: Float): List<String> {
            tp.textSize = sz
            if (tp.measureText(cleanTitle) <= maxTextW) return listOf(cleanTitle)
            val words = cleanTitle.split(Regex("\\s+"))
            if (words.size <= 1) return listOf(cleanTitle.take(14))
            val l1 = mutableListOf<String>()
            val l2 = mutableListOf<String>()
            for (word in words) {
                val cand = (l1 + word).joinToString(" ")
                if (l1.isEmpty() || (l2.isEmpty() && tp.measureText(cand) <= maxTextW)) l1.add(word) else l2.add(word)
            }
            return if (l2.isNotEmpty()) listOf(l1.joinToString(" "), l2.joinToString(" ")) else listOf(l1.joinToString(" "))
        }

        var lines = layoutLines(fontSize)
        while (fontSize > 38f && lines.any { tp.measureText(it) > maxTextW }) {
            fontSize -= 6f
            lines = layoutLines(fontSize)
        }
        tp.textSize = fontSize
        val lineH = fontSize * 1.04f
        val centerY = targetH * if (lines.size > 1) 0.22f else 0.20f
        val fm = tp.fontMetrics
        val baselineOff = -(fm.ascent + fm.descent) * 0.5f

        val strokeP = Paint(tp).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(4f, fontSize * 0.06f)
            strokeJoin = Paint.Join.ROUND
            color = Color.argb(132, 10, 8, 18)
        }
        tp.shader = android.graphics.LinearGradient(
            targetW * 0.15f, centerY - lineH, targetW * 0.85f, centerY + lineH,
            intArrayOf(Color.WHITE, pal.accent, pal.primary), null, android.graphics.Shader.TileMode.CLAMP,
        )
        lines.forEachIndexed { idx, line ->
            val y = centerY + (idx - (lines.size - 1) * 0.5f) * lineH + baselineOff
            c.drawText(line, targetW * 0.5f, y, strokeP)
            c.drawText(line, targetW * 0.5f, y, tp)
        }

        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthLayerTex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        hasDepthTex = true
    }

    fun render(
        frame: Bitmap,
        fx: CameraSettings,
        landmarks: List<NormalizedLandmark>?,
        segMask: SegMaskFrame?,
        backdrop: Bitmap?,
        depthLayer: DepthLayerSpec? = null,
    ): Bitmap? {
        if (!available || closed.get()) return null
        return runCatching {
            glExecutor.submit<Bitmap?> {
                renderOnThread(frame, fx, landmarks, segMask, backdrop, depthLayer)
            }.get()
        }.getOrElse {
            Log.e(TAG, "GL render failed", it)
            null
        }
    }

    private fun renderOnThread(
        frame: Bitmap,
        fx: CameraSettings,
        landmarks: List<NormalizedLandmark>?,
        segMask: SegMaskFrame?,
        backdrop: Bitmap?,
        depthLayer: DepthLayerSpec?,
    ): Bitmap? {
        if (closed.get() || eglContext == EGL14.EGL_NO_CONTEXT) return null
        val w = frame.width
        val h = frame.height
        if (w <= 0 || h <= 0) return null

        ensureSize(w, h)

        // Upload camera bitmap
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cameraTex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, frame, 0)

        val needBeauty = fx.beauty > 0f
        if (needBeauty) {
            updateFaceMask(landmarks)
        }

        val bgMode = when (fx.scene) {
            CameraScene.None -> 0
            CameraScene.Blur -> 1
            CameraScene.Replace -> 2
        }
        val wantDepth = depthLayer != null
        if ((bgMode != 0 || wantDepth) && segMask != null && segMask.generation != lastMaskGen) {
            lastMaskGen = segMask.generation
            synchronized(segMask.buffer) {
                segMask.buffer.rewind()
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, segMaskTex)
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, segMask.width, segMask.height, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, segMask.buffer,
                )
            }
            hasSegMask = true
        } else if ((bgMode == 0 && !wantDepth) || segMask == null) {
            if (segMask == null) hasSegMask = false
        }
        if (wantDepth) {
            updateDepthLayer(depthLayer, w, h)
        } else {
            hasDepthTex = false
        }

        GLES30.glBindVertexArray(vaoId)

        // --- PASS 1: Beauty + Face Warp + Landmark Polish ---
        var fgTex = cameraTex
        val bFbo = beautyFbo
        val a = anchors
        if (needBeauty && hasFaceMask && a != null && bFbo != null) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bFbo.fbo)
            GLES30.glViewport(0, 0, bFbo.width, bFbo.height)
            GLES30.glUseProgram(beautyProg)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cameraTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(beautyProg, "uCamera"), 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, faceMaskTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(beautyProg, "uFaceMask"), 1)

            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uFlipY"), 0f)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(beautyProg, "uTexelSize"), 1f / w, 1f / h)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uAspect"), w.toFloat() / h.toFloat())
            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uHasFace"), 1f)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uBeautify"), fx.beauty)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uSmooth"), fx.smooth)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uTone"), fx.tone)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uLighting"), fx.lighting)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uEyes"), fx.eyes)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uGlow"), fx.glow)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uLipTint"), fx.lipTint)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uTeeth"), fx.teeth)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(beautyProg, "uSlim"), fx.slim)

            GLES30.glUniform2f(GLES30.glGetUniformLocation(beautyProg, "uFaceCenter"), a.centerX, a.centerY)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(beautyProg, "uFaceSize"), a.sizeW, a.sizeH)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(beautyProg, "uLeftEye"), a.leftEyeX, a.leftEyeY)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(beautyProg, "uRightEye"), a.rightEyeX, a.rightEyeY)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(beautyProg, "uLeftJaw"), a.leftJawX, a.leftJawY)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(beautyProg, "uRightJaw"), a.rightJawX, a.rightJawY)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(beautyProg, "uChin"), a.chinX, a.chinY)

            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            fgTex = bFbo.tex
        }

        // --- PASS 2: Joint-Bilateral Edge-Refined Matte ---
        val mFbo = matteFbo
        val matteReady = (bgMode != 0 || wantDepth) && hasSegMask && mFbo != null
        if (matteReady && mFbo != null) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mFbo.fbo)
            GLES30.glViewport(0, 0, mFbo.width, mFbo.height)
            GLES30.glUseProgram(matteProg)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cameraTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(matteProg, "uCamera"), 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, segMaskTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(matteProg, "uRawMask"), 1)

            GLES30.glUniform1f(GLES30.glGetUniformLocation(matteProg, "uFlipY"), 0f)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(matteProg, "uTexelSize"), 1f / mFbo.width, 1f / mFbo.height)

            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }

        // --- Optional Backdrop Texture Upload (Replace mode) ---
        var hasBackdrop = false
        var bgOx = 0f
        var bgOy = 0f
        var bgSx = 1f
        var bgSy = 1f
        if (bgMode == 2 && backdrop != null && !backdrop.isRecycled && backdrop.width > 0 && backdrop.height > 0) {
            if (backdrop !== lastBackdropRef) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, backdropTex)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, backdrop, 0)
                lastBackdropRef = backdrop
            }
            val srcAspect = backdrop.width.toFloat() / backdrop.height.toFloat()
            val dstAspect = w.toFloat() / h.toFloat()
            if (srcAspect > dstAspect) {
                bgSx = dstAspect / srcAspect
                bgOx = (1f - bgSx) * 0.5f
            } else {
                bgSy = srcAspect / dstAspect
                bgOy = (1f - bgSy) * 0.5f
            }
            hasBackdrop = true
        }

        // --- PASS 3: Circular Disc Bokeh (Blur mode, or Replace fallback before media is picked) ---
        val bkFbo = bokehFbo
        if (matteReady && (bgMode == 1 || (bgMode == 2 && !hasBackdrop)) && bkFbo != null && mFbo != null) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bkFbo.fbo)
            GLES30.glViewport(0, 0, bkFbo.width, bkFbo.height)
            GLES30.glUseProgram(bokehProg)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cameraTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(bokehProg, "uCamera"), 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mFbo.tex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(bokehProg, "uMatte"), 1)

            GLES30.glUniform1f(GLES30.glGetUniformLocation(bokehProg, "uFlipY"), 0f)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(bokehProg, "uTexelSize"), 1f / bkFbo.width, 1f / bkFbo.height)
            val radius = max(8f, min(20f, min(bkFbo.width, bkFbo.height) * 0.032f))
            GLES30.glUniform1f(GLES30.glGetUniformLocation(bokehProg, "uRadius"), radius)

            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }

        // --- PASS 4: Composite + Filmic Fill Light + 3D LUT Color Grading ---
        val outFbo = outputFbo ?: return null
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, outFbo.fbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(compositeProg)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fgTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(compositeProg, "uForeground"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mFbo?.tex ?: segMaskTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(compositeProg, "uMatte"), 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bkFbo?.tex ?: cameraTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(compositeProg, "uBokeh"), 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, backdropTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(compositeProg, "uBackdrop"), 3)

        val useLut = fx.look != CameraLook.Original
        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, getLutTexture(fx.look))
        GLES30.glUniform1i(GLES30.glGetUniformLocation(compositeProg, "uLut"), 4)

        val depthActive = wantDepth && hasDepthTex && depthLayerTex != 0
        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthLayerTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(compositeProg, "uDepthLayer"), 5)

        // uFlipY = 0.0 renders upright for FBO -> glReadPixels -> Bitmap.copyPixelsFromBuffer
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compositeProg, "uFlipY"), 0f)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(compositeProg, "uBgMode"), bgMode)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compositeProg, "uHasMatte"), if (matteReady) 1f else 0f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compositeProg, "uHasBackdrop"), if (hasBackdrop) 1f else 0f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compositeProg, "uHasDepthLayer"), if (depthActive) 1f else 0f)
        GLES30.glUniform4f(GLES30.glGetUniformLocation(compositeProg, "uBackdropUvRect"), bgOx, bgOy, bgSx, bgSy)
        GLES30.glUniform4f(GLES30.glGetUniformLocation(compositeProg, "uDepthUvRect"), 0f, 0f, 1f, 1f)
        val depthPal = RecorderVisualizers.colorsFor(depthLayer?.palette ?: VisualizerPalette.NEON)
        GLES30.glUniform3f(
            GLES30.glGetUniformLocation(compositeProg, "uDepthHaloColor"),
            Color.red(depthPal.primary) / 255f,
            Color.green(depthPal.primary) / 255f,
            Color.blue(depthPal.primary) / 255f,
        )
        GLES30.glUniform3f(
            GLES30.glGetUniformLocation(compositeProg, "uDepthHaloAccent"),
            Color.red(depthPal.secondary) / 255f,
            Color.green(depthPal.secondary) / 255f,
            Color.blue(depthPal.secondary) / 255f,
        )
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compositeProg, "uDepthEnergy"), depthLayer?.energy ?: 0.2f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compositeProg, "uDepthTime"), depthLayer?.timeSec ?: 0f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compositeProg, "uAspect"), w.toFloat() / max(1, h).toFloat())
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compositeProg, "uFillLight"), fx.light)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compositeProg, "uLutStrength"), fx.strength)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(compositeProg, "uUseLut"), if (useLut) 1f else 0f)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        val buf = readbackBuf ?: return null
        buf.rewind()
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glBindVertexArray(0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        outIndex = (outIndex + 1) and 1
        val outBmp = outBitmaps[outIndex] ?: return null
        buf.rewind()
        outBmp.copyPixelsFromBuffer(buf)
        return outBmp
    }

    private fun deleteFbo(target: FboTarget?) {
        if (target == null) return
        GLES30.glDeleteFramebuffers(1, intArrayOf(target.fbo), 0)
        GLES30.glDeleteTextures(1, intArrayOf(target.tex), 0)
    }

    private fun releaseGlOnThread() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            for (prog in intArrayOf(beautyProg, matteProg, bokehProg, compositeProg)) {
                if (prog != 0) GLES30.glDeleteProgram(prog)
            }
            val texList = mutableListOf<Int>()
            for (t in intArrayOf(cameraTex, faceMaskTex, segMaskTex, backdropTex, depthLayerTex)) {
                if (t != 0) texList.add(t)
            }
            texList.addAll(lutTextures.values)
            if (texList.isNotEmpty()) {
                val arr = texList.toIntArray()
                GLES30.glDeleteTextures(arr.size, arr, 0)
            }
            lutTextures.clear()
            deleteFbo(beautyFbo)
            deleteFbo(matteFbo)
            deleteFbo(bokehFbo)
            deleteFbo(outputFbo)
            beautyFbo = null
            matteFbo = null
            bokehFbo = null
            outputFbo = null
            if (vaoId != 0) {
                GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
                vaoId = 0
            }
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        outBitmaps[0] = null
        outBitmaps[1] = null
        depthBmp = null
        maskTmpBmp.recycle()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        available = false
        runCatching {
            glExecutor.submit { releaseGlOnThread() }.get(2, TimeUnit.SECONDS)
        }
        glExecutor.shutdown()
    }
}
