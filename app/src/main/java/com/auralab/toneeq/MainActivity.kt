package com.auralab.toneeq

import android.app.Activity
import android.app.AlertDialog
import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.media.audiofx.Equalizer
import android.media.audiofx.Visualizer
import kotlin.math.exp
import kotlin.math.ln

private val standardFrequencies = listOf(
    25, 40, 63, 100, 160, 250, 400, 630, 1_000,
    1_600, 2_500, 4_000, 6_300, 10_000, 16_000
)

class MainActivity : Activity() {
    private lateinit var engine: GlobalEqEngine
    private lateinit var eqView: EqualizerView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        engine = GlobalEqEngine(applicationContext)
        engine.initialize()
        eqView = EqualizerView(this, engine, object : EqualizerView.Actions {
            override fun showPresets() = showPresetDialog()
            override fun showHelp() = showHelpDialog()
            override fun showStatus() = showStatusDialog()
        })
        setContentView(eqView)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            eqView.startVisualizer()
        } else {
            explainAudioPermission()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::eqView.isInitialized &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            eqView.startVisualizer()
        }
    }

    override fun onPause() {
        if (::eqView.isInitialized) eqView.stopVisualizer()
        super.onPause()
    }

    @Deprecated("Deprecated in Android")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_AUDIO_PERMISSION) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                eqView.startVisualizer()
            } else {
                eqView.setVisualizerPermissionDenied()
            }
        }
    }

    override fun onDestroy() {
        if (::eqView.isInitialized) eqView.stopVisualizer()
        if (::engine.isInitialized) engine.release()
        super.onDestroy()
    }

    private fun showPresetDialog() {
        val options = arrayOf("Flat", "Bass", "Vocal", "Bright")
        AlertDialog.Builder(this)
            .setTitle("Preset")
            .setItems(options) { _, which -> engine.applyPreset(options[which]) }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showHelpDialog() {
        AlertDialog.Builder(this)
            .setTitle("Tentang Tone EQ")
            .setMessage(
                "EQ 15-band mengatur respons output menggunakan band yang tersedia dari perangkat. " +
                    "Kontrol subwoofer menambah atau mengurangi frekuensi rendah 20–200 Hz. " +
                    "Sentuh sebuah titik lalu geser vertikal untuk mengubah gain. " +
                    "Visualizer membutuhkan izin audio untuk membaca spektrum output yang sedang diputar. " +
                    "Jumlah band hardware tetap bergantung pada perangkat dan firmware."
            )
            .setPositiveButton("Mengerti", null)
            .show()
    }

    private fun showStatusDialog() {
        AlertDialog.Builder(this)
            .setTitle("Status audio")
            .setMessage(engine.status)
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun explainAudioPermission() {
        AlertDialog.Builder(this)
            .setTitle("Visualizer audio")
            .setMessage(
                "Izin audio diperlukan untuk menampilkan spektrum output yang sedang diputar. " +
                    "Audio tidak direkam atau disimpan."
            )
            .setPositiveButton("Lanjutkan") { _, _ ->
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO_PERMISSION)
            }
            .setNegativeButton("Nanti") { _, _ ->
                eqView.setVisualizerPermissionDenied()
            }
            .show()
    }

    companion object {
        private const val REQUEST_AUDIO_PERMISSION = 1001
    }
}

private class GlobalEqEngine(context: android.content.Context) {
    private data class EqSnapshot(val gainsDb: List<Int>, val subwooferDb: Int)

    private val preferences = context.getSharedPreferences("tone_eq", android.content.Context.MODE_PRIVATE)
    private var effect: Equalizer? = null
    private var deviceFrequenciesHz: List<Int> = emptyList()
    private var history = mutableListOf<EqSnapshot>()
    private var historyIndex = -1
    private var editStart: EqSnapshot? = null
    private var aSnapshot: EqSnapshot? = null
    private var bSnapshot: EqSnapshot? = null

    var frequenciesHz: List<Int> = standardFrequencies
        private set
    var gainsDb: MutableList<Int> = MutableList(15) { 0 }
        private set
    var subwooferDb: Int = 0
        private set
    var deviceBandCount: Int = 0
        private set
    var minDb: Int = -12
        private set
    var maxDb: Int = 12
        private set
    var enabled: Boolean = false
        private set
    var available: Boolean = false
        private set
    var status: String = "Memeriksa dukungan output-mix…"
        private set
    var activeSlot: Char = 'A'
        private set

