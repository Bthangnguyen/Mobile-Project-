package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #67: nhóm bài và tính chỉ số cho khu vực Phân tích (hàm thuần). */
class PostAnalyticsAggregatorTest {

    private val utc: ZoneId = ZoneOffset.UTC

    // ---- Ngưỡng độ dài ----

    @Test
    fun `length buckets follow the documented thresholds`() {
        assertEquals(LengthBucket.SHORT, PostAnalyticsAggregator.lengthBucketOf(0))
        assertEquals(LengthBucket.SHORT, PostAnalyticsAggregator.lengthBucketOf(299))
        assertEquals(LengthBucket.MEDIUM, PostAnalyticsAggregator.lengthBucketOf(300))
        assertEquals(LengthBucket.MEDIUM, PostAnalyticsAggregator.lengthBucketOf(1_000))
        assertEquals(LengthBucket.LONG, PostAnalyticsAggregator.lengthBucketOf(1_001))
    }

    @Test
    fun `format tab splits by image flag and length and keeps posts without draft as unknown`() {
        val posts = listOf(
            post("a", textLength = 120, hasImage = true),
            post("b", textLength = 300, hasImage = false),
            post("c", textLength = 1_500, hasImage = true),
            post("d", textLength = null, hasImage = null),
        )

        val result = aggregate(posts)
        val (image, length) = result.sectionsFor(AnalyticsTab.FORMAT)

        assertEquals(AnalyticsSectionType.IMAGE, image.type)
        assertEquals(
            listOf(
                AnalyticsGroupKey.Image(true) to 2,
                AnalyticsGroupKey.Image(false) to 1,
                AnalyticsGroupKey.UnknownFormat to 1,
            ),
            image.groups.map { it.key to it.postCount },
        )
        assertEquals(AnalyticsSectionType.LENGTH, length.type)
        assertEquals(
            listOf(
                AnalyticsGroupKey.Length(LengthBucket.SHORT) to 1,
                AnalyticsGroupKey.Length(LengthBucket.MEDIUM) to 1,
                AnalyticsGroupKey.Length(LengthBucket.LONG) to 1,
                AnalyticsGroupKey.UnknownFormat to 1,
            ),
            length.groups.map { it.key to it.postCount },
        )
    }

    // ---- Khung giờ và múi giờ ----

    @Test
    fun `time slot boundaries are start inclusive and end exclusive`() {
        val expected = mapOf(
            0 to TimeSlot.LATE_NIGHT, 5 to TimeSlot.LATE_NIGHT,
            6 to TimeSlot.EARLY_MORNING, 8 to TimeSlot.EARLY_MORNING,
            9 to TimeSlot.MORNING, 11 to TimeSlot.MORNING,
            12 to TimeSlot.MIDDAY, 13 to TimeSlot.MIDDAY,
            14 to TimeSlot.AFTERNOON, 17 to TimeSlot.AFTERNOON,
            18 to TimeSlot.EVENING, 21 to TimeSlot.EVENING,
            22 to TimeSlot.NIGHT, 23 to TimeSlot.NIGHT,
        )
        expected.forEach { (hour, slot) -> assertEquals("giờ $hour", slot, PostAnalyticsAggregator.timeSlotOf(hour)) }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `hour outside the day is rejected`() {
        PostAnalyticsAggregator.timeSlotOf(24)
    }

    @Test
    fun `minute before a boundary stays in the previous slot`() {
        val posts = listOf(
            post("a", publishedAt = at(2026, 12, 14, 8, 59)),
            post("b", publishedAt = at(2026, 12, 14, 9, 0)),
        )

        val slots = aggregate(posts).sectionsFor(AnalyticsTab.TIME)[1]

        assertEquals(
            listOf(AnalyticsGroupKey.Slot(TimeSlot.EARLY_MORNING), AnalyticsGroupKey.Slot(TimeSlot.MORNING)),
            slots.groups.map { it.key },
        )
    }

    @Test
    fun `day and slot follow the device time zone`() {
        // 2026-12-14 (thứ Hai) 23:30 UTC = 2026-12-15 (thứ Ba) 06:30 giờ Việt Nam.
        val posts = listOf(post("a", publishedAt = at(2026, 12, 14, 23, 30)))

        val inUtc = aggregate(posts, zoneId = utc).sectionsFor(AnalyticsTab.TIME)
        val inVietnam = aggregate(posts, zoneId = ZoneId.of("Asia/Ho_Chi_Minh")).sectionsFor(AnalyticsTab.TIME)

        assertEquals(AnalyticsGroupKey.Day(DayOfWeek.MONDAY), inUtc[0].groups.single().key)
        assertEquals(AnalyticsGroupKey.Slot(TimeSlot.NIGHT), inUtc[1].groups.single().key)
        assertEquals(AnalyticsGroupKey.Day(DayOfWeek.TUESDAY), inVietnam[0].groups.single().key)
        assertEquals(AnalyticsGroupKey.Slot(TimeSlot.EARLY_MORNING), inVietnam[1].groups.single().key)
    }

    @Test
    fun `days are listed from Monday to Sunday and empty days are hidden`() {
        val posts = listOf(
            post("sun", publishedAt = at(2026, 12, 13, 10, 0)),
            post("mon", publishedAt = at(2026, 12, 14, 10, 0)),
            post("wed", publishedAt = at(2026, 12, 16, 10, 0)),
        )

        val days = aggregate(posts).sectionsFor(AnalyticsTab.TIME)[0]

        assertEquals(
            listOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.SUNDAY).map { AnalyticsGroupKey.Day(it) },
            days.groups.map { it.key },
        )
    }

