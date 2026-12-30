package com.singcomfy.app.recorder

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Lightweight radix-2 Cooley-Tukey FFT spectrum analyzer with Hann window,
 * log-spaced 28-band mapping (bass -> vocal -> treble), fast-attack / slow-release
 * ballistics, peak-hold caps, and bass energy pulse metric.
 */
class SpectrumAnalyzer(
    sampleRate: Int = 48000,
    val fftSize: Int = 1024,
    val bandCount: Int = 28,
) {
    private val hann = FloatArray(fftSize) { i ->
        (0.5 * (1.0 - cos((2.0 * PI * i) / (fftSize - 1)))).toFloat()
    }
    private val re = FloatArray(fftSize)
    private val im = FloatArray(fftSize)
    private val edges = buildLogEdges(fftSize, sampleRate, bandCount)
    private val rawBands = FloatArray(bandCount)
    private val holdSec = FloatArray(bandCount)

    val bins = FloatArray(bandCount)
    val peaks = FloatArray(bandCount)
    @Volatile var bass: Float = 0f
        private set

    fun reset() {
        bins.fill(0f)
        peaks.fill(0f)
        holdSec.fill(0f)
        bass = 0f
    }

    /** Processes a ring-buffered or contiguous mono float window of up to fftSize samples. */
    fun analyze(window: FloatArray, offset: Int, length: Int, dtSec: Float) {
        val copyCount = min(fftSize, length)
        val pad = fftSize - copyCount
        for (i in 0 until pad) {
            re[i] = 0f
            im[i] = 0f
        }
        for (i in 0 until copyCount) {
            val idx = i + pad
            re[idx] = window[offset + i] * hann[idx]
            im[idx] = 0f
        }
        runFftAndUpdate(dtSec)
    }

    /** Processes a mono ring buffer ending at writePos (exclusive). */
    fun analyzeRing(ring: FloatArray, writePos: Int, dtSec: Float) {
        val mask = ring.size
        for (i in 0 until fftSize) {
            val srcIdx = (writePos - fftSize + i + mask) % mask
            re[i] = ring[srcIdx] * hann[i]
            im[i] = 0f
        }
        runFftAndUpdate(dtSec)
    }

    private fun runFftAndUpdate(dtSec: Float) {
        fftInPlace(re, im)
        val norm = 2f / fftSize
        val minDb = -66f
        val dbRange = 62f

        for (b in 0 until bandCount) {
            val s = edges[b]
            val e = max(s + 1, edges[b + 1])
            var peakMag = 0f
            var sumMag = 0f
            for (i in s until e) {
                val mag = hypot(re[i], im[i]) * norm
                if (mag > peakMag) peakMag = mag
                sumMag += mag
            }
            val blend = peakMag * 0.65f + (sumMag / (e - s)) * 0.35f
            val db = 20f * log10(max(1e-6f, blend))
            val normalized = ((db - minDb) / dbRange).coerceIn(0f, 1f)
            val tilt = 1f + (b.toFloat() / max(1, bandCount - 1)) * 0.25f
            rawBands[b] = (normalized * tilt).coerceIn(0f, 1f)
        }

        val dt = dtSec.coerceIn(0.004f, 0.1f)
        val attack = (1.0 - exp(-dt * 28.0)).toFloat()
        val release = (1.0 - exp(-dt * 5.8)).toFloat()
        val peakFall = dt * 0.42f

        var bassSum = 0f
        val bassCount = min(5, bandCount)
        for (i in 0 until bandCount) {
            val target = rawBands[i]
            val cur = bins[i]
            val next = if (target > cur) cur + (target - cur) * attack else cur + (target - cur) * release
            bins[i] = next

            if (next >= peaks[i]) {
                peaks[i] = next
                holdSec[i] = 0.24f
            } else if (holdSec[i] > 0f) {
                holdSec[i] = max(0f, holdSec[i] - dt)
            } else {
                peaks[i] = max(next, peaks[i] - peakFall)
            }
            if (i < bassCount) bassSum += next
        }
        val rawBass = if (bassCount > 0) bassSum / bassCount else 0f
        val bassAlpha = (1.0 - exp(-dt * if (rawBass > bass) 20.0 else 6.0)).toFloat()
        bass += (rawBass - bass) * bassAlpha
    }

    companion object {
        private fun buildLogEdges(
            fftSize: Int,
            sampleRate: Int,
            bandCount: Int,
            minHz: Float = 45f,
            maxHz: Float = 14000f,
        ): IntArray {
            val half = fftSize shr 1
            val safeMax = min(maxHz, sampleRate * 0.46f)
            val safeMin = min(minHz, safeMax * 0.5f)
            val ratio = (safeMax / safeMin).toDouble()
            val binHz = sampleRate.toFloat() / fftSize
            val edges = IntArray(bandCount + 1)
            for (b in 0..bandCount) {
                val f = safeMin * ratio.pow(b.toDouble() / bandCount).toFloat()
                edges[b] = (f / binHz).roundToInt().coerceIn(1, half - 1)
            }
            for (b in 1..bandCount) {
                if (edges[b] <= edges[b - 1]) {
                    edges[b] = min(half - 1, edges[b - 1] + 1)
                }
            }
            return edges
        }

        private fun fftInPlace(re: FloatArray, im: FloatArray) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while ((j and bit) != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= n) {
                val half = len shr 1
                val ang = -2.0 * PI / len
                val wCos = cos(ang).toFloat()
                val wSin = sin(ang).toFloat()
                var i = 0
                while (i < n) {
                    var wr = 1f
                    var wi = 0f
                    for (k in 0 until half) {
                        val idx1 = i + k
                        val idx2 = idx1 + half
                        val tr = wr * re[idx2] - wi * im[idx2]
                        val ti = wr * im[idx2] + wi * re[idx2]
                        re[idx2] = re[idx1] - tr
                        im[idx2] = im[idx1] - ti
                        re[idx1] += tr
                        im[idx1] += ti
                        val nextWr = wr * wCos - wi * wSin
                        wi = wr * wSin + wi * wCos
                        wr = nextWr
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }
}