    fun initialize() {
        try {
            val candidate = Equalizer(0, 0)
            effect = candidate
            val count = candidate.numberOfBands.toInt()
            if (count <= 0) {
                candidate.release()
                effect = null
                status = "Perangkat tidak menyediakan band equalizer output-mix."
                return
            }

            val range = candidate.bandLevelRange
            if (range.size < 2) {
                candidate.release()
                effect = null
                status = "Perangkat melaporkan rentang gain equalizer yang tidak valid."
                return
            }

            deviceFrequenciesHz = (0 until count).map { index ->
                (candidate.getCenterFreq(index.toShort()) / 1_000).coerceAtLeast(20)
            }
            deviceBandCount = count
            minDb = range[0].toInt() / 100
            maxDb = range[1].toInt() / 100
            val saved = preferences.getString("gains", null)
                ?.split(",")
                ?.mapNotNull { it.toIntOrNull() }
            gainsDb = if (saved != null && saved.size == 15) {
                MutableList(15) { index ->
                    (saved.getOrNull(index) ?: 0).coerceIn(minDb, maxDb)
                }
            } else {
                MutableList(15) { index ->
                    val legacy = if (saved != null && saved.size >= 5) {
                        saved.take(5)
                    } else {
                        List(5) { 0 }
                    }
                    interpolateValues(
                        standardFrequencies[index],
                        referenceFrequencies,
                        legacy.map { it.coerceIn(minDb, maxDb) }
                    )
                }
            }
            subwooferDb = preferences.getInt("subwooferDb", 0).coerceIn(minDb, maxDb)
            enabled = preferences.getBoolean("enabled", true)
            available = true
            candidate.enabled = enabled
            applyAll()
            if (available) {
                remember(snapshot())
                status = if (enabled) {
                    "Equalizer output-mix aktif • 15-band interface • perangkat menyediakan ${count} band."
                } else {
                    "Equalizer output-mix tersedia, tetapi sedang di-bypass."
                }
            }
        } catch (error: SecurityException) {
            effect?.release()
            effect = null
            available = false
            enabled = false
            status = "Akses ke equalizer output-mix ditolak oleh perangkat."
        } catch (error: RuntimeException) {
            effect?.release()
            effect = null
            available = false
            enabled = false
            status = "Output-mix tidak didukung perangkat ini: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    fun beginEdit() {
        if (available) editStart = snapshot()
    }

    fun setGain(index: Int, gainDb: Int) {
        if (!available || index !in gainsDb.indices) return
        val bounded = gainDb.coerceIn(minDb, maxDb)
        if (gainsDb[index] == bounded) return
        gainsDb[index] = bounded
        try {
            applyAll()
        } catch (error: RuntimeException) {
            status = "Gagal mengubah band audio: ${error.message ?: error.javaClass.simpleName}"
            available = false
        }
    }

    fun setSubwooferGain(gainDb: Int) {
        if (!available) return
        val bounded = gainDb.coerceIn(minDb, maxDb)
        if (subwooferDb == bounded) return
        subwooferDb = bounded
        try {
            applyAll()
        } catch (error: RuntimeException) {
            status = "Gagal mengubah level subwoofer: ${error.message ?: error.javaClass.simpleName}"
            available = false
        }
    }

    fun endEdit() {
        val before = editStart
        editStart = null
        val current = snapshot()
        if (before != null && before != current) {
            remember(before)
            remember(current)
            save()
        }
    }

    fun setEnabled(value: Boolean) {
        if (!available) return
        try {
            effect?.enabled = value
            enabled = value
            preferences.edit().putBoolean("enabled", value).apply()
            status = if (value) "Equalizer output-mix aktif." else "Equalizer di-bypass."
        } catch (error: RuntimeException) {
            status = "Gagal mengubah status equalizer: ${error.message ?: error.javaClass.simpleName}"
            available = false
        }
    }

    fun toggleSlot() {
        if (!available) return
        if (activeSlot == 'A') {
            aSnapshot = snapshot()
            restore(bSnapshot ?: snapshot())
            activeSlot = 'B'
        } else {
            bSnapshot = snapshot()
            restore(aSnapshot ?: snapshot())
            activeSlot = 'A'
        }
        applyAll()
        save()
    }

    fun undo() = moveHistory(-1)
    fun redo() = moveHistory(1)

    fun applyPreset(name: String) {
        if (!available) return
        beginEdit()
        val reference = when (name) {
            "Bass" -> listOf(7, 7, 6, 5, 4, 3, 2, 1, 0, 0, 0, -1, -1, -2, -2)
            "Vocal" -> listOf(-3, -2, -2, -1, 0, 2, 4, 5, 4, 3, 2, 1, 0, -1, -2)
            "Bright" -> listOf(-3, -3, -2, -2, -1, 0, 1, 2, 3, 4, 5, 5, 4, 3, 2)
            else -> List(15) { 0 }
        }
        frequenciesHz.indices.forEach { index ->
            setGain(index, reference[index])
        }
        setSubwooferGain(if (name == "Bass") 6 else 0)
        endEdit()
    }

    fun responseAt(frequency: Double): Double {
        if (!enabled) return 0.0
        val eqResponse = frequenciesHz.indices.sumOf { index ->
            val center = frequenciesHz[index].toDouble()
            val spacing = when {
                frequenciesHz.size == 1 -> 0.8
                index == 0 -> ln(frequenciesHz[1].toDouble() / center)
                index == frequenciesHz.lastIndex -> ln(center / frequenciesHz[index - 1])
                else -> (ln(center / frequenciesHz[index - 1]) +
                    ln(frequenciesHz[index + 1].toDouble() / center)) / 2.0
            }
            val width = (spacing * 0.58).coerceAtLeast(0.18)
            val distance = ln(frequency / center) / width
            gainsDb[index] * exp(-0.5 * distance * distance)
        }
        return eqResponse + subwooferDb * subwooferWeight(frequency)
    }

    fun release() {
        effect?.release()
        effect = null
    }

    private fun moveHistory(direction: Int) {
        if (!available) return
        val next = historyIndex + direction
        if (next !in history.indices) return
        historyIndex = next
        restore(history[historyIndex])
        applyAll()
        save()
    }

    private fun applyAll() {
        val current = effect ?: return
        try {
            deviceFrequenciesHz.forEachIndexed { index, frequency ->
                val gain = interpolateValues(frequency, frequenciesHz, gainsDb) +
                    subwooferDb * subwooferWeight(frequency.toDouble())
                val level = (gain.coerceIn(minDb.toDouble(), maxDb.toDouble()) * 100)
                    .toInt()
                    .toShort()
                current.setBandLevel(index.toShort(), level)
            }
        } catch (error: RuntimeException) {
            available = false
            enabled = false
            status = "Gagal menerapkan pengaturan output-mix: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    private fun snapshot() = EqSnapshot(gainsDb.toList(), subwooferDb)

    private fun restore(snapshot: EqSnapshot) {
        gainsDb = snapshot.gainsDb.toMutableList()
        subwooferDb = snapshot.subwooferDb
    }

    private fun remember(snapshot: EqSnapshot) {
        if (historyIndex >= 0 && history.getOrNull(historyIndex) == snapshot) return
        while (history.lastIndex > historyIndex) history.removeAt(history.lastIndex)
        history.add(snapshot)
        if (history.size > 30) history.removeAt(0)
        historyIndex = history.lastIndex
    }

    private fun save() {
        preferences.edit()
            .putString("gains", gainsDb.joinToString(","))
            .putInt("subwooferDb", subwooferDb)
            .apply()
    }

    private fun subwooferWeight(frequency: Double): Double = when {
        frequency <= 80.0 -> 1.0
        frequency >= 200.0 -> 0.0
        else -> 1.0 - ln(frequency / 80.0) / ln(200.0 / 80.0)
    }

    companion object {
        private val referenceFrequencies = listOf(60, 250, 1_000, 4_000, 12_000)

        private fun interpolateValues(
            frequency: Int,
            points: List<Int>,
            values: List<Int>
        ): Int {
            if (points.isEmpty() || values.isEmpty()) return 0
            if (frequency <= points.first()) return values.first()
            for (index in 0 until points.lastIndex) {
                if (frequency <= points[index + 1]) {
                    val ratio = ln(frequency.toDouble() / points[index]) /
                        ln(points[index + 1].toDouble() / points[index])
                    val interpolated = values[index] +
                        (values[index + 1] - values[index]) * ratio
                    return interpolated.toInt()
                }
            }
            return values.last()
        }
    }
}

private class EqualizerView(
    context: android.content.Context,
    private val engine: GlobalEqEngine,
    private val actions: Actions
) : View(context) {
    interface Actions {
        fun showPresets()
        fun showHelp()
        fun showStatus()
    }

    private val density = resources.displayMetrics.density
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val rect = android.graphics.RectF()
    private val buttonRects = mutableMapOf<String, android.graphics.RectF>()
    private var graph = android.graphics.RectF()
    private var slider = android.graphics.RectF()
    private var subwooferSlider = android.graphics.RectF()
    private var selected = 0
    private var dragMode = ""
    private var abButton = android.graphics.RectF()
    private var enableButton = android.graphics.RectF()
    private var visualizer: Visualizer? = null
    @Volatile private var visualizerLevels = FloatArray(standardFrequencies.size)
    private var visualizerStatus = "VISUALIZER MENUNGGU IZIN AUDIO"
    private val graphBandFrequencies = listOf(
        25, 40, 63, 100, 160, 250, 400, 630, 1_000, 1_600, 2_500, 4_000, 6_300, 10_000, 16_000
    )
    private val background = context.getColor(R.color.app_background)
    private val panel = context.getColor(R.color.surface)
    private val border = context.getColor(R.color.surface_border)
    private val muted = context.getColor(R.color.text_muted)
    private val cyan = context.getColor(R.color.accent_teal)
    private val accent = context.getColor(R.color.accent_violet)

    init {
        isFocusable = true
        contentDescription = "Tone EQ, equalizer output-mix perangkat"
    }

    fun startVisualizer() {
        if (visualizer != null) return
        var candidate: Visualizer? = null
        try {
            val capture = Visualizer(0)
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
                        if (fft == null || samplingRate <= 0 || fft.isEmpty()) return
                        val fftSize = fft.size
                        val sampleRateHz = samplingRate / 1_000.0
                        val levels = FloatArray(standardFrequencies.size)
                        standardFrequencies.forEachIndexed { index, frequency ->
                            val bin = (frequency * fftSize / sampleRateHz)
                                .toInt()
                                .coerceIn(1, (fftSize / 2 - 1).coerceAtLeast(1))
                            val real = fft.getOrElse(bin * 2) { 0 }.toDouble()
                            val imaginary = fft.getOrElse(bin * 2 + 1) { 0 }.toDouble()
                            val magnitude = kotlin.math.sqrt(real * real + imaginary * imaginary)
                            levels[index] = (magnitude / 48.0).coerceIn(0.0, 1.0).toFloat()
                        }
                        visualizerLevels = levels
                        postInvalidateOnAnimation()
                    }
                },
                Visualizer.getMaxCaptureRate(),
                false,
                true
            )
            capture.enabled = true
            visualizer = capture
            visualizerStatus = "LIVE AUDIO SPECTRUM"
        } catch (_: RuntimeException) {
            candidate?.release()
            visualizer = null
            visualizerStatus = "VISUALIZER TIDAK DIDUKUNG PERANGKAT"
        }
        invalidate()
    }

