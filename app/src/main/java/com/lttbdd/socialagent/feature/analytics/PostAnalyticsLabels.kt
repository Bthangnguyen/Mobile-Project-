package com.lttbdd.socialagent.feature.analytics

import androidx.annotation.StringRes
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.analytics.AnalyticsGroupKey
import com.lttbdd.socialagent.data.analytics.AnalyticsSectionType
import com.lttbdd.socialagent.data.analytics.AnalyticsTab
import com.lttbdd.socialagent.data.analytics.LengthBucket
import com.lttbdd.socialagent.data.analytics.TimeSlot
import java.time.DayOfWeek

/**
 * Chuỗi hiển thị cho tab, khối và nhóm của màn Phân tích (#67). Tên ngày và khung giờ lấy từ resource
 * nên theo ngôn ngữ app, không theo locale của JVM.
 */
object PostAnalyticsLabels {

    /** Thứ tự tab trên [com.google.android.material.tabs.TabLayout]. */
    val TABS: List<AnalyticsTab> = listOf(AnalyticsTab.TOPIC, AnalyticsTab.FORMAT, AnalyticsTab.TIME)

    @StringRes
    fun tabRes(tab: AnalyticsTab): Int = when (tab) {
        AnalyticsTab.TOPIC -> R.string.post_analytics_tab_topic
        AnalyticsTab.FORMAT -> R.string.post_analytics_tab_format
        AnalyticsTab.TIME -> R.string.post_analytics_tab_time
    }

    @StringRes
    fun sectionRes(type: AnalyticsSectionType): Int = when (type) {
        AnalyticsSectionType.TOPIC -> R.string.post_analytics_section_topic
        AnalyticsSectionType.IMAGE -> R.string.post_analytics_section_image
        AnalyticsSectionType.LENGTH -> R.string.post_analytics_section_length
        AnalyticsSectionType.DAY_OF_WEEK -> R.string.post_analytics_section_day
        AnalyticsSectionType.TIME_SLOT -> R.string.post_analytics_section_slot
    }

    /** Resource của nhãn nhóm; null với nhóm chủ đề vì nhãn là chữ do AI gán. */
    @StringRes
    fun groupRes(key: AnalyticsGroupKey): Int? = when (key) {
        is AnalyticsGroupKey.Topic -> null
        AnalyticsGroupKey.Unclassified -> R.string.post_analytics_group_unclassified
        is AnalyticsGroupKey.Image ->
            if (key.hasImage) R.string.post_analytics_group_with_image else R.string.post_analytics_group_without_image
        is AnalyticsGroupKey.Length -> lengthRes(key.bucket)
        AnalyticsGroupKey.UnknownFormat -> R.string.post_analytics_group_unknown_format
        is AnalyticsGroupKey.Day -> dayRes(key.dayOfWeek)
        is AnalyticsGroupKey.Slot -> slotRes(key.slot)
    }

    @StringRes
    fun lengthRes(bucket: LengthBucket): Int = when (bucket) {
        LengthBucket.SHORT -> R.string.post_analytics_length_short
        LengthBucket.MEDIUM -> R.string.post_analytics_length_medium
        LengthBucket.LONG -> R.string.post_analytics_length_long
    }

    @StringRes
    fun dayRes(day: DayOfWeek): Int = when (day) {
        DayOfWeek.MONDAY -> R.string.post_analytics_day_monday
        DayOfWeek.TUESDAY -> R.string.post_analytics_day_tuesday
        DayOfWeek.WEDNESDAY -> R.string.post_analytics_day_wednesday
        DayOfWeek.THURSDAY -> R.string.post_analytics_day_thursday
        DayOfWeek.FRIDAY -> R.string.post_analytics_day_friday
        DayOfWeek.SATURDAY -> R.string.post_analytics_day_saturday
        DayOfWeek.SUNDAY -> R.string.post_analytics_day_sunday
    }

    @StringRes
    fun slotRes(slot: TimeSlot): Int = when (slot) {
        TimeSlot.LATE_NIGHT -> R.string.post_analytics_slot_late_night
        TimeSlot.EARLY_MORNING -> R.string.post_analytics_slot_early_morning
        TimeSlot.MORNING -> R.string.post_analytics_slot_morning
        TimeSlot.MIDDAY -> R.string.post_analytics_slot_midday
        TimeSlot.AFTERNOON -> R.string.post_analytics_slot_afternoon
        TimeSlot.EVENING -> R.string.post_analytics_slot_evening
        TimeSlot.NIGHT -> R.string.post_analytics_slot_night
    }

    /**
     * Độ dài thanh so sánh (0..[max]) của một nhóm so với nhóm có tương tác trung bình cao nhất trong khối.
     * Trả 0 khi cả khối không có tương tác, để không chia cho 0.
     */
    fun barProgress(value: Double, maxInSection: Double, max: Int): Int {
        if (maxInSection <= 0.0 || !maxInSection.isFinite() || !value.isFinite()) return 0
        return (value / maxInSection * max).toInt().coerceIn(0, max)
    }
}
