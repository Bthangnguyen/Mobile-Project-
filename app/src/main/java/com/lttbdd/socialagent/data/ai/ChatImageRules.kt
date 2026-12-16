package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.ChatImage
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.ChatRole
import com.lttbdd.socialagent.core.model.LlmTask
import java.util.Base64

/**
 * Giới hạn ảnh gửi kèm request (#141). `RoutingLlmClient` kiểm tra **trước khi gửi**: request sai không rời máy,
 * không tốn phí và không bị nhà cung cấp từ chối sau khi đã tải ảnh lên.
 */
internal object ChatImageRules {
    /** Tổng số ảnh tối đa trong một request (đủ cho vài slide, giữ request dưới giới hạn kích thước của API). */
    const val MAX_IMAGES = 5

    /** Kích thước tối đa của một ảnh sau khi giải mã base64 (1 MiB). Bên gọi đã thu nhỏ và nén ảnh. */
    const val MAX_IMAGE_BYTES = 1024 * 1024

    val SUPPORTED_MIME_TYPES: Set<String> = setOf("image/jpeg", "image/png", "image/webp")

    /** Số ký tự base64 (có padding) của ảnh [MAX_IMAGE_BYTES] byte: chặn chuỗi quá dài trước khi giải mã. */
    private const val MAX_BASE64_CHARS = (MAX_IMAGE_BYTES + 2) / 3 * 4

    /**
     * `true` khi request không có ảnh, hoặc mọi ảnh đều hợp lệ: chỉ nằm ở tin `USER`, task là
     * [LlmTask.WRITE_POST], tối đa [MAX_IMAGES] ảnh, mỗi ảnh tối đa [MAX_IMAGE_BYTES] byte, đúng loại và base64 hợp lệ.
     */
    fun isValid(request: ChatRequest): Boolean {
        val images = request.messages.flatMap { it.images }
        if (images.isEmpty()) return true
        if (request.task != LlmTask.WRITE_POST) return false
        if (request.messages.any { it.images.isNotEmpty() && it.role != ChatRole.USER }) return false
        if (images.size > MAX_IMAGES) return false
        return images.all(::isValidImage)
    }

    private fun isValidImage(image: ChatImage): Boolean {
        if (image.mimeType !in SUPPORTED_MIME_TYPES) return false
        val data = image.base64Data
        // Bắt buộc có padding để chuỗi gửi đi là base64 chuẩn mà cả hai nhà cung cấp đều nhận.
        if (data.isEmpty() || data.length > MAX_BASE64_CHARS || data.length % 4 != 0) return false
        val bytes = try {
            Base64.getDecoder().decode(data)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return bytes.isNotEmpty() && bytes.size <= MAX_IMAGE_BYTES
    }
}

/** Request có kèm ít nhất một ảnh (#141). */
internal fun ChatRequest.hasImages(): Boolean = messages.any { it.images.isNotEmpty() }