    fun setVisualizerPermissionDenied() {
        visualizerStatus = "IZIN AUDIO DIBUTUHKAN UNTUK VISUALIZER"
        invalidate()
    }

    fun stopVisualizer() {
        visualizer?.let {
            try {
                it.enabled = false
            } finally {
                it.release()
            }
        }
        visualizer = null
        visualizerLevels = FloatArray(standardFrequencies.size)
    }

    override fun onDetachedFromWindow() {
        stopVisualizer()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        canvas.save()
        canvas.scale(density, density)
        val width = this.width / density
        val height = this.height / density
        paint.shader = android.graphics.LinearGradient(
            0f, 0f, width, height,
            background, 0xFF111A2D.toInt(), android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width, height, paint)
        paint.shader = null
        buttonRects.clear()
        drawHeader(canvas, width)

        val compact = height < 520f
        val graphTop = if (width < 500f) 84f else if (compact) 72f else 84f
        val graphBottom = minOf(
            if (compact) height * 0.57f else height * 0.65f,
            height - 220f
        ).coerceAtLeast(graphTop + 72f)
        graph = android.graphics.RectF(18f, graphTop, width - 18f, graphBottom)
        drawGraph(canvas)
        drawControls(canvas, width, height)
        drawFooter(canvas, width, height)
        canvas.restore()
    }

