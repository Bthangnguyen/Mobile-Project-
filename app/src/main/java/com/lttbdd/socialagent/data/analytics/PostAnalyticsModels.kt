package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import java.time.DayOfWeek

/**
 * Một bài đã đăng thật kèm số liệu mới nhất đã lưu, đầu vào của [PostAnalyticsAggregator] (#67).
 * [textLength] và [hasImage] là null khi bản nháp gốc đã bị xoá nên không còn biết định dạng.
 */
data class AnalyticsPost(
    val channel: ChannelType,
    val remotePostId: String,
    /** Lúc bài chuyển sang `PUBLISHED`. */
    val publishedAtMillis: Long,
    val textLength: Int?,
    val hasImage: Boolean?,
    /** Nhãn chủ đề AI đã gán; null = chưa phân loại. */
    val topic: String?,
    val metrics: PostMetrics,
)

/** Khoảng thời gian lọc bài theo lúc đăng. */
enum class AnalyticsRange(val days: Int) {
    LAST_30_DAYS(30),
    LAST_90_DAYS(90),
}

/** Ba tab của khu vực Phân tích. */
enum class AnalyticsTab { TOPIC, FORMAT, TIME }

/** Độ dài nội dung bài, ngưỡng nằm ở [PostAnalyticsAggregator.lengthBucketOf]. */
enum class LengthBucket { SHORT, MEDIUM, LONG }

/** Khung giờ đăng theo giờ địa phương, `[startHour, endHour)`. */
enum class TimeSlot(val startHour: Int, val endHour: Int) {
    LATE_NIGHT(0, 6),
    EARLY_MORNING(6, 9),
    MORNING(9, 12),
    MIDDAY(12, 14),
    AFTERNOON(14, 18),
    EVENING(18, 22),
    NIGHT(22, 24),
}

/** Khoá của một nhóm bài. */
sealed interface AnalyticsGroupKey {
    /** Nhóm này có được chọn làm nhóm tốt nhất không (nhóm "chưa phân loại"/"không rõ" thì không). */
    val canBeBest: Boolean get() = true

    data class Topic(val label: String) : AnalyticsGroupKey

    data object Unclassified : AnalyticsGroupKey {
        override val canBeBest: Boolean get() = false
    }

    data class Image(val hasImage: Boolean) : AnalyticsGroupKey

    data class Length(val bucket: LengthBucket) : AnalyticsGroupKey

    /** Bản nháp đã bị xoá nên không biết ảnh/độ dài. */
    data object UnknownFormat : AnalyticsGroupKey {
        override val canBeBest: Boolean get() = false
    }

    data class Day(val dayOfWeek: DayOfWeek) : AnalyticsGroupKey

    data class Slot(val slot: TimeSlot) : AnalyticsGroupKey
}

/**
 * Chỉ số của một nhóm.
 * - [avgEngagementPerPost]: trung bình (thích + bình luận + chia sẻ) mỗi bài.
 * - [avgEngagementRatePercent]: trung bình tỉ lệ tương tác của các bài có lượt hiển thị > 0; null khi không có bài nào.
 */
data class AnalyticsGroupStats(
    val key: AnalyticsGroupKey,
    val postCount: Int,
    val avgEngagementPerPost: Double,
    val avgEngagementRatePercent: Double?,
    val hasEnoughData: Boolean,
    val isBest: Boolean = false,
)

/** Loại khối trong một tab: tab Định dạng có 2 khối (ảnh, độ dài), tab Giờ đăng có 2 khối (ngày, khung giờ). */
enum class AnalyticsSectionType { TOPIC, IMAGE, LENGTH, DAY_OF_WEEK, TIME_SLOT }

data class AnalyticsSection(
    val type: AnalyticsSectionType,
    val groups: List<AnalyticsGroupStats>,
)

/** Kết quả phân tích cho một kênh và một khoảng thời gian. */
data class PostAnalyticsResult(
    /** Số bài có số liệu thuộc kênh và khoảng thời gian đang lọc. */
    val postCount: Int,
    /** Số bài chưa được gán chủ đề trong [postCount]. */
    val unclassifiedCount: Int,
    val sections: Map<AnalyticsTab, List<AnalyticsSection>>,
) {
    val isEmpty: Boolean get() = postCount == 0

    fun sectionsFor(tab: AnalyticsTab): List<AnalyticsSection> = sections[tab].orEmpty()
}
