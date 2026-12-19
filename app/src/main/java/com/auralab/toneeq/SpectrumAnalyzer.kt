package com.auralab.toneeq

import android.media.audiofx.Visualizer
import android.os.SystemClock
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt

internal val spectrumFrequenciesHz = List(64) { index ->
    (20.0 * exp(kotlin.math.ln(1_000.0) * index / 63.0)).roundToInt()
}

internal class SpectrumAnalyzer(
    private val onSpectrum: (FloatArray) -> Unit,
    private val onStatus: (String) -> Unit
) {
    @Volatile
    private var visualizer: Visualizer? = null
    @Volatile
    private var acceptingFrames = false
    private val smoothedDb = FloatArray(spectrumFrequenciesHz.size) { FLOOR_DB }
    private var lastCaptureTimeMs = 0L

    @Synchronized
    fun start(audioSessionId: Int = 0): Boolean {
        if (visualizer != null) return true

        var candidate: Visualizer? = null
        return try {
            val capture = Visualizer(audioSessionId)
            candidate = capture
            capture.captureSize = Visualizer.getCaptureSizeRange()[1]
            capture.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        visualizer: Visualizer?,
                        waveform: ByteArray?,
                        samplingRate: Int
                    ) = Unit

                    override fun onFftDataCapture(
                        visualizer: Visualizer?,
                        fft: ByteArray?,
                        samplingRate: Int
                    ) {
                        if (fft == null || samplingRate <= 0 || fft.size < 4) return
                        processFft(fft, samplingRate / 1_000.0)
                    }
                },
                Visualizer.getMaxCaptureRate(),
                false,
                true
            )
            acceptingFrames = true
            capture.enabled = true
            visualizer = capture
            onStatus("LIVE AUDIO SPECTRUM")
            true
        } catch (error: SecurityException) {
            acceptingFrames = false
            candidate?.release()
            onStatus("AUDIO VISUALIZER PERMISSION DENIED")
            false
        } catch (error: RuntimeException) {
            acceptingFrames = false
            candidate?.release()
            onStatus("VISUALIZER NOT SUPPORTED BY DEVICE")
            false
        }
    }

    @Synchronized
    fun stop() {
        val current = visualizer ?: return
        visualizer = null
        acceptingFrames = false
        try {
            current.enabled = false
        } finally {
            current.release()
        }
        synchronized(this) {
            smoothedDb.fill(FLOOR_DB)
            lastCaptureTimeMs = 0L
        }
        onSpectrum(FloatArray(spectrumFrequenciesHz.size))
    }

    @Synchronized
    private fun processFft(fft: ByteArray, sampleRateHz: Double) {
        if (!acceptingFrames) return
        // Visualizer provides an FFT, not raw samples, so a Hann window cannot be applied here.
        val captureSize = fft.size
        val lastUsableBin = (captureSize / 2 - 1).coerceAtLeast(1)
        val binWidthHz = sampleRateHz / captureSize
        val targetLevels = FloatArray(spectrumFrequenciesHz.size)

        spectrumFrequenciesHz.forEachIndexed { index, frequency ->
            val lowerHz = if (index == 0) 20.0 else {
                kotlin.math.sqrt(spectrumFrequenciesHz[index - 1] * frequency.toDouble())
            }
            val upperHz = if (index == spectrumFrequenciesHz.lastIndex) 20_000.0 else {
                kotlin.math.sqrt(frequency * spectrumFrequenciesHz[index + 1].toDouble())
            }
            val firstBin = (lowerHz / binWidthHz).roundToInt().coerceIn(1, lastUsableBin)
            val lastBin = (upperHz / binWidthHz).roundToInt().coerceIn(firstBin, lastUsableBin)
            var magnitudeSum = 0.0
            var binCount = 0
            for (bin in firstBin..lastBin) {
                val real = fft[bin * 2].toInt().toDouble()
                val imaginary = fft[bin * 2 + 1].toInt().toDouble()
                magnitudeSum += hypot(real, imaginary)
                binCount++
            }

            val magnitude = if (binCount == 0) 0.0 else magnitudeSum / binCount
            val db = if (magnitude > 0.0) {
                (20.0 * log10(magnitude / 128.0)).toFloat().coerceIn(FLOOR_DB, CEILING_DB)
            } else {
                FLOOR_DB
            }
            targetLevels[index] = db
        }

        val now = SystemClock.elapsedRealtime()
        val deltaSeconds = if (lastCaptureTimeMs == 0L) {
            1.0 / 60.0
        } else {
            ((now - lastCaptureTimeMs) / 1_000.0).coerceIn(0.0, 0.1)
        }
        lastCaptureTimeMs = now

        val levels = FloatArray(smoothedDb.size)
        for (index in smoothedDb.indices) {
            val target = targetLevels[index]
            val timeConstant = if (target > smoothedDb[index]) ATTACK_SECONDS else RELEASE_SECONDS
            val coefficient = exp(-deltaSeconds / timeConstant).toFloat()
            smoothedDb[index] = target + coefficient * (smoothedDb[index] - target)
            levels[index] = ((smoothedDb[index] - FLOOR_DB) / (CEILING_DB - FLOOR_DB))
                .coerceIn(0f, 1f)
        }
        onSpectrum(levels)
    }

    private companion object {
        const val FLOOR_DB = -72f
        const val CEILING_DB = 0f
        const val ATTACK_SECONDS = 0.035
        const val RELEASE_SECONDS = 0.24
    }
}
