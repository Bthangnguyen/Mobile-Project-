package com.lttbdd.socialagent.feature.analytics

import androidx.annotation.StringRes
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.analytics.WeeklyReportError

/**
 * Ánh xạ mã lỗi an toàn [WeeklyReportError] sang chuỗi hiển thị đa ngôn ngữ (EN/VI).
 * Tái sử dụng chuỗi lỗi LLM chuẩn của app để giữ thông điệp nhất quán giữa các màn hình.
 */
object WeeklyReportErrorMapper {

    @StringRes
    fun toMessageRes(error: WeeklyReportError): Int = when (error) {
        WeeklyReportError.MISSING_API_KEY -> R.string.agent_error_missing_api_key
        WeeklyReportError.AUTHENTICATION -> R.string.agent_error_auth_failed
        WeeklyReportError.RATE_LIMIT -> R.string.agent_error_rate_limit
        WeeklyReportError.NETWORK -> R.string.agent_error_network
        WeeklyReportError.TIMEOUT -> R.string.agent_error_timeout
        WeeklyReportError.CONTENT_BLOCKED -> R.string.agent_error_content_blocked
        WeeklyReportError.EMPTY_RESPONSE -> R.string.agent_error_empty_response
        WeeklyReportError.BUDGET_DAILY_EXCEEDED -> R.string.agent_error_budget_daily_exceeded
        WeeklyReportError.BUDGET_MONTHLY_EXCEEDED -> R.string.agent_error_budget_monthly_exceeded
        WeeklyReportError.BUDGET_UNAVAILABLE -> R.string.agent_error_budget_unavailable
        WeeklyReportError.BUDGET_EXCEEDED -> R.string.agent_error_budget_exceeded
        WeeklyReportError.PROVIDER -> R.string.agent_error_provider
        WeeklyReportError.UNKNOWN -> R.string.agent_error_unknown
    }
}