    private fun drawHeader(canvas: android.graphics.Canvas, width: Float) {
        drawText(canvas, "TONE", 20f, 29f, 15f, cyan, bold = true)
        drawText(canvas, "EQ", 70f, 29f, 15f, accent, bold = true)
        val right = width - 16f
        enableButton = android.graphics.RectF(right - 73f, 12f, right, 40f)
        drawButton(canvas, enableButton, if (engine.enabled) "ON" else "BYPASS",
            if (engine.enabled) cyan else muted, engine.available)
        buttonRects["enable"] = enableButton

        if (width < 500f) {
            var x = 18f
            fun addButton(key: String, label: String, buttonWidth: Float, color: Int, active: Boolean) {
                val area = android.graphics.RectF(x, 46f, x + buttonWidth, 68f)
                drawButton(canvas, area, label, color, active)
                buttonRects[key] = area
                x += buttonWidth + 4f
            }
            addButton("status", "STATUS", 52f, muted, true)
            addButton("help", "?", 26f, muted, true)
            addButton("preset", "PRESET", 52f, accent, engine.available)
            abButton = android.graphics.RectF(x, 46f, x + 44f, 68f)
            drawButton(canvas, abButton, "A/B ${engine.activeSlot}", cyan, engine.available)
            buttonRects["ab"] = abButton
            x += 48f
            addButton("undo", "↶", 28f, muted, engine.available)
            addButton("redo", "↷", 28f, muted, engine.available)
            return
        }

        drawText(canvas, "15-BAND EQ  +  SUBWOOFER", 20f, 49f, 8f, muted, bold = true)
        val statusRect = android.graphics.RectF(right - 73f, 45f, right, 65f)
        drawButton(canvas, statusRect, "STATUS", muted, true)
        buttonRects["status"] = statusRect

        val controlsRight = right - 86f
        val buttonWidth = 34f
        var x = controlsRight
        val help = android.graphics.RectF(x - buttonWidth, 14f, x, 40f)
        drawButton(canvas, help, "?", muted, true)
        buttonRects["help"] = help
        x -= buttonWidth + 6f
        val preset = android.graphics.RectF(x - 58f, 14f, x, 40f)
        drawButton(canvas, preset, "PRESET", accent, engine.available)
        buttonRects["preset"] = preset
        x -= 64f
        abButton = android.graphics.RectF(x - 48f, 14f, x, 40f)
        drawButton(canvas, abButton, "A/B ${engine.activeSlot}", cyan, engine.available)
        x -= 54f
        val undo = android.graphics.RectF(x - 34f, 14f, x, 40f)
        drawButton(canvas, undo, "↶", muted, engine.available)
        buttonRects["undo"] = undo
        x -= 39f
        val redo = android.graphics.RectF(x - 34f, 14f, x, 40f)
        drawButton(canvas, redo, "↷", muted, engine.available)
        buttonRects["redo"] = redo
        buttonRects["help"] = help
        buttonRects["preset"] = preset
        buttonRects["ab"] = abButton
    }

