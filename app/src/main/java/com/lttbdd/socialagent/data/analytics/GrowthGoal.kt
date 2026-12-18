package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.model.ChannelType
import kotlinx.serialization.Serializable

/** Loại chỉ số tăng trưởng người dùng muốn đặt mục tiêu (F7, #70). */
@Serializable
enum class GoalMetricType {
    /** Số lượng người theo dõi hiện có trên kênh. */
    FOLLOWER,

    /** Tổng tương tác (like + comment + share) trong kỳ mục tiêu. */
    ENGAGEMENT,

    /** Số bài viết đã xuất bản thành công trong kỳ mục tiêu. */
    POST_COUNT,
}

/** Chế độ tính mục tiêu follower (F7, #70). */
@Serializable
enum class FollowerTargetMode {
    /** Đạt mốc tổng số follower cụ thể (ví dụ: đạt 1.000 follower). */
    TOTAL_MILESTONE,

    /** Tăng thêm X follower trong kỳ mục tiêu so với mốc đầu kỳ. */
    PERIOD_GAIN,
}

/** Phạm vi kênh áp dụng cho mục tiêu tăng trưởng. */
@Serializable
enum class GoalChannelFilter {
    ALL,
    FACEBOOK,
    LINKEDIN,
    ;

    fun matches(channel: ChannelType): Boolean = when (this) {
        ALL -> true
        FACEBOOK -> channel == ChannelType.FACEBOOK
        LINKEDIN -> channel == ChannelType.LINKEDIN
    }

    fun channels(): List<ChannelType> = when (this) {
        ALL -> ChannelType.entries
        FACEBOOK -> listOf(ChannelType.FACEBOOK)
        LINKEDIN -> listOf(ChannelType.LINKEDIN)
    }
}

/** Trạng thái hiện tại của một mục tiêu tăng trưởng. */
enum class GoalStatus {
    IN_PROGRESS,
    ACHIEVED,
    OVERDUE,
}

/**
 * Mục tiêu tăng trưởng được lưu bền vững cục bộ (F7, #70).
 * [startMillis] và [deadlineMillis] là mốc UTC epoch milliseconds.
 */
@Serializable
data class GrowthGoal(
    val id: String,
    val metricType: GoalMetricType,
    val channelFilter: GoalChannelFilter,
    val targetValue: Long,
    val startMillis: Long,
    val deadlineMillis: Long,
    val followerTargetMode: FollowerTargetMode = FollowerTargetMode.TOTAL_MILESTONE,
)

/** Tiến độ thực tế của một [GrowthGoal] tính từ dữ liệu offline trong Room. */
data class GoalProgress(
    val goal: GrowthGoal,
    val currentValue: Long,
    val targetValue: Long,
    val progressPercent: Int,
    val status: GoalStatus,
)
