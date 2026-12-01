package com.lttbdd.socialagent.feature.agent

import com.lttbdd.socialagent.core.model.AgentStep
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.TopicBrief
import com.lttbdd.socialagent.core.ui.components.ai.AgentStepStatus

/** Trạng thái tổng thể của phiên chạy AI Agent. */
enum class AgentRunStatus {
    IDLE,
    RUNNING,
    COMPLETED,
    PARTIAL_FAILURE,
    FAILED,

    /** Người dùng đã huỷ lần chạy và vẫn còn kênh ở trạng thái [ChannelRunStatus.CANCELLED] (Issue #30). */
    CANCELLED,
}

/** Trạng thái chạy của sub-agent trên một kênh cụ thể. */
enum class ChannelRunStatus {
    WAITING,
    RUNNING,
    DONE,
    FAILED,

    /** Kênh chưa xong thì người dùng huỷ; khác [FAILED] vì huỷ không phải lỗi (Issue #30). */
    CANCELLED,
}

/**
 * Trạng thái tiến độ từng bước và nội dung đang stream của một kênh (F2, Issue #29).
 */
data class ChannelProgressUiState(
    val channel: ChannelType,
    val status: ChannelRunStatus = ChannelRunStatus.WAITING,
    val stepStatuses: Map<AgentStep, AgentStepStatus> = AgentStep.entries.associateWith { AgentStepStatus.WAITING },
    val activeStep: AgentStep? = null,
    /** Nội dung đang stream hoặc nội dung cuối cùng của bài viết sau khi hoàn tất. */
    val streamedContent: String = "",
    /** Bước tương ứng với [streamedContent] để biết nội dung đang được giữ lại để hiển thị. */
    val streamingStep: AgentStep? = null,
    /** Mô tả ảnh được stream ở bước [AgentStep.IMAGE_PROMPT], tách riêng để không ghi đè nội dung bài viết. */
    val imageDescriptionPreview: String = "",
    /** ID bản nháp đã lưu vào Room (luôn ở trạng thái chưa duyệt) để mở màn hình duyệt bài. */
    val savedDraftId: String? = null,
    val draftSaveError: Boolean = false,
    /** Bản nháp đã lưu thành công vào Room nhưng không ghi được mục lịch sử phiên bản (#62). */
    val historySaveWarning: Boolean = false,
    val failureReasonCode: String? = null,
    val failedStep: AgentStep? = null,
) {
    /** Chỉ kênh lỗi hoặc đã huỷ mới được chạy lại; kênh đang chạy hoặc đã xong thì không (Issue #30). */
    val isRetryable: Boolean
        get() = status == ChannelRunStatus.FAILED || status == ChannelRunStatus.CANCELLED
}

/**
 * Trạng thái UI tổng thể cho màn hình tiến độ và stream nội dung của Agent (F2, Issue #29).
 */
data class AgentProgressUiState(
    val brief: TopicBrief? = null,
    val briefStatus: AgentStepStatus = AgentStepStatus.WAITING,
    val briefSummary: String = "",
    val channels: List<ChannelProgressUiState> = emptyList(),
    val runStatus: AgentRunStatus = AgentRunStatus.IDLE,
    val missingBrief: Boolean = false,
    /** Đã gửi yêu cầu huỷ và đang chờ các job dừng hẳn (kể cả lúc lưu nốt bản nháp) (Issue #30). */
    val isCancelling: Boolean = false,
) {
    val isRunning: Boolean
        get() = runStatus == AgentRunStatus.RUNNING

    /** Lần chạy đã kết thúc (thành công, lỗi hoặc huỷ) nên hiện các hành động cuối phiên. */
    val isFinished: Boolean
        get() = runStatus == AgentRunStatus.COMPLETED ||
            runStatus == AgentRunStatus.PARTIAL_FAILURE ||
            runStatus == AgentRunStatus.FAILED ||
            runStatus == AgentRunStatus.CANCELLED

    val completedChannelCount: Int
        get() = channels.count { it.status == ChannelRunStatus.DONE }

    val failedChannelCount: Int
        get() = channels.count { it.status == ChannelRunStatus.FAILED }

    val cancelledChannelCount: Int
        get() = channels.count { it.status == ChannelRunStatus.CANCELLED }

    val hasAnySavedDraft: Boolean
        get() = channels.any { it.savedDraftId != null }
}
