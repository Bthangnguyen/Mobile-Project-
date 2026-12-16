package com.lttbdd.socialagent.feature.analytics

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.analytics.FollowerChannelSeries
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Biểu đồ đường (Canvas View thuần, không cần thư viện ngoài) vẽ tăng trưởng follower theo thời gian
 * cho Facebook Page và LinkedIn (F7, Issue #48).
 */
class FollowerLineChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_outline_variant)
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
    }

    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_on_surface_variant)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
    }

    private val facebookLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_primary)
        strokeWidth = 2.5f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val facebookDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_primary)
        style = Paint.Style.FILL
    }

    private val linkedinLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_success)
        strokeWidth = 2.5f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val linkedinDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_success)
        style = Paint.Style.FILL
    }

    private val linePath = Path()
    private val dateFormatter = DateTimeFormatter.ofPattern("dd/MM", Locale.getDefault())
    private var seriesList: List<FollowerChannelSeries> = emptyList()

    fun setSeries(series: List<FollowerChannelSeries>) {
        seriesList = series.filter { it.points.isNotEmpty() }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val allPoints = seriesList.flatMap { it.points }
        if (allPoints.isEmpty()) return

        val leftPad = 48f * density
        val rightPad = 16f * density
        val topPad = 14f * density
        val bottomPad = 28f * density

        val chartLeft = leftPad
        val chartRight = (width - rightPad).coerceAtLeast(chartLeft + 1f)
        val chartTop = topPad
        val chartBottom = (height - bottomPad).coerceAtLeast(chartTop + 1f)
        val chartWidth = chartRight - chartLeft
        val chartHeight = chartBottom - chartTop

        val minVal = allPoints.minOf { it.followers }
        val maxVal = allPoints.maxOf { it.followers }
        val yMin = if (minVal == maxVal) max(0, minVal - 1) else minVal
        val yMax = if (minVal == maxVal) maxVal + 1 else maxVal
        val yRange = max(1, yMax - yMin).toFloat()

        val minTime = allPoints.minOf { it.capturedAtMillis }
        val maxTime = allPoints.maxOf { it.capturedAtMillis }
        val timeRange = max(1L, maxTime - minTime).toFloat()

        // Vẽ 3 đường lưới ngang & nhãn trục Y
        val gridSteps = 3
        axisTextPaint.textAlign = Paint.Align.RIGHT
        for (i in 0..gridSteps) {
            val fraction = i.toFloat() / gridSteps
            val y = chartBottom - fraction * chartHeight
            canvas.drawLine(chartLeft, y, chartRight, y, gridPaint)
            val labelValue = (yMin + (yRange * fraction)).toInt()
            canvas.drawText(
                formatCompact(labelValue.toLong()),
                chartLeft - 6f * density,
                y + 4f * density,
                axisTextPaint,
            )
        }

        // Vẽ nhãn trục X (mốc đầu & mốc cuối)
        val zone = ZoneId.systemDefault()
        axisTextPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(
            dateFormatter.format(Instant.ofEpochMilli(minTime).atZone(zone)),
            chartLeft,
            height - 6f * density,
            axisTextPaint,
        )
        if (maxTime > minTime) {
            axisTextPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(
                dateFormatter.format(Instant.ofEpochMilli(maxTime).atZone(zone)),
                chartRight,
                height - 6f * density,
                axisTextPaint,
            )
        }

        val dotRadius = 3.5f * density
        for (series in seriesList) {
            val linePaint = if (series.channel == ChannelType.FACEBOOK) facebookLinePaint else linkedinLinePaint
            val dotPaint = if (series.channel == ChannelType.FACEBOOK) facebookDotPaint else linkedinDotPaint

            linePath.reset()
            series.points.forEachIndexed { index, point ->
                val x = if (maxTime == minTime) {
                    chartLeft + chartWidth / 2f
                } else {
                    chartLeft + ((point.capturedAtMillis - minTime).toFloat() / timeRange) * chartWidth
                }
                val y = chartBottom - ((point.followers - yMin).toFloat() / yRange) * chartHeight
                if (index == 0) {
                    linePath.moveTo(x, y)
                } else {
                    linePath.lineTo(x, y)
                }
            }
            if (series.points.size >= 2) {
                canvas.drawPath(linePath, linePaint)
            }
            series.points.forEach { point ->
                val x = if (maxTime == minTime) {
                    chartLeft + chartWidth / 2f
                } else {
                    chartLeft + ((point.capturedAtMillis - minTime).toFloat() / timeRange) * chartWidth
                }
                val y = chartBottom - ((point.followers - yMin).toFloat() / yRange) * chartHeight
                canvas.drawCircle(x, y, min(dotRadius, chartHeight / 4f), dotPaint)
            }
        }
    }

    private fun formatCompact(value: Long): String = when {
        value >= 1_000_000L -> String.format(Locale.getDefault(), "%.1fM", value / 1_000_000.0)
        value >= 1_000L -> String.format(Locale.getDefault(), "%.1fK", value / 1_000.0)
        else -> value.toString()
    }
}
