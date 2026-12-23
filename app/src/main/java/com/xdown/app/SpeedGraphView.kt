package com.xdown.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.max

class SpeedGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val maxPoints = 48
    private var samples: List<Float> = emptyList()
    private var peakKbps = 0f
    private var currentKbps = 0f

    private val bgRect = RectF()
    private val linePath = Path()
    private val fillPath = Path()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0D0F12")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#262B36")
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1A1F29")
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#60A5FA")
        style = Paint.Style.STROKE
        strokeWidth = 1.9f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4460A5FA")
        style = Paint.Style.FILL
    }
    private val dotInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#93C5FD")
        style = Paint.Style.FILL
    }
    private val labelLeftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9CA3AF")
        textSize = 10.5f * density
        typeface = Typeface.MONOSPACE
    }
    private val labelRightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6B7280")
        textSize = 10f * density
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.RIGHT
    }

    fun setData(points: List<Float>, current: Float, peak: Float) {
        samples = if (points.size > maxPoints) points.takeLast(maxPoints) else points
        currentKbps = max(0f, current)
        peakKbps = max(0f, peak)
        invalidate()
    }

    companion object {
        fun formatSpeed(kbps: Float): String = when {
            kbps >= 1024f -> String.format(Locale.US, "%.1f MB/s", kbps / 1024f)
            kbps >= 1f -> String.format(Locale.US, "%.0f KB/s", kbps)
            else -> "0 KB/s"
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val radius = 10f * density
        val inset = 0.5f * density
        bgRect.set(inset, inset, w - inset, h - inset)
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint)
        canvas.drawRoundRect(bgRect, radius, radius, borderPaint)

        val padH = 10f * density
        val topArea = 20f * density
        val bottomPad = 8f * density
        val chartH = (h - topArea - bottomPad).coerceAtLeast(10f)
        val chartW = (w - padH * 2f).coerceAtLeast(10f)

        canvas.drawLine(padH, topArea + chartH * 0.5f, w - padH, topArea + chartH * 0.5f, gridPaint)
        canvas.drawLine(padH, topArea + chartH, w - padH, topArea + chartH, gridPaint)

        val textY = 14f * density
        if (samples.isEmpty()) {
            canvas.drawText("Grafik kecepatan", padH, textY, labelLeftPaint)
            canvas.drawText("Menunggu", w - padH, textY, labelRightPaint)
            return
        }

        canvas.drawText(formatSpeed(currentKbps), padH, textY, labelLeftPaint)
        canvas.drawText("Puncak ${formatSpeed(peakKbps)}", w - padH, textY, labelRightPaint)

        val maxVal = max(peakKbps * 1.15f, 100f)
        val count = samples.size
        val stepX = if (count > 1) chartW / (maxPoints - 1).coerceAtLeast(1) else 0f
        val startX = if (count > 1) w - padH - stepX * (count - 1) else w - padH

        linePath.reset()
        fillPath.reset()

        var prevX = 0f
        var prevY = 0f
        var lastX = startX
        var lastY = topArea + chartH

        for (i in 0 until count) {
            val x = startX + stepX * i
            val norm = (samples[i] / maxVal).coerceIn(0f, 1f)
            val y = topArea + chartH - (norm * chartH)
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, topArea + chartH)
                fillPath.lineTo(x, y)
            } else {
                val midX = (prevX + x) * 0.5f
                linePath.cubicTo(midX, prevY, midX, y, x, y)
                fillPath.cubicTo(midX, prevY, midX, y, x, y)
            }
            prevX = x
            prevY = y
            lastX = x
            lastY = y
        }

        if (count == 1) {
            linePath.lineTo(lastX, lastY)
        } else {
            fillPath.lineTo(lastX, topArea + chartH)
            fillPath.close()
            fillPaint.shader = LinearGradient(
                0f, topArea, 0f, topArea + chartH,
                Color.parseColor("#3A60A5FA"),
                Color.parseColor("#0060A5FA"),
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(fillPath, fillPaint)
            canvas.drawPath(linePath, linePaint)
        }

        canvas.drawCircle(lastX, lastY, 4.5f * density, dotOuterPaint)
        canvas.drawCircle(lastX, lastY, 2.3f * density, dotInnerPaint)
    }
}
