package com.kidslauncher.mdm.ui.kidsettings

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.kidslauncher.mdm.R

/**
 * Design 161 §4.2: the kid's Skjermtid bars - Monday to Sunday, each stacked by the week's three largest groups (in
 * rank order) and Annet, a dashed line at the average, the day's letter under each, and the legend under them. A day
 * without a count shows a quiet "–", a future day nothing. A tap picks a day ([onDay]); the same day again clears it.
 * Page tokens only (PageTokensScanTest), read through the page's own context.
 */
class WeekBarsView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    /** One day: its stacked parts (tone 0-2 a group's rank, 3 Annet) in seconds, missing ("–"), its letter. */
    data class Bar(val parts: List<Pair<Int, Long>>, val missing: Boolean, val letter: String) {
        val total: Long get() = parts.sumOf { it.second }
    }

    var bars: List<Bar> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    /** The dashed line's height, seconds (`null`: none). */
    var average: Long? = null
        set(value) {
            field = value
            invalidate()
        }

    /** The legend: each group's name and tone, then Annet. */
    var legend: List<Pair<String, Int>> = emptyList()
        set(value) {
            field = value
            requestLayout()
            invalidate()
        }

    /** The picked day (0-6), or -1. */
    var selected: Int = -1
        set(value) {
            field = value
            invalidate()
        }

    var onDay: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val tones = intArrayOf(
        context.getColor(R.color.kid_page_chart_1),
        context.getColor(R.color.kid_page_chart_2),
        context.getColor(R.color.kid_page_chart_3),
        context.getColor(R.color.kid_page_chart_other),
    )
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.kid_page_card) }
    private val part = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.kid_page_dim)
        textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
    }
    private val legendText = Paint(text).apply { textAlign = Paint.Align.LEFT }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.kid_page_ink)
        style = Paint.Style.STROKE
        strokeWidth = density
        pathEffect = DashPathEffect(floatArrayOf(4 * density, 4 * density), 0f)
    }
    private val chartHeight = 150 * density
    private val letterHeight = 24 * density
    private val legendRow = 22 * density
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val legendHeight = if (legend.isEmpty()) 0f else legendRow * legendRows(width.toFloat())
        setMeasuredDimension(width, (chartHeight + letterHeight + legendHeight).toInt())
    }

    private fun legendRows(width: Float): Int {
        var rows = 1
        var x = 0f
        for ((name, _) in legend) {
            val w = 18 * density + legendText.measureText(name)
            if (x > 0 && x + w > width) {
                rows++
                x = 0f
            }
            x += w
        }
        return rows
    }

    private fun slot(): Float = width / 7f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val slot = slot()
        val barWidth = slot * 0.6f
        val tallest = maxOf(bars.maxOfOrNull { it.total } ?: 0L, average ?: 0L, 1L).toFloat()
        val radius = 6 * density
        bars.forEachIndexed { i, bar ->
            val left = slot * i + (slot - barWidth) / 2
            rect.set(left, 0f, left + barWidth, chartHeight)
            canvas.drawRoundRect(rect, radius, radius, track)
            val alpha = if (selected >= 0 && selected != i) 90 else 255
            var top = chartHeight
            for ((tone, seconds) in bar.parts) {
                if (seconds <= 0) continue
                val h = chartHeight * seconds / tallest
                part.color = tones[tone.coerceIn(0, 3)]
                part.alpha = alpha
                rect.set(left, top - h, left + barWidth, top)
                canvas.drawRect(rect, part)
                top -= h
            }
            if (bar.missing) canvas.drawText("–", left + barWidth / 2, chartHeight / 2, text)
            text.isFakeBoldText = selected == i
            canvas.drawText(bar.letter, left + barWidth / 2, chartHeight + letterHeight * 0.75f, text)
            text.isFakeBoldText = false
        }
        average?.takeIf { it > 0 }?.let { avg ->
            val y = chartHeight - chartHeight * avg / tallest
            canvas.drawLine(0f, y, width.toFloat(), y, line)
        }
        var x = 0f
        var y = chartHeight + letterHeight + legendRow * 0.7f
        for ((name, tone) in legend) {
            val w = 18 * density + legendText.measureText(name)
            if (x > 0 && x + w > width) {
                x = 0f
                y += legendRow
            }
            part.color = tones[tone.coerceIn(0, 3)]
            part.alpha = 255
            canvas.drawCircle(x + 5 * density, y - 4 * density, 5 * density, part)
            canvas.drawText(name, x + 14 * density, y, legendText)
            x += w
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP && event.y <= chartHeight + letterHeight && bars.isNotEmpty()) {
            val i = (event.x / slot()).toInt().coerceIn(0, bars.size - 1)
            performClick()
            onDay?.invoke(i)
            return true
        }
        return event.action == MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()
}
