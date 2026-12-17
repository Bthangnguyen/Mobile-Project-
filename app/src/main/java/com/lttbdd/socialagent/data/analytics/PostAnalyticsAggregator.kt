package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * Nhóm bài và tính chỉ số cho khu vực Phân tích (#67). Hàm thuần, không đọc DB hay gọi mạng.
 *
 * - Chỉ xét bài của **một** kênh (thang số Facebook và LinkedIn khác nhau nên không gộp chung).
 * - Nhóm có ít hơn [MIN_POSTS_FOR_INSIGHT] bài vẫn hiện nhưng không được chọn làm nhóm tốt nhất.
 * - Nhóm tốt nhất của mỗi khối chỉ được chọn khi có ít nhất 2 nhóm đủ dữ liệu; xếp theo tương tác trung bình
 *   mỗi bài, bằng nhau thì xét tỉ lệ tương tác trung bình. Hoà ở cả hai chỉ số thì không chọn nhóm nào.
 */
object PostAnalyticsAggregator {

    const val MIN_POSTS_FOR_INSIGHT = 3

    /** Bài ngắn: dưới 300 ký tự. */
    const val SHORT_MAX_EXCLUSIVE = 300

    /** Bài dài: trên 1.000 ký tự. Từ 300 đến 1.000 ký tự là bài vừa. */
    const val LONG_MIN_EXCLUSIVE = 1_000

    private const val DAY_MILLIS = 24L * 60 * 60 * 1_000

    fun aggregate(
        posts: List<AnalyticsPost>,
        channel: ChannelType,
        range: AnalyticsRange,
        nowMillis: Long,
        zoneId: ZoneId,
    ): PostAnalyticsResult {
        val startMillis = nowMillis - range.days * DAY_MILLIS
        val selected = posts.filter { it.channel == channel && it.publishedAtMillis >= startMillis }
        if (selected.isEmpty()) {
            return PostAnalyticsResult(postCount = 0, unclassifiedCount = 0, sections = emptyMap())
        }
        return PostAnalyticsResult(
            postCount = selected.size,
            unclassifiedCount = selected.count { it.topic == null },
            sections = mapOf(
                AnalyticsTab.TOPIC to listOf(topicSection(selected)),
                AnalyticsTab.FORMAT to listOf(imageSection(selected), lengthSection(selected)),
                AnalyticsTab.TIME to listOf(daySection(selected, zoneId), slotSection(selected, zoneId)),
            ),
        )
    }

    /** Ngưỡng độ dài: `< 300` ngắn, `300..1000` vừa, `> 1000` dài. */
    fun lengthBucketOf(textLength: Int): LengthBucket = when {
        textLength < SHORT_MAX_EXCLUSIVE -> LengthBucket.SHORT
        textLength > LONG_MIN_EXCLUSIVE -> LengthBucket.LONG
        else -> LengthBucket.MEDIUM
    }

    fun timeSlotOf(hour: Int): TimeSlot =
        TimeSlot.entries.firstOrNull { hour >= it.startHour && hour < it.endHour }
            ?: throw IllegalArgumentException("hour ngoài 0..23: $hour")

    /** Tổng tương tác của một bài; dùng Long để cộng nhiều bài số lớn không bị tràn. */
    fun engagementOf(metrics: PostMetrics): Long =
        metrics.likes.toLong() + metrics.comments.toLong() + metrics.shares.toLong()

    /** Tỉ lệ tương tác (%) của một bài; null khi thiếu lượt hiển thị hoặc lượt hiển thị bằng 0. */
    fun engagementRatePercentOf(metrics: PostMetrics): Double? {
        val impressions = metrics.impressions?.takeIf { it > 0 } ?: return null
        val rate = engagementOf(metrics).toDouble() / impressions.toDouble() * 100.0
        return rate.takeIf { it.isFinite() }
    }

    /** Chỉ số của một nhóm bài khác rỗng. */
    fun statsOf(key: AnalyticsGroupKey, posts: List<AnalyticsPost>): AnalyticsGroupStats {
        require(posts.isNotEmpty()) { "Nhóm phải có ít nhất một bài" }
        val totalEngagement = posts.sumOf { engagementOf(it.metrics) }
        val rates = posts.mapNotNull { engagementRatePercentOf(it.metrics) }
        return AnalyticsGroupStats(
            key = key,
            postCount = posts.size,
            avgEngagementPerPost = totalEngagement.toDouble() / posts.size,
            avgEngagementRatePercent = if (rates.isEmpty()) null else rates.average(),
            hasEnoughData = posts.size >= MIN_POSTS_FOR_INSIGHT,
        )
    }

    /** Đánh dấu nhóm tốt nhất trong một khối theo quy tắc ở KDoc của object. */
    fun markBest(groups: List<AnalyticsGroupStats>): List<AnalyticsGroupStats> {
        val candidates = groups.filter { it.hasEnoughData && it.key.canBeBest }
        if (candidates.size < 2) return groups
        val ranking = compareByDescending<AnalyticsGroupStats> { it.avgEngagementPerPost }
            .thenByDescending { it.avgEngagementRatePercent ?: Double.NEGATIVE_INFINITY }
        val sorted = candidates.sortedWith(ranking)
        if (ranking.compare(sorted[0], sorted[1]) == 0) return groups
        val best = sorted[0].key
        return groups.map { if (it.key == best) it.copy(isBest = true) else it }
    }

    private fun topicSection(posts: List<AnalyticsPost>): AnalyticsSection {
        // Gộp nhãn khác nhau chỉ ở chữ hoa/thường; giữ cách viết của bài gán sớm nhất.
        val labeled = posts.filter { it.topic != null }
            .groupBy { it.topic!!.lowercase(Locale.ROOT) }
            .values
            .map { group ->
                val label = group.minBy { it.publishedAtMillis }.topic!!
                statsOf(AnalyticsGroupKey.Topic(label), group)
            }
            .sortedWith(
                compareByDescending<AnalyticsGroupStats> { it.postCount }
                    .thenByDescending { it.avgEngagementPerPost }
                    .thenBy { (it.key as AnalyticsGroupKey.Topic).label.lowercase(Locale.ROOT) },
            )
        val unclassified = posts.filter { it.topic == null }
            .takeIf { it.isNotEmpty() }
            ?.let { statsOf(AnalyticsGroupKey.Unclassified, it) }
        return AnalyticsSection(AnalyticsSectionType.TOPIC, markBest(labeled + listOfNotNull(unclassified)))
    }

    private fun imageSection(posts: List<AnalyticsPost>): AnalyticsSection {
        val groups = listOf(true, false).mapNotNull { flag ->
            posts.filter { it.hasImage == flag }.takeIf { it.isNotEmpty() }
                ?.let { statsOf(AnalyticsGroupKey.Image(flag), it) }
        } + listOfNotNull(unknownFormat(posts.filter { it.hasImage == null }))
        return AnalyticsSection(AnalyticsSectionType.IMAGE, markBest(groups))
    }

    private fun lengthSection(posts: List<AnalyticsPost>): AnalyticsSection {
        val known = posts.filter { it.textLength != null }.groupBy { lengthBucketOf(it.textLength!!) }
        val groups = LengthBucket.entries.mapNotNull { bucket ->
            known[bucket]?.let { statsOf(AnalyticsGroupKey.Length(bucket), it) }
        } + listOfNotNull(unknownFormat(posts.filter { it.textLength == null }))
        return AnalyticsSection(AnalyticsSectionType.LENGTH, markBest(groups))
    }

    private fun daySection(posts: List<AnalyticsPost>, zoneId: ZoneId): AnalyticsSection {
        val byDay = posts.groupBy { Instant.ofEpochMilli(it.publishedAtMillis).atZone(zoneId).dayOfWeek }
        // Tuần bắt đầu từ thứ Hai.
        val groups = DayOfWeek.entries.mapNotNull { day ->
            byDay[day]?.let { statsOf(AnalyticsGroupKey.Day(day), it) }
        }
        return AnalyticsSection(AnalyticsSectionType.DAY_OF_WEEK, markBest(groups))
    }

    private fun slotSection(posts: List<AnalyticsPost>, zoneId: ZoneId): AnalyticsSection {
        val bySlot = posts.groupBy { timeSlotOf(Instant.ofEpochMilli(it.publishedAtMillis).atZone(zoneId).hour) }
        val groups = TimeSlot.entries.mapNotNull { slot ->
            bySlot[slot]?.let { statsOf(AnalyticsGroupKey.Slot(slot), it) }
        }
        return AnalyticsSection(AnalyticsSectionType.TIME_SLOT, markBest(groups))
    }

    private fun unknownFormat(posts: List<AnalyticsPost>): AnalyticsGroupStats? =
        posts.takeIf { it.isNotEmpty() }?.let { statsOf(AnalyticsGroupKey.UnknownFormat, it) }
}
