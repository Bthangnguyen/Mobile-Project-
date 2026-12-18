package com.lttbdd.socialagent.data.fake

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.TokenUsage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * LLM giả: stream một câu cố định, không cần API key. Nền tảng cho chế độ Demo (F8 nâng cao).
 * Request có ảnh (Nhập từ ảnh, #59) nhận JSON mẫu đúng dạng `{title, keyPoints}`; nội dung tự nói rõ là mẫu,
 * không giả vờ đã đọc ảnh của người dùng.
 */
class FakeLlmClient(private val chunkDelayMillis: Long = 50) : LlmClient {

    override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
        val text = if (request.messages.any { it.images.isNotEmpty() }) IMAGE_NOTES_SAMPLE else TEXT_SAMPLE
        val words = text.split(" ")
        words.forEach { word ->
            delay(chunkDelayMillis)
            emit(ChatChunk("$word "))
        }
        emit(ChatChunk(delta = "", usage = TokenUsage(inputTokens = 100, outputTokens = words.size, costUsd = 0.0)))
    }

    override suspend fun classifyComment(comment: Comment): CommentCategory = when {
        comment.text.contains("?") -> CommentCategory.QUESTION
        else -> CommentCategory.PRAISE
    }

    override suspend fun draftReply(comment: Comment, postText: String): String =
        "Cảm ơn ${comment.authorName} đã quan tâm!"

    private companion object {
        const val TEXT_SAMPLE = "Đây là nội dung mẫu do Fake LLM sinh ra để dựng giao diện."

        /** Không chứa chữ nào lấy từ ảnh: chế độ Demo không gửi ảnh cho AI. */
        const val IMAGE_NOTES_SAMPLE = "{\"title\": \"Ghi chú mẫu của chế độ Demo\", \"keyPoints\": [" +
            "\"Chế độ Demo không gửi ảnh cho AI nên đây là nội dung mẫu, không phải chữ trong ảnh của bạn.\", " +
            "\"Tắt chế độ Demo và cấu hình model đọc được ảnh để đọc ảnh thật.\", " +
            "\"Chỗ AI không đọc rõ sẽ được đánh dấu [không rõ].\"]}"
    }
}
