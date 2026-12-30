package com.singcomfy.app.recorder

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class CameraScene { None, Blur, Replace }

internal data class CameraSettings(
    val look: CameraLook = CameraLook.Original,
    val strength: Float = .8f,
    val light: Float = 0f,
    val beauty: Float = 0f,
    val smooth: Float = .65f,
    val tone: Float = .45f,
    val lighting: Float = .55f,
    val eyes: Float = .5f,
    val glow: Float = .3f,
    val lipTint: Float = .25f,
    val teeth: Float = .25f,
    val slim: Float = 0f,
    val scene: CameraScene = CameraScene.None,
    val media: Uri? = null,
) {
    val active get() = look != CameraLook.Original || light > 0f || beauty > 0f || scene != CameraScene.None
}

/**
 * Real-time GPU camera effects processor shared by preview and both video encoders.
 * MediaPipe inference (GPU delegate with CPU fallback) runs asynchronously on a dedicated
 * worker, while all image processing (bilateral skin smooth + YCbCr gate, landmark polish,
 * joint-bilateral matte refinement, circular disc bokeh, filmic fill light, and 3D LUT grading)
 * runs in OpenGL ES 3.0 via CameraGlRenderer with zero per-frame Bitmap allocations.
 */
internal class CameraStudio(private val context: Context) : Closeable {
    private val glRenderer = CameraGlRenderer()
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var fallbackBmp: Bitmap? = null

    private val faceDelegate = lazy { createFaceLandmarker() }
    private val personDelegate = lazy { createImageSegmenter() }
    private val face by faceDelegate
    private val person by personDelegate