    private fun drawGraph(canvas: android.graphics.Canvas) {
        paint.style = android.graphics.Paint.Style.FILL
        paint.shader = android.graphics.LinearGradient(
            0f, graph.top, 0f, graph.bottom,
            0xFF202B43.toInt(), 0xFF121929.toInt(), android.graphics.Shader.TileMode.CLAMP
        )
        rect.set(graph)
        canvas.drawRoundRect(rect, 16f, 16f, paint)
        paint.shader = null
        paint.style = android.graphics.Paint.Style.STROKE
        paint.color = border
        paint.strokeWidth = 1f
        canvas.drawRoundRect(rect, 16f, 16f, paint)
        paint.style = android.graphics.Paint.Style.FILL

        drawText(canvas, "15-BAND RESPONSE", graph.left + 12f, graph.top - 7f, 8f, cyan, bold = true)
        val deviceLabel = if (engine.available) "DEVICE: ${engine.deviceBandCount} BANDS"
            else "DEVICE: UNAVAILABLE"
        drawText(canvas, deviceLabel,
            graph.right - 12f, graph.top - 7f, 8f,
            if (engine.available) muted else accent, bold = true, alignRight = true)

        val dbRange = 12f
        val labelsDb = listOf(12, 6, 0, -6, -12)
        labelsDb.forEach { db ->
            val y = graphCenterY() - db / dbRange * (graph.height() * 0.44f)
            paint.color = if (db == 0) 0xFF68758D.toInt() else 0xFF29344A.toInt()
            paint.strokeWidth = if (db == 0) 1.2f else 0.7f
            canvas.drawLine(graph.left, y, graph.right, y, paint)
            drawText(canvas, if (db > 0) "+$db" else "$db", graph.left + 5f, y - 3f, 8f, muted)
        }

        val labelsHz = listOf(20, 100, 1_000, 10_000, 20_000)
        labelsHz.forEach { frequency ->
            val x = frequencyX(frequency.toDouble())
            paint.color = 0xFF29344A.toInt()
            paint.strokeWidth = 0.7f
            canvas.drawLine(x, graph.top, x, graph.bottom, paint)
            drawText(canvas, when (frequency) {
                1_000 -> "1k"
                10_000 -> "10k"
                else -> frequency.toString()
            }, x, graph.bottom - 8f, 8f, muted, center = true)
        }

        val visualizerBaseline = graph.bottom - 19f
        val maxVisualizerHeight = (graph.height() * 0.18f).coerceAtMost(38f)
        visualizerLevels.forEachIndexed { index, level ->
            val x = frequencyX(standardFrequencies[index].toDouble())
            val barHeight = (level * maxVisualizerHeight).coerceAtLeast(2f)
            paint.color = 0x8052E0C4.toInt()
            canvas.drawRoundRect(
                x - 3f,
                visualizerBaseline - barHeight,
                x + 3f,
                visualizerBaseline,
                3f,
                3f,
                paint
            )
        }
        drawText(
            canvas,
            visualizerStatus,
            graph.left + 12f,
            graph.bottom - 5f,
            7f,
            if (visualizer != null) cyan else muted,
            bold = true
        )

        graphBandFrequencies.forEachIndexed { index, frequency ->
            val x = frequencyX(frequency.toDouble())
            val gain = engine.responseAt(frequency.toDouble()).coerceIn(-12.0, 12.0).toFloat()
            val y = graphCenterY() - gain / dbRange * (graph.height() * 0.44f)
            val previous = graphBandFrequencies.getOrElse(index - 1) { frequency }
            val next = graphBandFrequencies.getOrElse(index + 1) { frequency }
            val spacing = when (index) {
                0 -> ln(next.toDouble() / frequency)
                graphBandFrequencies.lastIndex -> ln(frequency.toDouble() / previous)
                else -> (ln(frequency.toDouble() / previous) + ln(next.toDouble() / frequency)) / 2.0
            }
            val barWidth = (spacing / ln(1_000.0) * graph.width() * 0.52)
                .toFloat().coerceIn(3.5f, 9f)
            paint.color = when {
                gain > 0.2f -> 0xCC52E0C4.toInt()
                gain < -0.2f -> 0xCCFFBF69.toInt()
                else -> 0x885B6B85.toInt()
            }
            canvas.drawRoundRect(
                x - barWidth / 2f,
                minOf(graphCenterY(), y),
                x + barWidth / 2f,
                maxOf(graphCenterY(), y),
                barWidth / 2f,
                barWidth / 2f,
                paint
            )
        }

        val response = android.graphics.Path()
        val points = 180
        for (step in 0..points) {
            val ratio = step.toFloat() / points
            val frequency = 20.0 * exp(ln(1_000.0) * ratio)
            val x = graph.left + ratio * graph.width()
            val gain = engine.responseAt(frequency).coerceIn(-12.0, 12.0).toFloat()
            val y = graphCenterY() - gain / dbRange * (graph.height() * 0.44f)
            if (step == 0) response.moveTo(x, y) else response.lineTo(x, y)
        }
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = 2.2f
        paint.strokeCap = android.graphics.Paint.Cap.ROUND
        paint.strokeJoin = android.graphics.Paint.Join.ROUND
        paint.color = cyan
        canvas.drawPath(response, paint)
        paint.style = android.graphics.Paint.Style.FILL

        engine.frequenciesHz.forEachIndexed { index, frequency ->
            val x = frequencyX(frequency.toDouble())
            val y = graphCenterY() -
                engine.gainsDb.getOrElse(index) { 0 }.coerceIn(-12, 12) /
                dbRange * (graph.height() * 0.44f)
            paint.color = if (index == selected) accent else cyan
            canvas.drawCircle(x, y, if (index == selected) 8f else 6f, paint)
            paint.color = panel
            canvas.drawCircle(x, y, 3f, paint)
        }

        if (!engine.available) {
            paint.color = 0xB90B1020.toInt()
            canvas.drawRoundRect(graph, 16f, 16f, paint)
            drawText(canvas, "OUTPUT-MIX TIDAK TERSEDIA", graph.centerX(),
                graph.centerY() - 3f, 11f, accent, center = true, bold = true)
            drawText(canvas, "Ketuk STATUS untuk detail perangkat", graph.centerX(),
                graph.centerY() + 16f, 9f, 0xFFDCE5F5.toInt(), center = true)
        }
    }

