package com.lttbdd.socialagent.feature.analytics

import com.lttbdd.socialagent.data.analytics.StoredWeeklyReport
import com.lttbdd.socialagent.data.analytics.WeeklyMetricsDigest
import com.lttbdd.socialagent.data.analytics.WeeklyReportError

/** Trạng thái giao diện của màn hình Báo cáo tuần do AI viết (F7, #68). */
data class WeeklyReportUiState(
    val isGenerating: Boolean = false,
    val streamingText: String = "",
    val latestReport: StoredWeeklyReport? = null,
    val digest: WeeklyMetricsDigest? = null,
    val insufficientData: Boolean = false,
    val error: WeeklyReportError? = null,
    val wasCancelled: Boolean = false,
) {
    /** Nội dung báo cáo hiển thị: ưu tiên văn bản đang stream, nếu không thì dùng bản đã lưu offline. */
    val displayedReportText: String?
        get() = when {
            isGenerating && streamingText.isNotBlank() -> streamingText
            latestReport != null -> latestReport.content
            else -> null
        }

    /** Đang hiển thị bản đã lưu cục bộ (không phải văn bản đang stream dở). */
    val isShowingSavedReport: Boolean
        get() = !(isGenerating && streamingText.isNotBlank()) && latestReport != null
}
