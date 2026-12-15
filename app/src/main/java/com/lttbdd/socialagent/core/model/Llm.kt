package com.lttbdd.socialagent.core.model

enum class LlmProvider { OPENAI, ANTHROPIC, GEMINI, OPENROUTER }

/** Loại việc — người dùng chọn model riêng cho từng loại (F8). */
enum class LlmTask { WRITE_POST, CLASSIFY_COMMENT, GENERATE_IMAGE }

enum class ChatRole { SYSTEM, USER, ASSISTANT }

/**
 * Ảnh gửi kèm tin nhắn để model đọc (#141, phục vụ #59). Bên gọi đã thu nhỏ ảnh và xóa EXIF trước khi tạo.
 * Lưu base64 dạng String để data class so sánh theo giá trị (ByteArray chỉ so sánh tham chiếu).
 */
data class ChatImage(
    /** `image/jpeg`, `image/png` hoặc `image/webp`. */
    val mimeType: String,
    /** Base64 chuẩn (RFC 4648, có padding, không xuống dòng), không kèm tiền tố `data:`. */
    val base64Data: String,
) {
    /** Không in dữ liệu ảnh ra log: chỉ in loại ảnh và độ dài. */
    override fun toString(): String = "ChatImage(mimeType=$mimeType, length=${base64Data.length})"
}

data class ChatMessage(
    val role: ChatRole,
    val content: String,
    /** Chỉ tin USER được kèm ảnh (#141). Mặc định rỗng nên mọi chỗ gọi hiện có không phải sửa. */
    val images: List<ChatImage> = emptyList(),
)

data class ChatRequest(
    val task: LlmTask,
    val messages: List<ChatMessage>,
    val temperature: Double = 0.7,
)

data class TokenUsage(
    val inputTokens: Int,
    val outputTokens: Int,
    val costUsd: Double,
) {
    operator fun plus(other: TokenUsage) = TokenUsage(
        inputTokens = inputTokens + other.inputTokens,
        outputTokens = outputTokens + other.outputTokens,
        costUsd = costUsd + other.costUsd,
    )

    companion object {
        val ZERO = TokenUsage(0, 0, 0.0)
    }
}

/** Một mẩu trả về khi stream. Mẩu cuối cùng có [usage] khác null. */
data class ChatChunk(val delta: String, val usage: TokenUsage? = null)