    private fun drawControls(canvas: android.graphics.Canvas, width: Float, height: Float) {
        val top = graph.bottom + 18f
        val bottom = height - 52f
        rect.set(18f, top, width - 18f, bottom.coerceAtLeast(top + 50f))
        paint.color = panel
        canvas.drawRoundRect(rect, 16f, 16f, paint)
        paint.style = android.graphics.Paint.Style.STROKE
        paint.color = border
        paint.strokeWidth = 1f
        canvas.drawRoundRect(rect, 16f, 16f, paint)
        paint.style = android.graphics.Paint.Style.FILL
        val frequency = engine.frequenciesHz.getOrElse(selected) { 1_000 }
        val gain = engine.gainsDb.getOrElse(selected) { 0 }
        drawText(canvas, "BAND ${selected + 1}", 30f, top + 20f, 9f, muted, bold = true)
        drawText(canvas, formatFrequency(frequency), 30f, top + 42f, 16f, 0xFFF1F5FF.toInt(), bold = true)
        drawText(canvas, "GAIN", width - 102f, top + 20f, 9f, muted, bold = true)
        drawText(canvas, "${if (gain > 0) "+" else ""}${gain} dB",
            width - 30f, top + 42f, 16f, accent, center = false, bold = true, alignRight = true)

        val sliderLeft = 30f + 106f
        val sliderRight = width - 30f - 115f
        val sliderY = top + 36f
        slider = android.graphics.RectF(sliderLeft, top + 12f, sliderRight, top + 53f)
        paint.color = 0xFF34415A.toInt()
        canvas.drawRoundRect(sliderLeft, sliderY - 2f, sliderRight, sliderY + 2f, 4f, 4f, paint)
        paint.color = accent
        canvas.drawLine(sliderLeft, sliderY, sliderX(gain, sliderLeft, sliderRight), sliderY, paint)
        canvas.drawCircle(sliderX(gain, sliderLeft, sliderRight), sliderY, 7f, paint)
        drawText(canvas, "${engine.minDb}", sliderLeft, top + 61f, 8f, muted)
        drawText(canvas, "0", sliderX(0, sliderLeft, sliderRight), top + 61f, 8f, muted, center = true)
        drawText(canvas, "+${engine.maxDb}", sliderRight, top + 61f, 8f, muted, alignRight = true)

        drawText(canvas, "SUBWOOFER  20–200 Hz", 30f, top + 88f, 9f, muted, bold = true)
        drawText(
            canvas,
            "${if (engine.subwooferDb > 0) "+" else ""}${engine.subwooferDb} dB",
            width - 30f,
            top + 88f,
            10f,
            accent,
            bold = true,
            alignRight = true
        )
        val subwooferY = top + 110f
        subwooferSlider = android.graphics.RectF(sliderLeft, top + 91f, sliderRight, top + 132f)
        paint.color = 0xFF34415A.toInt()
        canvas.drawRoundRect(sliderLeft, subwooferY - 2f, sliderRight, subwooferY + 2f, 4f, 4f, paint)
        paint.color = accent
        canvas.drawLine(
            sliderLeft,
            subwooferY,
            sliderX(engine.subwooferDb, sliderLeft, sliderRight),
            subwooferY,
            paint
        )
        canvas.drawCircle(sliderX(engine.subwooferDb, sliderLeft, sliderRight), subwooferY, 7f, paint)
        drawText(canvas, "${engine.minDb}", sliderLeft, top + 132f, 8f, muted)
        drawText(canvas, "0", sliderX(0, sliderLeft, sliderRight), top + 132f, 8f, muted, center = true)
        drawText(canvas, "+${engine.maxDb}", sliderRight, top + 132f, 8f, muted, alignRight = true)
        if (!engine.available) {
            paint.color = 0x660B1020
            canvas.drawRoundRect(rect, 16f, 16f, paint)
        }
    }