    // ---- Chỉ số ----

    @Test
    fun `rate only counts posts with impressions above zero`() {
        val stats = PostAnalyticsAggregator.statsOf(
            AnalyticsGroupKey.Image(true),
            listOf(
                post("a", likes = 10, comments = 0, shares = 0, impressions = 100), // 10%
                post("b", likes = 30, comments = 0, shares = 0, impressions = 0), // không tính tỉ lệ
                post("c", likes = 20, comments = 0, shares = 0, impressions = null), // không tính tỉ lệ
            ),
        )

        assertEquals(3, stats.postCount)
        assertEquals(20.0, stats.avgEngagementPerPost, 1e-9)
        assertEquals(10.0, stats.avgEngagementRatePercent!!, 1e-9)
    }

    @Test
    fun `rate is null instead of NaN when no post has impressions`() {
        val stats = PostAnalyticsAggregator.statsOf(
            AnalyticsGroupKey.Image(false),
            listOf(post("a", likes = 0, comments = 0, shares = 0, impressions = 0), post("b", impressions = null)),
        )

        assertNull(stats.avgEngagementRatePercent)
        assertFalse(stats.avgEngagementPerPost.isNaN())
    }

    @Test
    fun `zero engagement gives zero averages`() {
        val stats = PostAnalyticsAggregator.statsOf(
            AnalyticsGroupKey.Image(false),
            listOf(post("a", likes = 0, comments = 0, shares = 0, impressions = 500)),
        )

        assertEquals(0.0, stats.avgEngagementPerPost, 0.0)
        assertEquals(0.0, stats.avgEngagementRatePercent!!, 0.0)
    }

