package com.auralab.toneeq

import android.app.Activity
import android.app.AlertDialog
import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.media.audiofx.Equalizer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin

internal val standardFrequencies = listOf(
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
            .setTitle("Tentang Rafa EQ")
            .setMessage(
                "EQ 15-band mengatur respons output menggunakan band yang tersedia dari perangkat. " +
                    "Kontrol subwoofer menambah atau mengurangi frekuensi rendah 20–200 Hz. " +
                    "Sentuh sebuah titik lalu geser vertikal untuk mengubah gain. " +
                    "Geser kenop subwoofer secara vertikal atau melingkar; ketuk dua kali untuk reset ke 0 dB. " +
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
    private var subwooferKnobBounds = android.graphics.RectF()
    private var subwooferKnobArc = android.graphics.RectF()
    private var lastSubwooferTapTime = 0L
    private var knobDownX = 0f
    private var knobDownY = 0f
    private var knobStartGain = 0f
    private var knobDragGain = 0f
    private var knobLastAngle = 0f
    private var knobVerticalDrag = false
    private var knobMoved = false
    private var selected = standardFrequencies.indexOf(4_000).coerceAtLeast(0)
    private var dragMode = ""
    private var abButton = android.graphics.RectF()
    private var enableButton = android.graphics.RectF()
    @Volatile private var visualizerLevels = FloatArray(spectrumFrequenciesHz.size)
    @Volatile private var visualizerStatus = "VISUALIZER MENUNGGU IZIN AUDIO"
    private var graphPlot = android.graphics.RectF()
    private val spectrumAnalyzer = SpectrumAnalyzer(
        onSpectrum = { levels ->
            visualizerLevels = levels
            postInvalidateOnAnimation()
        },
        onStatus = { status ->
            visualizerStatus = status
            postInvalidateOnAnimation()
        }
    )
    private val background = context.getColor(R.color.app_background)
    private val border = context.getColor(R.color.surface_border)
    private val muted = context.getColor(R.color.text_muted)
    private val cyan = context.getColor(R.color.accent_teal)
    private val accent = context.getColor(R.color.accent_violet)
    private val amber = context.getColor(R.color.accent_amber)

    init {
        isFocusable = true
        contentDescription = "Rafa EQ, equalizer output-mix perangkat"
    }

    fun startVisualizer() {
        spectrumAnalyzer.start()
    }

    fun setVisualizerPermissionDenied() {
        visualizerStatus = "IZIN AUDIO DIBUTUHKAN UNTUK VISUALIZER"
        invalidate()
    }

    fun stopVisualizer() {
        spectrumAnalyzer.stop()
        visualizerLevels = FloatArray(spectrumFrequenciesHz.size)
        visualizerStatus = "VISUALIZER PAUSED"
        postInvalidateOnAnimation()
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
            background, 0xFF111827.toInt(), android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width, height, paint)
        paint.shader = android.graphics.RadialGradient(
            width * 0.18f,
            height * 0.42f,
            width * 0.9f,
            intArrayOf(0x222DD4BF, 0x000B101B),
            null,
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width, height, paint)
        paint.shader = android.graphics.RadialGradient(
            width * 0.92f,
            height * 0.82f,
            width * 0.78f,
            intArrayOf(0x1EA78BFA, 0x000B101B),
            null,
            android.graphics.Shader.TileMode.CLAMP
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
        graphPlot = android.graphics.RectF(
            graph.left + 28f,
            graph.top + 27f,
            graph.right - 8f,
            graph.bottom - 24f
        )
        drawGraph(canvas)
        drawControls(canvas, width, height)
        drawFooter(canvas, width, height)
        canvas.restore()
    }

    private fun drawHeader(canvas: android.graphics.Canvas, width: Float) {
        drawText(canvas, "RAFA", 20f, 29f, 15f, cyan, bold = true)
        drawText(canvas, "EQ", 72f, 29f, 15f, 0xFFEAF2FF.toInt(), bold = true)
        val right = width - 16f
        enableButton = android.graphics.RectF(right - 73f, 12f, right, 40f)
        drawMasterToggle(canvas, enableButton)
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
        drawGlassCard(canvas, graph, 20f, cyan, accent)

        drawText(canvas, "15-BAND RESPONSE", graph.left + 12f, graph.top - 7f, 8f, cyan, bold = true)
        val deviceLabel = if (engine.available) "DEVICE: ${engine.deviceBandCount} BANDS"
            else "DEVICE: UNAVAILABLE"
        drawText(canvas, deviceLabel,
            graph.right - 12f, graph.top - 7f, 8f,
            if (engine.available) muted else accent, bold = true, alignRight = true)

        val labelsDb = listOf(12f, 6f, 0f, -6f, -12f)
        labelsDb.forEach { db ->
            val y = EqualizerGraphCanvas.gainToY(db, graphPlot)
            paint.color = if (db == 0f) 0x559AAAC2 else 0x1A9AAAC2
            paint.strokeWidth = if (db == 0f) 1.2f else 0.7f
            canvas.drawLine(graphPlot.left, y, graphPlot.right, y, paint)
            val label = when {
                db > 0f -> "+${if (db % 1f == 0f) db.toInt() else db}"
                db < 0f -> if (db % 1f == 0f) db.toInt().toString() else db.toString()
                else -> "0"
            }
            drawText(canvas, label, graph.left + 5f, y - 3f, 8f, muted)
        }

        val labelsHz = listOf(20, 100, 1_000, 10_000, 20_000)
        labelsHz.forEach { frequency ->
            val x = frequencyX(frequency.toDouble())
            paint.color = 0x1A9AAAC2
            paint.strokeWidth = 0.7f
            canvas.drawLine(x, graphPlot.top, x, graphPlot.bottom, paint)
            drawText(canvas, when (frequency) {
                1_000 -> "1k"
                10_000 -> "10k"
                else -> frequency.toString()
            }, x, graph.bottom - 8f, 8f, muted,
                center = frequency != 20_000, alignRight = frequency == 20_000)
        }

        EqualizerGraphCanvas.drawSpectrum(
            canvas,
            graphPlot,
            spectrumFrequenciesHz,
            visualizerLevels,
            paint
        )
        drawText(
            canvas,
            visualizerStatus,
            graph.right - 12f,
            graph.top + 18f,
            7f,
            if (visualizerStatus == "LIVE AUDIO SPECTRUM") cyan else muted,
            bold = true,
            alignRight = true
        )

        standardFrequencies.forEachIndexed { index, frequency ->
            val x = frequencyX(frequency.toDouble())
            val gain = engine.responseAt(frequency.toDouble()).coerceIn(-15.0, 15.0).toFloat()
            val y = EqualizerGraphCanvas.gainToY(gain, graphPlot)
            val previous = standardFrequencies.getOrElse(index - 1) { frequency }
            val next = standardFrequencies.getOrElse(index + 1) { frequency }
            val spacing = when (index) {
                0 -> ln(next.toDouble() / frequency)
                standardFrequencies.lastIndex -> ln(frequency.toDouble() / previous)
                else -> (ln(frequency.toDouble() / previous) + ln(next.toDouble() / frequency)) / 2.0
            }
            val barWidth = (spacing / ln(1_000.0) * graph.width() * 0.52)
                .toFloat().coerceIn(3.5f, 9f)
            val barColor = when {
                gain < -0.2f -> amber
                frequency < 160 -> cyan
                frequency >= 1_000 -> accent
                else -> amber
            }
            paint.color = withAlpha(barColor, if (index == selected) 0xD0 else 0x9A)
            canvas.drawRoundRect(
                x - barWidth / 2f,
                minOf(EqualizerGraphCanvas.gainToY(0f, graphPlot), y),
                x + barWidth / 2f,
                maxOf(EqualizerGraphCanvas.gainToY(0f, graphPlot), y),
                barWidth / 2f,
                barWidth / 2f,
                paint
            )
        }

        val responsePoints = ArrayList<android.graphics.PointF>(181)
        val points = 180
        for (step in 0..points) {
            val ratio = step.toFloat() / points
            val frequency = 20.0 * exp(ln(1_000.0) * ratio)
            val x = graphPlot.left + ratio * graphPlot.width()
            val gain = engine.responseAt(frequency).coerceIn(-15.0, 15.0).toFloat()
            responsePoints += android.graphics.PointF(
                x,
                EqualizerGraphCanvas.gainToY(gain, graphPlot)
            )
        }
        val response = EqualizerGraphCanvas.smoothPath(responsePoints)
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeCap = android.graphics.Paint.Cap.ROUND
        paint.strokeJoin = android.graphics.Paint.Join.ROUND
        paint.shader = android.graphics.LinearGradient(
            graphPlot.left,
            0f,
            graphPlot.right,
            0f,
            intArrayOf(withAlpha(cyan, 0x42), withAlpha(amber, 0x48), withAlpha(accent, 0x55)),
            floatArrayOf(0f, 0.48f, 1f),
            android.graphics.Shader.TileMode.CLAMP
        )
        paint.strokeWidth = 9f
        canvas.drawPath(response, paint)
        paint.shader = android.graphics.LinearGradient(
            graphPlot.left,
            0f,
            graphPlot.right,
            0f,
            intArrayOf(withAlpha(cyan, 0xA0), withAlpha(amber, 0xA8), withAlpha(accent, 0xB0)),
            floatArrayOf(0f, 0.48f, 1f),
            android.graphics.Shader.TileMode.CLAMP
        )
        paint.strokeWidth = 4.2f
        canvas.drawPath(response, paint)
        paint.shader = android.graphics.LinearGradient(
            graphPlot.left,
            0f,
            graphPlot.right,
            0f,
            intArrayOf(cyan, amber, accent),
            floatArrayOf(0f, 0.48f, 1f),
            android.graphics.Shader.TileMode.CLAMP
        )
        paint.strokeWidth = 2.2f
        canvas.drawPath(response, paint)
        paint.shader = null
        paint.style = android.graphics.Paint.Style.FILL

        val pulse = if (visualizerStatus == "LIVE AUDIO SPECTRUM") {
            ((kotlin.math.sin(android.os.SystemClock.uptimeMillis() / 360.0) + 1.0) * 0.5).toFloat()
        } else {
            0.45f
        }
        engine.frequenciesHz.forEachIndexed { index, frequency ->
            val x = frequencyX(frequency.toDouble())
            val gain = engine.responseAt(frequency.toDouble()).coerceIn(-15.0, 15.0).toFloat()
            val y = EqualizerGraphCanvas.gainToY(gain, graphPlot)
            val nodeColor = when {
                index == selected -> accent
                gain < -0.2f -> amber
                frequency < 160 -> cyan
                frequency >= 1_000 -> accent
                else -> amber
            }
            paint.color = withAlpha(nodeColor, 0x33)
            canvas.drawCircle(x, y, 10f, paint)
            if (index == selected) {
                paint.color = withAlpha(accent, (0x20 + pulse * 0x28).toInt())
                canvas.drawCircle(x, y, 17f + pulse * 4f, paint)
                paint.style = android.graphics.Paint.Style.STROKE
                paint.color = withAlpha(accent, 0xB0)
                paint.strokeWidth = 1.5f
                canvas.drawCircle(x, y, 9f + pulse * 2f, paint)
                paint.color = withAlpha(accent, 0x55)
                canvas.drawCircle(x, y, 14f + pulse * 3f, paint)
                paint.style = android.graphics.Paint.Style.FILL
            }
            paint.color = nodeColor
            canvas.drawCircle(x, y, if (index == selected) 6f else 5f, paint)
            paint.color = 0xFFEAF2FF.toInt()
            canvas.drawCircle(x, y, 2f, paint)
        }

        if (engine.available) {
            val selectedFrequency = engine.frequenciesHz.getOrElse(selected) { 1_000 }
            val selectedGain = engine.gainsDb.getOrElse(selected) { 0 }
            val selectedX = frequencyX(selectedFrequency.toDouble())
            val selectedY = EqualizerGraphCanvas.gainToY(
                engine.responseAt(selectedFrequency.toDouble()).coerceIn(-15.0, 15.0).toFloat(),
                graphPlot
            )
            drawBandTooltip(canvas, selectedX, selectedY, selectedFrequency, selectedGain)
        }

        if (!engine.available) {
            paint.color = 0xB20B101B.toInt()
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
        drawGlassCard(canvas, rect, 20f, cyan, accent)
        val frequency = engine.frequenciesHz.getOrElse(selected) { 1_000 }
        val gain = engine.gainsDb.getOrElse(selected) { 0 }
        drawText(canvas, "BAND ${selected + 1}", 30f, top + 20f, 9f, muted, bold = true)
        drawText(canvas, formatFrequency(frequency), 30f, top + 42f, 16f, 0xFFF1F5FF.toInt(), bold = true)
        drawText(canvas, "GAIN", width - 102f, top + 20f, 9f, muted, bold = true)
        drawText(canvas, "${if (gain > 0) "+" else ""}${gain} dB",
            width - 30f, top + 42f, 16f, accent, center = false, bold = true, alignRight = true)

        val sliderLeft = width * 0.36f
        val sliderRight = width * 0.74f
        val sliderY = top + 36f
        slider = android.graphics.RectF(sliderLeft, top + 12f, sliderRight, top + 53f)
        drawGlowSlider(canvas, sliderLeft, sliderRight, sliderY, gain, accent, 0xFFC084FC.toInt())
        drawText(canvas, "${engine.minDb}", sliderLeft, top + 61f, 8f, muted)
        drawText(canvas, "0", sliderX(0, sliderLeft, sliderRight), top + 61f, 8f, muted, center = true)
        drawText(canvas, "+${engine.maxDb}", sliderRight, top + 61f, 8f, muted, alignRight = true)

        val knobCenterX = width * 0.63f
        val knobCenterY = top + 119f
        drawText(canvas, "SUBWOOFER  20–200 Hz", 30f, knobCenterY, 8f, muted, bold = true)
        drawText(
            canvas,
            "${if (engine.subwooferDb > 0) "+" else ""}${engine.subwooferDb} dB",
            width - 30f,
            knobCenterY,
            9f,
            accent,
            bold = true,
            alignRight = true
        )
        drawRotaryKnob(canvas, knobCenterX, knobCenterY, 22f, engine.subwooferDb)
        if (!engine.available) {
            paint.color = 0x660B101B
            canvas.drawRoundRect(rect, 16f, 16f, paint)
        }
    }

    private fun drawFooter(canvas: android.graphics.Canvas, width: Float, height: Float) {
        val footer = android.graphics.RectF(18f, height - 38f, width - 18f, height - 6f)
        drawGlassCard(canvas, footer, 14f, cyan, accent)
        val text = if (engine.available) {
            if (engine.enabled) "GLOBAL OUTPUT EQ  •  ${engine.frequenciesHz.size} BANDS"
            else "BYPASS  •  GLOBAL OUTPUT"
        } else {
            "OUTPUT EQ UNAVAILABLE"
        }
        drawText(canvas, text, 28f, height - 19f, 8f,
            if (engine.available) cyan else accent, bold = true)
        drawText(canvas, "PRESET  ·  A/B  ·  UNDO/REDO", width - 28f, height - 19f,
            8f, muted, alignRight = true)
    }

    private fun drawGlassCard(
        canvas: android.graphics.Canvas,
        area: android.graphics.RectF,
        radius: Float,
        glowStart: Int,
        glowEnd: Int
    ) {
        val previousShader = paint.shader
        val previousStyle = paint.style
        val previousColor = paint.color
        val previousStrokeWidth = paint.strokeWidth

        paint.style = android.graphics.Paint.Style.FILL
        paint.shader = android.graphics.LinearGradient(
            area.left,
            area.top,
            area.right,
            area.bottom,
            intArrayOf(0x19FFFFFF, 0x0FFFFFFF, 0x10182735),
            floatArrayOf(0f, 0.5f, 1f),
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(area, radius, radius, paint)
        paint.shader = android.graphics.RadialGradient(
            area.left + area.width() * 0.18f,
            area.top + area.height() * 0.48f,
            area.width() * 0.9f,
            intArrayOf(withAlpha(glowStart, 0x22), android.graphics.Color.TRANSPARENT),
            null,
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(area, radius, radius, paint)

        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.shader = android.graphics.LinearGradient(
            area.left,
            area.top,
            area.right,
            area.bottom,
            intArrayOf(withAlpha(glowStart, 0x65), withAlpha(glowEnd, 0x48)),
            null,
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(area, radius, radius, paint)

        paint.shader = previousShader
        paint.style = previousStyle
        paint.color = previousColor
        paint.strokeWidth = previousStrokeWidth
    }

    private fun drawMasterToggle(canvas: android.graphics.Canvas, area: android.graphics.RectF) {
        val active = engine.enabled
        val radius = area.height() / 2f
        paint.style = android.graphics.Paint.Style.FILL
        paint.shader = null
        paint.color = if (active) 0x2532D4BF else 0x18FFFFFF
        canvas.drawRoundRect(area, radius, radius, paint)
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = 1.2f
        paint.color = withAlpha(if (active) cyan else muted, if (active) 0xB0 else 0x55)
        canvas.drawRoundRect(area, radius, radius, paint)
        paint.style = android.graphics.Paint.Style.FILL

        val thumbX = if (active) area.right - radius else area.left + radius
        val thumbY = area.centerY()
        val thumbColor = if (active) cyan else muted
        paint.color = withAlpha(thumbColor, if (active) 0x3D else 0x20)
        canvas.drawCircle(thumbX, thumbY, radius * 0.82f, paint)
        paint.color = if (active) cyan else 0xFF66738A.toInt()
        canvas.drawCircle(thumbX, thumbY, radius * 0.52f, paint)
        if (active) {
            paint.color = 0xFFD9FFFA.toInt()
            canvas.drawCircle(thumbX - 2f, thumbY - 2f, radius * 0.19f, paint)
        }
        drawText(
            canvas,
            if (active) "ON" else "OFF",
            if (active) area.left + radius * 0.82f else area.right - radius * 0.82f,
            area.centerY(),
            8f,
            if (active) cyan else muted,
            center = true,
            bold = true
        )
    }

    private fun drawGlowSlider(
        canvas: android.graphics.Canvas,
        left: Float,
        right: Float,
        y: Float,
        value: Int,
        startColor: Int,
        endColor: Int
    ) {
        val knobX = sliderX(value, left, right)
        paint.style = android.graphics.Paint.Style.FILL
        paint.shader = null
        paint.color = 0xAA202A3B.toInt()
        canvas.drawRoundRect(left, y - 3f, right, y + 3f, 4f, 4f, paint)
        paint.color = 0xFF46536A.toInt()
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = 0.8f
        canvas.drawRoundRect(left, y - 3.5f, right, y + 3.5f, 4f, 4f, paint)
        paint.style = android.graphics.Paint.Style.FILL
        if (knobX > left) {
            paint.shader = android.graphics.LinearGradient(
                left,
                y,
                maxOf(knobX, left + 1f),
                y,
                startColor,
                endColor,
                android.graphics.Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(left, y - 2.5f, knobX, y + 2.5f, 4f, 4f, paint)
            paint.shader = null
        }
        paint.color = withAlpha(startColor, 0x42)
        canvas.drawCircle(knobX, y, 12f, paint)
        paint.color = startColor
        canvas.drawCircle(knobX, y, 7f, paint)
        paint.color = 0xFFDDE7FA.toInt()
        canvas.drawCircle(knobX, y, 3f, paint)
    }

    private fun drawRotaryKnob(
        canvas: android.graphics.Canvas,
        centerX: Float,
        centerY: Float,
        radius: Float,
        gainDb: Int
    ) {
        subwooferKnobBounds.set(
            centerX - radius - 12f,
            centerY - radius - 12f,
            centerX + radius + 12f,
            centerY + radius + 12f
        )
        val outerRadius = radius + 2f
        paint.style = android.graphics.Paint.Style.FILL
        paint.shader = android.graphics.RadialGradient(
            centerX - radius * 0.35f,
            centerY - radius * 0.45f,
            outerRadius * 1.65f,
            intArrayOf(0xFF344054.toInt(), 0xFF182234.toInt(), 0xFF090E18.toInt()),
            floatArrayOf(0f, 0.62f, 1f),
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawCircle(centerX, centerY, outerRadius, paint)
        paint.shader = null
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = 0xFF53627A.toInt()
        canvas.drawCircle(centerX, centerY, outerRadius, paint)

        paint.style = android.graphics.Paint.Style.FILL
        paint.shader = android.graphics.RadialGradient(
            centerX - radius * 0.25f,
            centerY - radius * 0.32f,
            radius * 1.4f,
            intArrayOf(0xFF303A4E.toInt(), 0xFF151D2C.toInt(), 0xFF0A101A.toInt()),
            floatArrayOf(0f, 0.58f, 1f),
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawCircle(centerX, centerY, radius - 2f, paint)
        paint.shader = null

        val range = (engine.maxDb - engine.minDb).coerceAtLeast(1)
        val fraction = ((gainDb - engine.minDb).toFloat() / range).coerceIn(0f, 1f)
        val sweep = 270f * fraction
        subwooferKnobArc.set(
            centerX - radius + 1f,
            centerY - radius + 1f,
            centerX + radius - 1f,
            centerY + radius - 1f
        )
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeCap = android.graphics.Paint.Cap.ROUND
        paint.strokeWidth = 3.2f
        paint.color = 0xFF303A4D.toInt()
        canvas.drawArc(subwooferKnobArc, 135f, 270f, false, paint)
        paint.shader = android.graphics.LinearGradient(
            centerX - radius,
            centerY - radius,
            centerX + radius,
            centerY + radius,
            intArrayOf(accent, 0xFFC084FC.toInt(), 0xFFE879F9.toInt()),
            floatArrayOf(0f, 0.52f, 1f),
            android.graphics.Shader.TileMode.CLAMP
        )
        paint.color = withAlpha(accent, 0x45)
        paint.strokeWidth = 7f
        canvas.drawArc(subwooferKnobArc, 135f, sweep, false, paint)
        paint.color = android.graphics.Color.WHITE
        paint.strokeWidth = 3f
        canvas.drawArc(subwooferKnobArc, 135f, sweep, false, paint)
        paint.shader = null

        val tickValues = intArrayOf(engine.minDb, 0, engine.maxDb)
        tickValues.distinct().forEach { tickValue ->
            val tickFraction = ((tickValue - engine.minDb).toFloat() / range).coerceIn(0f, 1f)
            val radians = Math.toRadians(135.0 + tickFraction.toDouble() * 270.0)
            val inner = outerRadius + 2f
            val outer = outerRadius + 6f
            val startX = centerX + cos(radians).toFloat() * inner
            val startY = centerY + sin(radians).toFloat() * inner
            val endX = centerX + cos(radians).toFloat() * outer
            val endY = centerY + sin(radians).toFloat() * outer
            paint.color = withAlpha(if (tickValue == 0) accent else muted, 0xB0)
            paint.strokeWidth = if (tickValue == 0) 1.4f else 1f
            canvas.drawLine(startX, startY, endX, endY, paint)
        }

        val indicatorAngle = Math.toRadians(135.0 + sweep.toDouble())
        val indicatorX = centerX + cos(indicatorAngle).toFloat() * radius * 0.55f
        val indicatorY = centerY + sin(indicatorAngle).toFloat() * radius * 0.55f
        paint.color = accent
        paint.strokeWidth = 1.8f
        canvas.drawLine(centerX, centerY, indicatorX, indicatorY, paint)
        paint.style = android.graphics.Paint.Style.FILL
        paint.color = 0xFFE9D5FF.toInt()
        canvas.drawCircle(indicatorX, indicatorY, 2f, paint)
        paint.color = 0xFF0B111C.toInt()
        canvas.drawCircle(centerX, centerY, 3f, paint)
    }

    private fun drawBandTooltip(
        canvas: android.graphics.Canvas,
        nodeX: Float,
        nodeY: Float,
        frequency: Int,
        gainDb: Int
    ) {
        val signedGain = if (gainDb > 0) "+$gainDb" else "$gainDb"
        val label = "BAND ${selected + 1}  •  ${formatFrequency(frequency)}  •  $signedGain dB"
        paint.textSize = 7.5f
        paint.typeface = android.graphics.Typeface.create(
            "sans-serif",
            android.graphics.Typeface.BOLD
        )
        val pillWidth = (paint.measureText(label) + 22f).coerceAtMost(graph.width() - 20f)
        val pillHeight = 27f
        if (graph.height() < pillHeight + 72f) return
        val below = nodeY + pillHeight + 20f < graph.bottom - 34f
        val pillTop = (if (below) nodeY + 13f else nodeY - pillHeight - 13f)
            .coerceIn(graph.top + 27f, graph.bottom - pillHeight - 24f)
        val pillLeft = (nodeX - pillWidth / 2f)
            .coerceIn(graph.left + 10f, graph.right - pillWidth - 10f)
        val pill = android.graphics.RectF(pillLeft, pillTop, pillLeft + pillWidth, pillTop + pillHeight)

        paint.style = android.graphics.Paint.Style.FILL
        paint.shader = null
        paint.color = 0xE6192437.toInt()
        val pointer = android.graphics.Path().apply {
            val pointerX = nodeX.coerceIn(pill.left + 10f, pill.right - 10f)
            if (below) {
                moveTo(pointerX - 5f, pill.top + 1f)
                lineTo(pointerX, pill.top - 5f)
                lineTo(pointerX + 5f, pill.top + 1f)
            } else {
                moveTo(pointerX - 5f, pill.bottom - 1f)
                lineTo(pointerX, pill.bottom + 5f)
                lineTo(pointerX + 5f, pill.bottom - 1f)
            }
            close()
        }
        canvas.drawPath(pointer, paint)
        canvas.drawRoundRect(pill, pillHeight / 2f, pillHeight / 2f, paint)
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.shader = android.graphics.LinearGradient(
            pill.left,
            pill.top,
            pill.right,
            pill.bottom,
            withAlpha(accent, 0xA0),
            withAlpha(cyan, 0x66),
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(pill, pillHeight / 2f, pillHeight / 2f, paint)
        paint.shader = null
        paint.style = android.graphics.Paint.Style.FILL
        drawText(
            canvas,
            label,
            pill.centerX(),
            pill.centerY(),
            7.5f,
            0xFFEAF2FF.toInt(),
            center = true,
            bold = true
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        android.graphics.Color.argb(
            alpha.coerceIn(0, 255),
            android.graphics.Color.red(color),
            android.graphics.Color.green(color),
            android.graphics.Color.blue(color)
        )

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
                if (subwooferKnobBounds.contains(x, y) && engine.available) {
                    val doubleTap = lastSubwooferTapTime > 0L &&
                        event.eventTime - lastSubwooferTapTime <=
                        android.view.ViewConfiguration.getDoubleTapTimeout().toLong()
                    engine.beginEdit()
                    if (doubleTap) {
                        engine.setSubwooferGain(0)
                        dragMode = "knobReset"
                        lastSubwooferTapTime = 0L
                    } else {
                        dragMode = "subwooferKnob"
                        knobDownX = x
                        knobDownY = y
                        knobStartGain = engine.subwooferDb.toFloat()
                        knobDragGain = knobStartGain
                        knobLastAngle = knobTouchAngle(x, y)
                        knobVerticalDrag = hypot(
                            x - subwooferKnobBounds.centerX(),
                            y - subwooferKnobBounds.centerY()
                        ) < 16f
                        knobMoved = false
                    }
                    invalidate()
                    return true
                }
                if (graph.contains(x, y) && engine.available) {
                    selected = engine.frequenciesHz.indices.minByOrNull { index ->
                        val nx = frequencyX(engine.frequenciesHz[index].toDouble())
                        val gain = engine.responseAt(engine.frequenciesHz[index].toDouble())
                            .coerceIn(-15.0, 15.0).toFloat()
                        val ny = EqualizerGraphCanvas.gainToY(gain, graphPlot)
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
                return true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                when (dragMode) {
                    "node" -> updateGainFromY(y)
                    "slider" -> updateGainFromX(x)
                    "subwooferKnob" -> updateSubwooferFromKnob(x, y)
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
                    "node", "slider", "subwooferKnob", "knobReset" -> engine.endEdit()
                }
                if (dragMode == "subwooferKnob") {
                    if (event.actionMasked == android.view.MotionEvent.ACTION_UP &&
                        !knobMoved
                    ) {
                        lastSubwooferTapTime = event.eventTime
                    } else {
                        lastSubwooferTapTime = 0L
                    }
                } else if (dragMode == "knobReset" ||
                    event.actionMasked == android.view.MotionEvent.ACTION_CANCEL
                ) {
                    lastSubwooferTapTime = 0L
                }
                dragMode = ""
                invalidate()
                return true
            }
        }
        return true
    }

    private fun updateGainFromY(y: Float) {
        val relative = ((graphPlot.centerY() - y) /
            (graphPlot.height() * 0.46f)).coerceIn(-1f, 1f)
        val gain = relative * 15f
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

    private fun updateSubwooferFromKnob(x: Float, y: Float) {
        val deltaX = x - knobDownX
        val deltaY = y - knobDownY
        if (hypot(deltaX, deltaY) > 8f) knobMoved = true
        if (!knobVerticalDrag && abs(deltaY) > 10f && abs(deltaY) > abs(deltaX) * 1.25f) {
            knobVerticalDrag = true
        }

        val range = (engine.maxDb - engine.minDb).coerceAtLeast(1)
        if (knobVerticalDrag) {
            knobDragGain = knobStartGain - deltaY * (range / 100f)
        } else {
            val distanceFromCenter = hypot(
                x - subwooferKnobBounds.centerX(),
                y - subwooferKnobBounds.centerY()
            )
            if (distanceFromCenter >= 8f) {
                val angle = knobTouchAngle(x, y)
                val deltaAngle = ((angle - knobLastAngle + 540f) % 360f) - 180f
                knobDragGain += deltaAngle * (range / 270f)
                knobLastAngle = angle
            }
        }
        engine.setSubwooferGain(
            knobDragGain.roundToInt().coerceIn(engine.minDb, engine.maxDb)
        )
        invalidate()
    }

    private fun knobTouchAngle(x: Float, y: Float): Float =
        Math.toDegrees(
            atan2(
                (y - subwooferKnobBounds.centerY()).toDouble(),
                (x - subwooferKnobBounds.centerX()).toDouble()
            )
        ).toFloat()

    private fun frequencyX(frequency: Double): Float {
        val ratio = (ln(frequency.coerceIn(20.0, 20_000.0) / 20.0) / ln(1_000.0)).toFloat()
        return graphPlot.left + ratio * graphPlot.width()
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
        paint.style = android.graphics.Paint.Style.FILL
        paint.shader = null
        paint.color = if (active) 0x1DFFFFFF else 0x10FFFFFF
        canvas.drawRoundRect(area, area.height() / 2f, area.height() / 2f, paint)
        paint.style = android.graphics.Paint.Style.STROKE
        paint.shader = android.graphics.LinearGradient(
            area.left,
            area.top,
            area.right,
            area.bottom,
            intArrayOf(
                withAlpha(if (active) color else muted, if (active) 0x70 else 0x45),
                withAlpha(border, 0x88)
            ),
            null,
            android.graphics.Shader.TileMode.CLAMP
        )
        paint.strokeWidth = 1f
        canvas.drawRoundRect(area, area.height() / 2f, area.height() / 2f, paint)
        paint.shader = null
        paint.style = android.graphics.Paint.Style.FILL
        drawText(canvas, label, area.centerX(), area.centerY(),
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
        val baseline = if (center) {
            y - (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f
        } else {
            y
        }
        canvas.drawText(text, x, baseline, paint)
    }

    private fun formatFrequency(value: Int): String = when {
        value >= 1_000 -> {
            val khz = value / 1_000.0
            if (khz >= 10) "${khz.toInt()} kHz" else "${"%.1f".format(java.util.Locale.US, khz)} kHz"
        }
        else -> "$value Hz"
    }
}
