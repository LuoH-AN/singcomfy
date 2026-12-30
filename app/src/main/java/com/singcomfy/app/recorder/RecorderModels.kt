package com.singcomfy.app.recorder

import android.net.Uri
import java.io.File

enum class RecorderSource { WEB, LIBRARY }

enum class RecorderLayout(val label: String) {
    SPLIT("Split"),
    FLOATING_CARD("Card"),
    CORNER_PIP("PiP"),
    CAMERA("Selfie"),
    DEPTH_LAYER("Depth"),
    VISUALIZER("Audio"),
    VINYL_CARD("Vinyl"),
}

enum class PipCorner(val label: String) {
    BOTTOM_RIGHT("Bottom right"),
    BOTTOM_LEFT("Bottom left"),
    TOP_RIGHT("Top right"),
    TOP_LEFT("Top left"),
}

enum class ExportAspect(val label: String, val width: Int, val height: Int) {
    PORTRAIT_9_16("9:16", 720, 1280),
    PORTRAIT_4_5("4:5", 720, 900),
    SQUARE_1_1("1:1", 720, 720),
    LANDSCAPE_16_9("16:9", 1280, 720),
}

enum class VisualizerPalette(val label: String) {
    NEON("Neon"),
    CYAN("Cyan"),
    GOLD("Gold"),
    SUNSET("Sunset"),
    MONO("Mono"),
}

enum class ListeningMode(val label: String) {
    HEADPHONES("Headphones"),
    SPEAKERS("Speakers"),
}

enum class BackdropMediaType { NONE, IMAGE, VIDEO }

enum class VisualizerStyle(val label: String) {
    BARS("Neon Bars"),
    MIRROR("Mirror Spectrum"),
    CIRCLE("Radial Halo"),
    WAVE("Ribbon Wave"),
    ORB("Pulse Orb"),
    DOTS("LED Matrix"),
    DNA("Dual Helix"),
    PEAKS("Mountain Peaks"),
    RING("Neon Ring"),
    FIREFLIES("Starfield Pulse"),
    BLOCKS("Retro Equalizer"),
    HORIZON("Synthwave Horizon"),
    OFF("Off (None)"),
}

data class MixSettings(
    val vocalVolume: Float = 1.0f,
    val musicVolume: Float = 0.85f,
    val syncOffsetMs: Int = 0,
    val audioOffsetMs: Int = 0,
    val roomMode: Boolean = false,
    val warmth: Float = 10f,
    val clarity: Float = 18f,
    val highpass: Float = 75f,
    val hum: Float = 0f,
    val compression: Float = 20f,
    val leveling: Float = 0f,
    val reverb: Float = 9f,
    val delay: Float = 0f,
    val ducking: Float = 0f,
    val bass: Float = 0f,
    val output: Float = 1f,
    val curves: MixCurves? = null,
)

data class MixCurves(val voice: FloatArray, val duck: FloatArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MixCurves) return false
        return voice.contentEquals(other.voice) && duck.contentEquals(other.duck)
    }

    override fun hashCode(): Int = 31 * voice.contentHashCode() + duck.contentHashCode()
}

enum class VocalStyle { Natural, Warm, Pop, Concert, Raw;
    fun preset(mode: ListeningMode): MixSettings {
        val room = mode == ListeningMode.SPEAKERS
        val base = MixSettings(roomMode = room, musicVolume = if (room) 0f else if (this == Raw) 1f else .82f)
        val result = when (this) {
            Natural -> base
            Warm -> base.copy(warmth = 45f, clarity = 12f, reverb = 15f, compression = 26f)
            Pop -> base.copy(warmth = 12f, clarity = 29f, reverb = 13f, delay = 3f, compression = 30f)
            Concert -> base.copy(warmth = 18f, clarity = 23f, reverb = 26f, delay = 7f, compression = 25f)
            Raw -> base.copy(warmth = 0f, clarity = 0f, reverb = 0f, compression = 0f, highpass = 0f)
        }
        return if (room) result.copy(reverb = 0f, delay = 0f) else result
    }
}

data class AudioOutputConfig(
    val visualizerStyle: VisualizerStyle = VisualizerStyle.BARS,
    val visualizerPalette: VisualizerPalette = VisualizerPalette.NEON,
    val aspect: ExportAspect = ExportAspect.PORTRAIT_9_16,
    val pipCorner: PipCorner = PipCorner.BOTTOM_RIGHT,
    val showWatermark: Boolean = true,
    val showTitle: Boolean = false,
    val songTitle: String = "",
    val backdropUri: Uri? = null,
    val backdropType: BackdropMediaType = BackdropMediaType.NONE,
)

data class RecordedTake(
    val setup: CaptureSetup? = null,
    val style: VocalStyle = VocalStyle.Natural,
    val checkedGain: Float? = null,
    val splitVideoFile: File?,
    val cameraVideoFile: File?,
    val karaokeVideoFile: File? = null,
    val depthVideoFile: File? = null,
    val vocalPcmFile: File?,
    val vocalSampleRate: Int,
    val backingPcmFile: File?,
    val backingSampleRate: Int,
    val backingChannels: Int,
    val durationMs: Long,
    val listeningMode: ListeningMode,
    val songTitle: String,
    val showWatermark: Boolean = true,
    val preferCameraLayout: Boolean = false,
    val initialLayout: RecorderLayout? = null,
    val initialVisualizerStyle: VisualizerStyle = VisualizerStyle.BARS,
    val initialPalette: VisualizerPalette = VisualizerPalette.NEON,
    val initialPipCorner: PipCorner = PipCorner.BOTTOM_RIGHT,
    val initialAspect: ExportAspect = ExportAspect.PORTRAIT_9_16,
) {
    val hasSplitVideo: Boolean
        get() = splitVideoFile != null && splitVideoFile.exists() && splitVideoFile.length() > 0L

    val hasCameraVideo: Boolean
        get() = cameraVideoFile != null && cameraVideoFile.exists() && cameraVideoFile.length() > 0L

    val hasKaraokeVideo: Boolean
        get() = karaokeVideoFile != null && karaokeVideoFile.exists() && karaokeVideoFile.length() > 0L

    val hasDepthVideo: Boolean
        get() = depthVideoFile != null && depthVideoFile.exists() && depthVideoFile.length() > 0L

    val defaultOutputLayout: RecorderLayout
        get() = when {
            initialLayout != null -> initialLayout
            preferCameraLayout && hasCameraVideo -> RecorderLayout.CAMERA
            hasSplitVideo -> RecorderLayout.SPLIT
            hasCameraVideo -> RecorderLayout.CAMERA
            else -> RecorderLayout.VISUALIZER
        }

    fun cleanupTempFiles() {
        runCatching { splitVideoFile?.delete() }
        runCatching { cameraVideoFile?.delete() }
        runCatching { karaokeVideoFile?.delete() }
        runCatching { depthVideoFile?.delete() }
        runCatching { vocalPcmFile?.delete() }
        runCatching { backingPcmFile?.delete() }
    }
}
