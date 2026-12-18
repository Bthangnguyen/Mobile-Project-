package com.lttbdd.socialagent.feature.analytics

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.analytics.WeeklyEngagementBucket
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max

/**
 * Biểu đồ cột xếp chồng (Canvas View thuần) hiển thị tổng tương tác theo tuần (Facebook Page + LinkedIn)
 * (F7, Issue #48).
 */
class WeeklyEngagementBarChartView @JvmOverloads constructor(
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
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, resources.displayMetrics)
    }

    private val facebookBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_primary)
        style = Paint.Style.FILL
    }

    private val linkedinBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_success)
        style = Paint.Style.FILL
    }

    private val barRect = RectF()
    private val dateFormatter = DateTimeFormatter.ofPattern("dd/MM", Locale.getDefault())
    private var buckets: List<WeeklyEngagementBucket> = emptyList()

    fun setBuckets(items: List<WeeklyEngagementBucket>) {
        buckets = items
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (buckets.isEmpty()) return

        val leftPad = 42f * density
        val rightPad = 12f * density
        val topPad = 16f * density
        val bottomPad = 28f * density

        val chartLeft = leftPad
        val chartRight = (width - rightPad).coerceAtLeast(chartLeft + 1f)
        val chartTop = topPad
        val chartBottom = (height - bottomPad).coerceAtLeast(chartTop + 1f)
        val chartWidth = chartRight - chartLeft
        val chartHeight = chartBottom - chartTop

        val maxEngagement = max(1L, buckets.maxOf { it.totalEngagement })

        // Vẽ 3 đường lưới ngang & nhãn trục Y
        val gridSteps = 3
        axisTextPaint.textAlign = Paint.Align.RIGHT
        for (i in 0..gridSteps) {
            val fraction = i.toFloat() / gridSteps
            val y = chartBottom - fraction * chartHeight
            canvas.drawLine(chartLeft, y, chartRight, y, gridPaint)
            val labelValue = (maxEngagement * fraction).toLong()
            canvas.drawText(
                formatCompact(labelValue),
                chartLeft - 6f * density,
                y + 3.5f * density,
                axisTextPaint,
            )
        }

        val slotWidth = chartWidth / buckets.size
        val barWidth = (slotWidth * 0.56f).coerceIn(6f * density, 28f * density)
        val cornerRadius = 3f * density
        val zone = ZoneId.systemDefault()
        // Khi hiển thị 12 tuần, chỉ hiện nhãn xen kẽ để tránh chữ đè nhau.
        val labelStep = if (buckets.size > 6) 2 else 1

        axisTextPaint.textAlign = Paint.Align.CENTER
        buckets.forEachIndexed { index, bucket ->
            val centerX = chartLeft + slotWidth * (index + 0.5f)
            val barLeft = centerX - barWidth / 2f
            val barRight = centerX + barWidth / 2f

            val fbHeight = (bucket.facebookEngagement.toFloat() / maxEngagement) * chartHeight
            val liHeight = (bucket.linkedinEngagement.toFloat() / maxEngagement) * chartHeight

            var currentBottom = chartBottom
            if (fbHeight > 0f) {
                barRect.set(barLeft, currentBottom - fbHeight, barRight, currentBottom)
                canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, facebookBarPaint)
                currentBottom -= fbHeight
            }
            if (liHeight > 0f) {
                barRect.set(barLeft, currentBottom - liHeight, barRight, currentBottom)
                canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, linkedinBarPaint)
                currentBottom -= liHeight
            }

            if (bucket.totalEngagement > 0L && buckets.size <= 8) {
                canvas.drawText(
                    formatCompact(bucket.totalEngagement),
                    centerX,
                    (currentBottom - 4f * density).coerceAtLeast(10f * density),
                    axisTextPaint,
                )
            }

            if (index % labelStep == 0 || index == buckets.lastIndex) {
                val label = dateFormatter.format(Instant.ofEpochMilli(bucket.weekStartMillis).atZone(zone))
                canvas.drawText(label, centerX, height - 6f * density, axisTextPaint)
            }
        }
    }

    private fun formatCompact(value: Long): String = when {
        value >= 1_000_000L -> String.format(Locale.getDefault(), "%.1fM", value / 1_000_000.0)
        value >= 1_000L -> String.format(Locale.getDefault(), "%.1fK", value / 1_000.0)
        else -> value.toString()
    }
}