    @Test
    fun `very large counts do not overflow`() {
        val max = Int.MAX_VALUE
        val stats = PostAnalyticsAggregator.statsOf(
            AnalyticsGroupKey.Image(true),
            listOf(
                post("a", likes = max, comments = max, shares = max, impressions = max),
                post("b", likes = max, comments = max, shares = max, impressions = max),
            ),
        )

        assertEquals(3.0 * max, stats.avgEngagementPerPost, 1.0)
        assertEquals(300.0, stats.avgEngagementRatePercent!!, 1e-9)
        assertTrue(stats.avgEngagementPerPost > 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `stats of an empty group are rejected`() {
        PostAnalyticsAggregator.statsOf(AnalyticsGroupKey.Image(true), emptyList())
    }

    // ---- Ngưỡng 3 bài và nhóm tốt nhất ----

    @Test
    fun `groups with fewer than three posts are shown but marked as not enough data`() {
        val posts = List(3) { post("img$it", hasImage = true) } + List(2) { post("txt$it", hasImage = false) }

        val groups = aggregate(posts).sectionsFor(AnalyticsTab.FORMAT)[0].groups

        assertTrue(groups.first { it.key == AnalyticsGroupKey.Image(true) }.hasEnoughData)
        val small = groups.first { it.key == AnalyticsGroupKey.Image(false) }
        assertFalse(small.hasEnoughData)
        assertEquals(2, small.postCount)
    }

    @Test
    fun `best group needs at least two groups with enough data`() {
        val onlyOneQualifies = List(3) { post("img$it", hasImage = true, likes = 100) } +
            List(2) { post("txt$it", hasImage = false, likes = 999) }

        val groups = aggregate(onlyOneQualifies).sectionsFor(AnalyticsTab.FORMAT)[0].groups

        assertTrue(groups.none { it.isBest })
    }

    @Test
    fun `best group is the one with the highest average engagement and small groups never win`() {
        val posts = List(3) { post("img$it", hasImage = true, likes = 50) } +
            List(3) { post("txt$it", hasImage = false, likes = 10) } +
            // Nhóm "không rõ" có tương tác cao nhất nhưng không được chọn.
            List(3) { post("unk$it", hasImage = null, textLength = null, likes = 1_000) }

        val groups = aggregate(posts).sectionsFor(AnalyticsTab.FORMAT)[0].groups

        assertEquals(listOf(AnalyticsGroupKey.Image(true)), groups.filter { it.isBest }.map { it.key })
    }

    @Test
    fun `engagement rate breaks a tie in average engagement`() {
        val groups = PostAnalyticsAggregator.markBest(
            listOf(
                stats(AnalyticsGroupKey.Image(true), avg = 20.0, rate = 2.0),
                stats(AnalyticsGroupKey.Image(false), avg = 20.0, rate = 5.0),
            ),
        )

        assertEquals(listOf(false, true), groups.map { it.isBest })
    }

    @Test
    fun `full tie selects no best group`() {
        val groups = PostAnalyticsAggregator.markBest(
            listOf(
                stats(AnalyticsGroupKey.Image(true), avg = 20.0, rate = null),
                stats(AnalyticsGroupKey.Image(false), avg = 20.0, rate = null),
            ),
        )

        assertTrue(groups.none { it.isBest })
    }

    // ---- Chủ đề ----

    @Test
    fun `topic tab groups labels case insensitively and lists unclassified last without being best`() {
        val posts = listOf(
            post("a", topic = "Mẹo marketing", likes = 5, publishedAt = at(2026, 12, 1, 9, 0)),
            post("b", topic = "mẹo Marketing", likes = 5),
            post("c", topic = "Mẹo marketing", likes = 5),
            post("d", topic = "Tuyển dụng", likes = 1),
            post("e", topic = "Tuyển dụng", likes = 1),
            post("f", topic = "Tuyển dụng", likes = 1),
            post("g", topic = null, likes = 500),
            post("h", topic = null, likes = 500),
            post("i", topic = null, likes = 500),
        )

        val result = aggregate(posts)
        val groups = result.sectionsFor(AnalyticsTab.TOPIC).single().groups

        assertEquals(
            listOf(
                AnalyticsGroupKey.Topic("Mẹo marketing"),
                AnalyticsGroupKey.Topic("Tuyển dụng"),
                AnalyticsGroupKey.Unclassified,
            ),
            groups.map { it.key },
        )
        assertEquals(listOf(true, false, false), groups.map { it.isBest })
        assertEquals(3, result.unclassifiedCount)
    }

    // ---- Lọc kênh và khoảng thời gian ----

    @Test
    fun `only the selected channel and range are counted`() {
        val posts = listOf(
            post("fb-new", channel = ChannelType.FACEBOOK, publishedAt = NOW - 5 * DAY),
            post("fb-60", channel = ChannelType.FACEBOOK, publishedAt = NOW - 60 * DAY),
            post("fb-old", channel = ChannelType.FACEBOOK, publishedAt = NOW - 120 * DAY),
            post("li-new", channel = ChannelType.LINKEDIN, publishedAt = NOW - 5 * DAY),
        )

        assertEquals(1, aggregate(posts, range = AnalyticsRange.LAST_30_DAYS).postCount)
        assertEquals(2, aggregate(posts, range = AnalyticsRange.LAST_90_DAYS).postCount)
        assertEquals(
            1,
            aggregate(posts, channel = ChannelType.LINKEDIN, range = AnalyticsRange.LAST_90_DAYS).postCount,
        )
    }

    @Test
    fun `range start is inclusive`() {
        val posts = listOf(post("edge", publishedAt = NOW - 30 * DAY))

        assertEquals(1, aggregate(posts, range = AnalyticsRange.LAST_30_DAYS).postCount)
    }

    @Test
    fun `no post in range gives an empty result`() {
        val result = aggregate(emptyList())

        assertTrue(result.isEmpty)
        assertTrue(result.sectionsFor(AnalyticsTab.TOPIC).isEmpty())
    }

    private fun aggregate(
        posts: List<AnalyticsPost>,
        channel: ChannelType = ChannelType.FACEBOOK,
        range: AnalyticsRange = AnalyticsRange.LAST_90_DAYS,
        zoneId: ZoneId = utc,
    ) = PostAnalyticsAggregator.aggregate(posts, channel, range, NOW, zoneId)

    private fun stats(key: AnalyticsGroupKey, avg: Double, rate: Double?) = AnalyticsGroupStats(
        key = key,
        postCount = 3,
        avgEngagementPerPost = avg,
        avgEngagementRatePercent = rate,
        hasEnoughData = true,
    )

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun post(
        id: String,
        channel: ChannelType = ChannelType.FACEBOOK,
        publishedAt: Long = NOW - DAY,
        textLength: Int? = 200,
        hasImage: Boolean? = false,
        topic: String? = null,
        likes: Int = 1,
        comments: Int = 0,
        shares: Int = 0,
        impressions: Int? = 100,
    ) = AnalyticsPost(
        channel = channel,
        remotePostId = id,
        publishedAtMillis = publishedAt,
        textLength = textLength,
        hasImage = hasImage,
        topic = topic,
        metrics = PostMetrics(channel, id, likes, comments, shares, impressions, publishedAt + 1),
    )

    private companion object {
        const val DAY = 24L * 60 * 60 * 1_000

        /** 2026-12-17 12:00 UTC. */
        val NOW: Long = LocalDateTime.of(2026, 12, 17, 12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
    }
}
