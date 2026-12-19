package com.auralab.toneeq

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.ln

internal object EqualizerGraphCanvas {
    private const val GRAPH_RANGE_DB = 15f

    fun gainToY(gainDb: Float, plot: RectF): Float {
        val normalized = gainDb.coerceIn(-GRAPH_RANGE_DB, GRAPH_RANGE_DB) / GRAPH_RANGE_DB
        return plot.centerY() - normalized * plot.height() * 0.46f
    }

    fun smoothPath(points: List<PointF>): Path {
        val path = Path()
        if (points.isEmpty()) return path
        path.moveTo(points.first().x, points.first().y)
        if (points.size == 1) return path

        for (index in 0 until points.lastIndex) {
            val previous = points.getOrElse(index - 1) { points[index] }
            val start = points[index]
            val end = points[index + 1]
            val next = points.getOrElse(index + 2) { end }
            path.cubicTo(
                start.x + (end.x - previous.x) / 6f,
                start.y + (end.y - previous.y) / 6f,
                end.x - (next.x - start.x) / 6f,
                end.y - (next.y - start.y) / 6f,
                end.x,
                end.y
            )
        }
        return path
    }

    fun drawSpectrum(
        canvas: Canvas,
        plot: RectF,
        frequenciesHz: List<Int>,
        levels: FloatArray,
        paint: Paint
    ) {
        if (frequenciesHz.isEmpty() || levels.isEmpty()) return

        val points = ArrayList<PointF>(96)
        val maxHeight = plot.height() * 0.78f
        for (step in 0..95) {
            val ratio = step / 95.0
            val frequency = 20.0 * kotlin.math.exp(ln(1_000.0) * ratio)
            val level = interpolateLevel(frequency, frequenciesHz, levels)
            val x = plot.left + ratio.toFloat() * plot.width()
            val y = plot.bottom - level * maxHeight
            points += PointF(x, y)
        }

        val area = Path().apply {
            moveTo(plot.left, plot.bottom)
            lineTo(points.first().x, points.first().y)
            for (index in 0 until points.lastIndex) {
                val previous = points.getOrElse(index - 1) { points[index] }
                val start = points[index]
                val end = points[index + 1]
                val next = points.getOrElse(index + 2) { end }
                cubicTo(
                    start.x + (end.x - previous.x) / 6f,
                    start.y + (end.y - previous.y) / 6f,
                    end.x - (next.x - start.x) / 6f,
                    end.y - (next.y - start.y) / 6f,
                    end.x,
                    end.y
                )
            }
            lineTo(plot.right, plot.bottom)
            close()
        }
        val horizontalPositions = floatArrayOf(0f, 0.48f, 1f)
        val oldStyle = paint.style
        val oldShader = paint.shader
        val oldColor = paint.color
        val saveCount = canvas.save()
        canvas.clipRect(plot)

        val barCount = 48
        val barWidth = (plot.width() / barCount * 0.42f).coerceAtLeast(1f)
        paint.shader = null
        paint.style = Paint.Style.FILL
        for (index in 0 until barCount) {
            val ratio = index / (barCount - 1f)
            val frequency = 20.0 * kotlin.math.exp(ln(1_000.0) * ratio)
            val level = interpolateLevel(frequency, frequenciesHz, levels)
            val x = plot.left + ratio * plot.width()
            val top = plot.bottom - level * maxHeight
            val barColor = spectrumColor(ratio)
            paint.color = Color.argb(
                if (level > 0.02f) 0x38 else 0x16,
                Color.red(barColor),
                Color.green(barColor),
                Color.blue(barColor)
            )
            canvas.drawRoundRect(
                x - barWidth / 2f,
                top,
                x + barWidth / 2f,
                plot.bottom,
                barWidth / 2f,
                barWidth / 2f,
                paint
            )
        }

        paint.style = Paint.Style.FILL
        val sectionColors = intArrayOf(
            Color.rgb(0x2D, 0xD4, 0xBF),
            Color.rgb(0xF5, 0x9E, 0x0B),
            Color.rgb(0xA7, 0x8B, 0xFA)
        )
        for (index in sectionColors.indices) {
            val sectionLeft = plot.left + plot.width() * index / sectionColors.size
            val sectionRight = plot.left + plot.width() * (index + 1) / sectionColors.size
            val sectionSave = canvas.save()
            canvas.clipRect(sectionLeft, plot.top, sectionRight, plot.bottom)
            paint.shader = LinearGradient(
                0f,
                plot.top,
                0f,
                plot.bottom,
                Color.argb(
                    0x48,
                    Color.red(sectionColors[index]),
                    Color.green(sectionColors[index]),
                    Color.blue(sectionColors[index])
                ),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(area, paint)
            canvas.restoreToCount(sectionSave)
        }

        val outline = smoothPath(points)
        paint.shader = LinearGradient(
            plot.left,
            0f,
            plot.right,
            0f,
            intArrayOf(
                Color.argb(0xAA, 0x2D, 0xD4, 0xBF),
                Color.argb(0xAA, 0xF5, 0x9E, 0x0B),
                Color.argb(0xAA, 0xA7, 0x8B, 0xFA)
            ),
            horizontalPositions,
            Shader.TileMode.CLAMP
        )
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        canvas.drawPath(outline, paint)

        canvas.restoreToCount(saveCount)
        paint.style = oldStyle
        paint.shader = oldShader
        paint.color = oldColor
    }

    private fun spectrumColor(position: Float): Int {
        val teal = Color.rgb(0x2D, 0xD4, 0xBF)
        val amber = Color.rgb(0xF5, 0x9E, 0x0B)
        val violet = Color.rgb(0xA7, 0x8B, 0xFA)
        val start = if (position < 0.48f) teal else amber
        val end = if (position < 0.48f) amber else violet
        val segment = if (position < 0.48f) position / 0.48f else (position - 0.48f) / 0.52f
        return Color.rgb(
            (Color.red(start) + (Color.red(end) - Color.red(start)) * segment).toInt(),
            (Color.green(start) + (Color.green(end) - Color.green(start)) * segment).toInt(),
            (Color.blue(start) + (Color.blue(end) - Color.blue(start)) * segment).toInt()
        )
    }

    private fun interpolateLevel(frequency: Double, frequenciesHz: List<Int>, levels: FloatArray): Float {
        if (frequency <= frequenciesHz.first()) return levels[0].coerceIn(0f, 1f)
        for (index in 0 until minOf(frequenciesHz.lastIndex, levels.lastIndex)) {
            val lower = frequenciesHz[index].toDouble()
            val upper = frequenciesHz[index + 1].toDouble()
            if (frequency <= upper) {
                val ratio = (ln(frequency / lower) / ln(upper / lower)).toFloat()
                return (levels[index] + (levels[index + 1] - levels[index]) * ratio)
                    .coerceIn(0f, 1f)
            }
        }
        return levels[minOf(frequenciesHz.lastIndex, levels.lastIndex)].coerceIn(0f, 1f)
    }
}
