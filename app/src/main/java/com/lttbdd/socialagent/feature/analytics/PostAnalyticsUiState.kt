package com.lttbdd.socialagent.feature.analytics

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.analytics.AnalyticsRange
import com.lttbdd.socialagent.data.analytics.AnalyticsSection
import com.lttbdd.socialagent.data.analytics.AnalyticsTab

/** Trạng thái tải của khu vực Phân tích (#67). */
enum class PostAnalyticsStatus { LOADING, CONTENT, EMPTY, ERROR }

/**
 * Trạng thái màn Phân tích theo chủ đề, định dạng, giờ đăng (#67).
 * [sections] là các khối của tab đang chọn, đã lọc theo kênh và khoảng thời gian.
 */
data class PostAnalyticsUiState(
    val selectedTab: AnalyticsTab = AnalyticsTab.TOPIC,
    val selectedChannel: ChannelType = ChannelType.FACEBOOK,
    val selectedRange: AnalyticsRange = AnalyticsRange.LAST_30_DAYS,
    val status: PostAnalyticsStatus = PostAnalyticsStatus.LOADING,
    val postCount: Int = 0,
    val unclassifiedCount: Int = 0,
    val sections: List<AnalyticsSection> = emptyList(),
) {
    /** Ghi chú ở tab Chủ đề khi còn bài chưa được AI gán nhãn. */
    val showUnclassifiedNote: Boolean
        get() = status == PostAnalyticsStatus.CONTENT && selectedTab == AnalyticsTab.TOPIC && unclassifiedCount > 0
}
