package com.lttbdd.socialagent.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** Mã lỗi nội bộ để tầng UI ánh xạ resource; không chứa body, URL, prompt hoặc key. */
enum class LlmFailure {
    MISSING_CONFIGURATION,
    MISSING_API_KEY,
    UNSUPPORTED_PROVIDER,
    UNSUPPORTED_TASK,
    INVALID_REQUEST,
    AUTHENTICATION,
    PERMISSION,
    RATE_LIMIT,
    SERVER,
    HTTP,
    NETWORK,
    TIMEOUT,
    INVALID_RESPONSE,
    INCOMPLETE_RESPONSE,
    CONTENT_BLOCKED,
    EMPTY_RESPONSE,
    PROVIDER,

    /** Mã lỗi lạ hoặc chưa xác định nguyên nhân: không tự fallback để tránh gửi lại prompt đã bị chặn. */
    UNCLASSIFIED,

    /** Đã chạm trần chi phí ngày hoặc tháng (#71): không gửi request, không tự thử lại. */
    BUDGET_EXCEEDED,

    /** Đã chạm trần chi phí ngày (#71). */
    BUDGET_DAILY_EXCEEDED,

    /** Đã chạm trần chi phí tháng (#71). */
    BUDGET_MONTHLY_EXCEEDED,

    /** Không đọc được cấu hình trần ngân sách (#71): tạm dừng lượt gọi tốn phí. */
    BUDGET_UNAVAILABLE,
}

/** Không đính kèm exception gốc vì nhà cung cấp/transport có thể đưa key vào message. */
class LlmException(
    val failure: LlmFailure,
    val httpStatus: Int? = null,
) : Exception(failure.name)

/** Mã lỗi cho thấy nhà cung cấp chặn nội dung/chính sách (không bao giờ được gửi lại sang nhà cung cấp phụ). */
internal fun isContentPolicyCode(code: String): Boolean =
    code == "invalid_prompt" ||
        code == "content_filter" ||
        code.endsWith("_policy") ||
        code.endsWith("_policy_violation")

/**
 * Ánh xạ phản hồi HTTP lỗi trước khi mở stream. Kiểm tra mã lỗi trong body JSON (nếu có) trước khi rơi về
 * mã HTTP thuần để các lỗi chặn nội dung trả về HTTP 403 (ví dụ `misalignment_policy_violation` của OpenAI)
 * không bị nhầm thành [LlmFailure.PERMISSION] rồi fallback sang nhà cung cấp phụ. Không lưu/log nội dung body.
 */
internal fun httpFailure(status: Int, errorBody: String? = null): LlmException {
    val errorCode = extractErrorCode(errorBody)
    val failure = when {
        errorCode != null && isContentPolicyCode(errorCode) -> LlmFailure.CONTENT_BLOCKED
        status == 401 -> LlmFailure.AUTHENTICATION
        status == 403 -> LlmFailure.PERMISSION
        status == 429 -> LlmFailure.RATE_LIMIT
        status in 500..599 -> LlmFailure.SERVER
        else -> LlmFailure.HTTP
    }
    return LlmException(failure = failure, httpStatus = status)
}

private fun extractErrorCode(errorBody: String?): String? {
    if (errorBody.isNullOrBlank()) return null
    val root = runCatching { Json.parseToJsonElement(errorBody).jsonObject }.getOrNull() ?: return null
    val errorObj = root["error"] as? JsonObject ?: root
    val code = errorObj["code"] as? JsonPrimitive ?: return null
    return if (code.isString) code.contentOrNull else null
}