    private fun drawFooter(canvas: android.graphics.Canvas, width: Float, height: Float) {
        val text = if (engine.available) {
            if (engine.enabled) "GLOBAL OUTPUT EQ  •  ${engine.frequenciesHz.size} BANDS"
            else "BYPASS  •  GLOBAL OUTPUT"
        } else {
            "EQUALIZER GLOBAL BERGANTUNG PADA FIRMWARE"
        }
        drawText(canvas, text, 20f, height - 20f, 8f,
            if (engine.available) cyan else accent, bold = true)
        drawText(canvas, "PRESET  ·  A/B  ·  UNDO/REDO", width - 20f, height - 20f,
            8f, muted, alignRight = true)
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        val x = event.x / density
        val y = event.y / density
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                val hit = buttonRects.entries.firstOrNull { it.value.contains(x, y) }?.key
                if (hit != null) {
                    dragMode = hit
                    return true
                }
                if (enableButton.contains(x, y)) {
                    dragMode = "enable"
                    return true
                }
                if (graph.contains(x, y) && engine.available) {
                    selected = engine.frequenciesHz.indices.minByOrNull { index ->
                        val nx = frequencyX(engine.frequenciesHz[index].toDouble())
                        val ny = graphCenterY() -
                            engine.gainsDb.getOrElse(index) { 0 }.coerceIn(-12, 12) /
                            12f * (graph.height() * 0.44f)
                        (nx - x) * (nx - x) + (ny - y) * (ny - y)
                    } ?: 0
                    engine.beginEdit()
                    dragMode = "node"
                    updateGainFromY(y)
                    invalidate()
                    return true
                }
                if (slider.contains(x, y) && engine.available) {
                    engine.beginEdit()
                    dragMode = "slider"
                    updateGainFromX(x)
                    return true
                }
                if (subwooferSlider.contains(x, y) && engine.available) {
                    engine.beginEdit()
                    dragMode = "subwoofer"
                    updateSubwooferFromX(x)
                    return true
                }
                return true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                when (dragMode) {
                    "node" -> updateGainFromY(y)
                    "slider" -> updateGainFromX(x)
                    "subwoofer" -> updateSubwooferFromX(x)
                }
                return true
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                when (dragMode) {
                    "undo" -> engine.undo()
                    "redo" -> engine.redo()
                    "ab" -> engine.toggleSlot()
                    "preset" -> actions.showPresets()
                    "help" -> actions.showHelp()
                    "status" -> actions.showStatus()
                    "enable" -> engine.setEnabled(!engine.enabled)
                    "node", "slider", "subwoofer" -> engine.endEdit()
                }
                dragMode = ""
                invalidate()
                return true
            }
        }
        return true
    }

    private fun updateGainFromY(y: Float) {
        val relative = ((graphCenterY() - y) / (graph.height() * 0.44f)).coerceIn(-1f, 1f)
        val gain = if (relative >= 0f) {
            relative * engine.maxDb
        } else {
            -relative * engine.minDb
        }
        engine.setGain(selected, gain.toInt().coerceIn(engine.minDb, engine.maxDb))
        invalidate()
    }

    private fun updateGainFromX(x: Float) {
        val left = slider.left
        val right = slider.right
        if (right <= left) return
        val ratio = ((x - left) / (right - left)).coerceIn(0f, 1f)
        engine.setGain(selected, (engine.minDb + ratio * (engine.maxDb - engine.minDb)).toInt())
        invalidate()
    }

    private fun updateSubwooferFromX(x: Float) {
        val left = subwooferSlider.left
        val right = subwooferSlider.right
        if (right <= left) return
        val ratio = ((x - left) / (right - left)).coerceIn(0f, 1f)
        engine.setSubwooferGain((engine.minDb + ratio * (engine.maxDb - engine.minDb)).toInt())
        invalidate()
    }

    private fun graphCenterY() = graph.top + graph.height() * 0.5f

    private fun frequencyX(frequency: Double): Float {
        val ratio = (ln(frequency.coerceIn(20.0, 20_000.0) / 20.0) / ln(1_000.0)).toFloat()
        return graph.left + ratio * graph.width()
    }

    private fun sliderX(gain: Int, left: Float, right: Float): Float {
        val range = (engine.maxDb - engine.minDb).coerceAtLeast(1)
        return left + ((gain - engine.minDb).toFloat() / range) * (right - left)
    }

    private fun drawButton(
        canvas: android.graphics.Canvas,
        area: android.graphics.RectF,
        label: String,
        color: Int,
        active: Boolean
    ) {
        paint.color = if (active) 0xFF22314A.toInt() else 0xFF171F31.toInt()
        canvas.drawRoundRect(area, 10f, 10f, paint)
        paint.style = android.graphics.Paint.Style.STROKE
        paint.color = border
        paint.strokeWidth = 1f
        canvas.drawRoundRect(area, 10f, 10f, paint)
        paint.style = android.graphics.Paint.Style.FILL
        drawText(canvas, label, area.centerX(), area.centerY() + 3f,
            8f, if (active) color else muted, center = true, bold = true)
    }

    private fun drawText(
        canvas: android.graphics.Canvas,
        text: String,
        x: Float,
        y: Float,
        size: Float,
        color: Int,
        center: Boolean = false,
        bold: Boolean = false,
        alignRight: Boolean = false
    ) {
        paint.color = color
        paint.textSize = size
        paint.typeface = if (bold) android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
            else android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        paint.textAlign = when {
            center -> android.graphics.Paint.Align.CENTER
            alignRight -> android.graphics.Paint.Align.RIGHT
            else -> android.graphics.Paint.Align.LEFT
        }
        canvas.drawText(text, x, y, paint)
    }

    private fun formatFrequency(value: Int): String = when {
        value >= 1_000 -> {
            val khz = value / 1_000.0
            if (khz >= 10) "${khz.toInt()} kHz" else "${"%.1f".format(java.util.Locale.US, khz)} kHz"
        }
        else -> "$value Hz"
    }
}
