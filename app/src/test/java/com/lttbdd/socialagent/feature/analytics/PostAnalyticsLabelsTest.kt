package com.lttbdd.socialagent.feature.analytics

import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.analytics.AnalyticsGroupKey
import com.lttbdd.socialagent.data.analytics.AnalyticsGroupStats
import com.lttbdd.socialagent.data.analytics.AnalyticsSection
import com.lttbdd.socialagent.data.analytics.AnalyticsSectionType
import com.lttbdd.socialagent.data.analytics.AnalyticsTab
import com.lttbdd.socialagent.data.analytics.LengthBucket
import com.lttbdd.socialagent.data.analytics.TimeSlot
import java.time.DayOfWeek
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #67: ánh xạ nhóm sang chuỗi và độ dài thanh so sánh. */
class PostAnalyticsLabelsTest {

    @Test
    fun `every tab, section, day, slot and length has its own string`() {
        assertEquals(3, AnalyticsTab.entries.map(PostAnalyticsLabels::tabRes).toSet().size)
        assertEquals(5, AnalyticsSectionType.entries.map(PostAnalyticsLabels::sectionRes).toSet().size)
        assertEquals(7, DayOfWeek.entries.map(PostAnalyticsLabels::dayRes).toSet().size)
        assertEquals(7, TimeSlot.entries.map(PostAnalyticsLabels::slotRes).toSet().size)
        assertEquals(3, LengthBucket.entries.map(PostAnalyticsLabels::lengthRes).toSet().size)
        assertEquals(AnalyticsTab.entries.toSet(), PostAnalyticsLabels.TABS.toSet())
    }

    @Test
    fun `group labels map to resources except AI topics`() {
        assertNull(PostAnalyticsLabels.groupRes(AnalyticsGroupKey.Topic("Mẹo")))
        val expected = mapOf(
            AnalyticsGroupKey.Unclassified to R.string.post_analytics_group_unclassified,
            AnalyticsGroupKey.Image(true) to R.string.post_analytics_group_with_image,
            AnalyticsGroupKey.Image(false) to R.string.post_analytics_group_without_image,
            AnalyticsGroupKey.Day(DayOfWeek.SUNDAY) to R.string.post_analytics_day_sunday,
            AnalyticsGroupKey.Slot(TimeSlot.MIDDAY) to R.string.post_analytics_slot_midday,
        )
        expected.forEach { (key, res) -> assertEquals(key.toString(), res, PostAnalyticsLabels.groupRes(key)) }
    }

    @Test
    fun `bar progress is relative to the best group and never divides by zero`() {
        assertEquals(500, PostAnalyticsLabels.barProgress(10.0, 20.0, 1_000))
        assertEquals(1_000, PostAnalyticsLabels.barProgress(20.0, 20.0, 1_000))
        assertEquals(0, PostAnalyticsLabels.barProgress(0.0, 0.0, 1_000))
        assertEquals(0, PostAnalyticsLabels.barProgress(Double.NaN, 20.0, 1_000))
    }

    @Test
    fun `rows put a header before each section's groups`() {
        val group = AnalyticsGroupStats(AnalyticsGroupKey.Image(true), 3, 12.0, null, hasEnoughData = true)
        val rows = PostAnalyticsRow.from(
            listOf(
                AnalyticsSection(AnalyticsSectionType.IMAGE, listOf(group)),
                AnalyticsSection(AnalyticsSectionType.LENGTH, emptyList()),
            ),
        )

        assertEquals(
            listOf(
                PostAnalyticsRow.Header(AnalyticsSectionType.IMAGE),
                PostAnalyticsRow.Group(AnalyticsSectionType.IMAGE, group, maxInSection = 12.0),
                PostAnalyticsRow.Header(AnalyticsSectionType.LENGTH),
            ),
            rows,
        )
    }
}
