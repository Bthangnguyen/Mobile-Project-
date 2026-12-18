package com.lttbdd.socialagent.feature.analytics

import com.lttbdd.socialagent.data.analytics.StoredWeeklyReport
import com.lttbdd.socialagent.data.analytics.WeeklyMetricsDigest
import com.lttbdd.socialagent.data.analytics.WeeklyReportError

/** Trạng thái giao diện của màn hình Báo cáo tuần do AI viết (F7, #68). */
data class WeeklyReportUiState(
    val isGenerating: Boolean = false,
    val streamingText: String = "",
    /** Bản báo cáo đã lưu bền vững trên thiết bị (đọc từ DataStore). */
    val latestReport: StoredWeeklyReport? = null,
    /** Bản báo cáo vừa sinh trong bộ nhớ nhưng ghi DataStore thất bại (chưa lưu offline). */
    val unsavedReport: StoredWeeklyReport? = null,
    val digest: WeeklyMetricsDigest? = null,
    val insufficientData: Boolean = false,
    val error: WeeklyReportError? = null,
    val wasCancelled: Boolean = false,
) {
    /** Bản báo cáo hoàn chỉnh đang hiển thị: ưu tiên bản vừa sinh trong phiên (nếu lưu lỗi), sau đó bản đã lưu. */
    val activeReport: StoredWeeklyReport?
        get() = unsavedReport ?: latestReport

    /** Nội dung báo cáo hiển thị: ưu tiên văn bản đang stream, sau đó bản vừa sinh hoặc bản đã lưu offline. */
    val displayedReportText: String?
        get() = when {
            isGenerating && streamingText.isNotBlank() -> streamingText
            activeReport != null -> activeReport!!.content
            else -> null
        }

    /** Đang hiển thị bản đã lưu cục bộ bền vững (không phải đang stream dở hay bản chỉ nằm trong bộ nhớ). */
    val isShowingSavedReport: Boolean
        get() = !(isGenerating && streamingText.isNotBlank()) && unsavedReport == null && latestReport != null

    /** Đang hiển thị bản vừa sinh trong bộ nhớ do ghi DataStore thất bại. */
    val isSaveFailed: Boolean
        get() = !(isGenerating && streamingText.isNotBlank()) && unsavedReport != null
}