    private val inferenceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SingComfy-CameraVision").apply { isDaemon = true }
    }
    private val inferenceBusy = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val inferenceError = AtomicReference<Throwable?>(null)
    private val latestLandmarks = AtomicReference<List<NormalizedLandmark>?>(null)
    private val latestSegMask = AtomicReference<CameraGlRenderer.SegMaskFrame?>(null)
    private val maskGen = AtomicLong(0L)

    // Double-buffered direct ByteBuffers for temporally smoothed segmentation confidence masks
    private var smoothScores = FloatArray(0)
    private val segBuffers = arrayOfNulls<ByteBuffer>(2)
    private var segBufIdx = 0
    private var maskW = 0
    private var maskH = 0
    private var lastInferenceTime = 0L

    private var picture: Bitmap? = null
    private var movie: MediaMetadataRetriever? = null
    private var movieFrame: Bitmap? = null
    private var lastMovieDecodeMs = 0L
    private var uri: Uri? = null
    private var duration = 0L
    private var started = 0L

    private fun baseOptions(asset: String, gpu: Boolean): BaseOptions {
        val builder = BaseOptions.builder().setModelAssetPath("vision/$asset")
        if (gpu) builder.setDelegate(Delegate.GPU)
        return builder.build()
    }

    private fun createFaceLandmarker(): FaceLandmarker = runCatching {
        FaceLandmarker.createFromOptions(
            context,
            FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(baseOptions("face_landmarker.task", gpu = true))
                .setRunningMode(RunningMode.VIDEO)
                .build(),
        )
    }.getOrElse {
        Log.w("CameraStudio", "FaceLandmarker GPU unavailable, falling back to CPU", it)
        FaceLandmarker.createFromOptions(
            context,
            FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(baseOptions("face_landmarker.task", gpu = false))
                .setRunningMode(RunningMode.VIDEO)
                .build(),
        )
    }

    private fun createImageSegmenter(): ImageSegmenter = runCatching {
        ImageSegmenter.createFromOptions(
            context,
            ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(baseOptions("selfie_segmenter.tflite", gpu = true))
                .setRunningMode(RunningMode.VIDEO)
                .setOutputConfidenceMasks(true)
                .setOutputCategoryMask(false)
                .build(),
        )
    }.getOrElse {
        Log.w("CameraStudio", "ImageSegmenter GPU unavailable, falling back to CPU", it)
        ImageSegmenter.createFromOptions(
            context,
            ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(baseOptions("selfie_segmenter.tflite", gpu = false))
                .setRunningMode(RunningMode.VIDEO)
                .setOutputConfidenceMasks(true)
                .setOutputCategoryMask(false)
                .build(),
        )
    }

    private fun backdrop(value: Uri, now: Long): Bitmap? {
        if (value != uri) {
            runCatching { movie?.release() }
            movie = null
            movieFrame = null
            picture = null
            lastMovieDecodeMs = 0L
            val resolver = context.contentResolver
            if (resolver.getType(value)?.startsWith("video/") == true) {
                val reader = MediaMetadataRetriever()
                movie = reader
                reader.setDataSource(context, value)
                duration = (reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 1L).coerceAtLeast(1L)
                started = now
            } else {
                picture = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, value)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetSampleSize(max(1, max(info.size.width, info.size.height) / 1080))
                }
            }
            uri = value
        }
        picture?.let { return it }
        val reader = movie ?: return null
        // Decode video backdrop at ~15 fps using fast sync frames so Replace never stalls the camera.
        if (movieFrame == null || now - lastMovieDecodeMs >= 66L) {
            val timeUs = ((now - started) % duration) * 1000L
            val next = reader.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 720, 720)
                ?: reader.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_PREVIOUS_SYNC, 720, 720)
            if (next != null) {
                movieFrame = next
                lastMovieDecodeMs = now
            }
        }
        return movieFrame
    }

    private fun scheduleInference(frame: Bitmap, needFace: Boolean, needPerson: Boolean) {
        if (closed.get() || inferenceError.get() != null || (!needFace && !needPerson)) return
        if (!inferenceBusy.compareAndSet(false, true)) return
        val w = frame.width
        val h = frame.height
        val scale = min(1f, 320f / max(w, h))
        val sample = Bitmap.createScaledBitmap(
            frame,
            (w * scale).roundToInt().coerceAtLeast(1),
            (h * scale).roundToInt().coerceAtLeast(1),
            true,
        )
        try {
            inferenceExecutor.execute {
                var image: MPImage? = null
                try {
                    if (closed.get()) return@execute
                    image = BitmapImageBuilder(sample).build()
                    val now = max(lastInferenceTime + 1L, SystemClock.uptimeMillis())
                    lastInferenceTime = now
                    if (needFace) {
                        latestLandmarks.set(face.detectForVideo(image, now).faceLandmarks().firstOrNull())
                    }
                    if (needPerson) {
                        val result = person.segmentForVideo(image, now)
                        val masks = result.confidenceMasks().orElse(null)
                        if (!masks.isNullOrEmpty()) {
                            try {
                                val matte = masks.first()
                                val mw = matte.width
                                val mh = matte.height
                                val count = mw * mh
                                val scores = ByteBufferExtractor.extract(matte)
                                    .order(ByteOrder.nativeOrder())
                                    .asFloatBuffer()
                                if (maskW != mw || maskH != mh) {
                                    maskW = mw
                                    maskH = mh
                                    smoothScores = FloatArray(count) { scores.get(it) }
                                    segBuffers[0] = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder())
                                    segBuffers[1] = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder())
                                } else {
                                    // Adaptive temporal EMA: steady on edges, responsive on fast motion
                                    for (i in 0 until count) {
                                        val cur = scores.get(i)
                                        val prev = smoothScores[i]
                                        val alpha = if (abs(cur - prev) > 0.35f) 0.78f else 0.56f
                                        smoothScores[i] = prev + (cur - prev) * alpha
                                    }
                                }
                                segBufIdx = (segBufIdx + 1) and 1
                                val dst = segBuffers[segBufIdx]!!
                                synchronized(dst) {
                                    dst.rewind()
                                    // Store raw EMA confidence in alpha byte; GPU MATTE_FRAG performs joint-bilateral refinement
                                    for (i in 0 until count) {
                                        val a = (smoothScores[i].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                                        dst.put(0)
                                        dst.put(0)
                                        dst.put(0)
                                        dst.put(a)
                                    }
                                    dst.rewind()
                                }
                                latestSegMask.set(
                                    CameraGlRenderer.SegMaskFrame(
                                        buffer = dst,
                                        width = mw,
                                        height = mh,
                                        generation = maskGen.incrementAndGet(),
                                    ),
                                )
                            } finally {
                                masks.forEach { it.close() }
                            }
                        }
                    }
                } catch (error: Throwable) {
                    Log.e("CameraStudio", "Async camera inference failed", error)
                    if (!closed.get()) {
                        inferenceError.compareAndSet(null, error)
                    }
                } finally {
                    image?.close()
                    if (sample !== frame) sample.recycle()
                    inferenceBusy.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            if (sample !== frame) sample.recycle()
            inferenceBusy.set(false)
        }
    }

    /** Minimal safe fallback only used if EGL/OpenGL ES 3.0 is unavailable on an unsupported device. */
    private fun renderFallback(frame: Bitmap, fx: CameraSettings): Bitmap {
        val w = frame.width
        val h = frame.height
        val dest = fallbackBmp?.takeIf { !it.isRecycled && it.width == w && it.height == h }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                fallbackBmp = it
            }
        val canvas = Canvas(dest)
        val m = ColorMatrix()
        if (fx.look == CameraLook.MoodyNoir) {
            m.setSaturation(1f - fx.strength)
        }
        if (fx.light > 0.001f) {
            val gain = 1f + fx.light * 0.18f
            val lift = fx.light * 16f
            m.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        gain, 0f, 0f, 0f, lift,
                        0f, gain, 0f, 0f, lift,
                        0f, 0f, gain, 0f, lift,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                ),
            )
        }
        fallbackPaint.colorFilter = ColorMatrixColorFilter(m)
        canvas.drawBitmap(frame, 0f, 0f, fallbackPaint)
        fallbackPaint.colorFilter = null
        return dest
    }

    fun render(
        frame: Bitmap,
        fx: CameraSettings,
        depthLayer: CameraGlRenderer.DepthLayerSpec? = null,
    ): Bitmap {
        inferenceError.get()?.let { throw it }
        val now = SystemClock.uptimeMillis()
        val needScene = fx.scene != CameraScene.None || depthLayer != null
        val needFace = fx.beauty > 0f

        if (needFace || needScene) {
            scheduleInference(frame, needFace, needScene)
        }

        val bg = if (fx.scene == CameraScene.Replace && fx.media != null) {
            backdrop(fx.media, now)
        } else {
            null
        }

        if (glRenderer.available) {
            val rendered = glRenderer.render(
                frame = frame,
                fx = fx,
                landmarks = if (needFace) latestLandmarks.get() else null,
                segMask = if (needScene) latestSegMask.get() else null,
                backdrop = bg,
                depthLayer = depthLayer,
            )
            if (rendered != null) return rendered
        }
        return renderFallback(frame, fx)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            inferenceExecutor.execute {
                if (faceDelegate.isInitialized()) runCatching { face.close() }
                if (personDelegate.isInitialized()) runCatching { person.close() }
            }
        }
        inferenceExecutor.shutdown()
        glRenderer.close()
        runCatching { movie?.release() }
        movie = null
        movieFrame = null
        fallbackBmp = null
    }
}
