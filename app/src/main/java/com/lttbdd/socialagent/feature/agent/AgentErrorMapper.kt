package com.lttbdd.socialagent.feature.agent

import androidx.annotation.StringRes
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.ai.ChannelFailureReason
import com.lttbdd.socialagent.data.ai.LlmFailure

/**
 * Ánh xạ mã lỗi an toàn từ [com.lttbdd.socialagent.core.model.AgentEvent.ChannelFailed.reason]
 * sang chuỗi hiển thị đa ngôn ngữ (EN/VI). Không hiển thị thông điệp exception thô lên UI.
 */
object AgentErrorMapper {

    /** Mã an toàn khi hệ điều hành thu hồi tiến trình lúc phiên sinh bài chưa hoàn tất. */
    const val INTERRUPTED_BY_SYSTEM = "INTERRUPTED_BY_SYSTEM"

    /** Mã an toàn khi pipeline lưu bản nháp vào Room thất bại (đồng bộ với #121). */
    const val DRAFT_SAVE_FAILED = "DRAFT_SAVE_FAILED"

    @StringRes
    fun toMessageRes(reasonCode: String?): Int = when (reasonCode) {
        INTERRUPTED_BY_SYSTEM -> R.string.agent_error_interrupted
        DRAFT_SAVE_FAILED -> R.string.agent_error_save_draft_failed
        ChannelFailureReason.SOURCE_ARTICLE_MISSING -> R.string.agent_error_source_missing

        ChannelFailureReason.TIMEOUT,
        ChannelFailureReason.fromLlm(LlmFailure.TIMEOUT),
        -> R.string.agent_error_timeout

        ChannelFailureReason.CHANNEL_RULES_VIOLATED -> R.string.agent_error_rules_violated
        ChannelFailureReason.UNSUPPORTED_CHANNEL -> R.string.agent_error_unsupported_channel
        ChannelFailureReason.CHANNEL_NOT_IN_BRIEF -> R.string.agent_error_channel_not_in_brief
        ChannelFailureReason.NO_RESULT,
        ChannelFailureReason.fromLlm(LlmFailure.EMPTY_RESPONSE),
        ChannelFailureReason.fromLlm(LlmFailure.INCOMPLETE_RESPONSE),
        ChannelFailureReason.fromLlm(LlmFailure.INVALID_RESPONSE),
        -> R.string.agent_error_empty_response

        ChannelFailureReason.fromLlm(LlmFailure.MISSING_API_KEY),
        ChannelFailureReason.fromLlm(LlmFailure.MISSING_CONFIGURATION),
        -> R.string.agent_error_missing_api_key

        ChannelFailureReason.fromLlm(LlmFailure.AUTHENTICATION),
        ChannelFailureReason.fromLlm(LlmFailure.PERMISSION),
        -> R.string.agent_error_auth_failed

        ChannelFailureReason.fromLlm(LlmFailure.RATE_LIMIT) -> R.string.agent_error_rate_limit
        ChannelFailureReason.fromLlm(LlmFailure.NETWORK) -> R.string.agent_error_network
        ChannelFailureReason.fromLlm(LlmFailure.CONTENT_BLOCKED) -> R.string.agent_error_content_blocked
        ChannelFailureReason.fromLlm(LlmFailure.BUDGET_DAILY_EXCEEDED) -> R.string.agent_error_budget_daily_exceeded
        ChannelFailureReason.fromLlm(LlmFailure.BUDGET_MONTHLY_EXCEEDED) -> R.string.agent_error_budget_monthly_exceeded
        ChannelFailureReason.fromLlm(LlmFailure.BUDGET_UNAVAILABLE) -> R.string.agent_error_budget_unavailable
        ChannelFailureReason.fromLlm(LlmFailure.BUDGET_EXCEEDED) -> R.string.agent_error_budget_exceeded
        ChannelFailureReason.fromLlm(LlmFailure.SERVER),
        ChannelFailureReason.fromLlm(LlmFailure.HTTP),
        ChannelFailureReason.fromLlm(LlmFailure.PROVIDER),
        -> R.string.agent_error_provider

        else -> R.string.agent_error_unknown
    }
}
