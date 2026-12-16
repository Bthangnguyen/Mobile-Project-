package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.ChatMessage
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.ChatRole
import com.lttbdd.socialagent.core.model.LlmProvider
import com.lttbdd.socialagent.core.model.LlmTask
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #141: request **không có ảnh** phải giữ nguyên body từng byte như trước khi thêm ảnh vào `ChatMessage`.
 * Chuỗi mong đợi được chụp từ adapter trên `main` trước khi đổi. Test này hỏng nghĩa là request chữ của mọi
 * tính năng đang chạy (viết bài, phân loại, trả lời comment) đã bị thay đổi.
 */
class TextOnlyRequestBodyTest {
    /** Có đủ ba vai, dấu ngoặc kép, xuống dòng, tiếng Việt và tin USER rỗng để bắt mọi thay đổi cách mã hóa. */
    private val request = ChatRequest(
        LlmTask.WRITE_POST,
        listOf(
            ChatMessage(ChatRole.SYSTEM, "Viết bài \"ngắn\"."),
            ChatMessage(ChatRole.USER, "Chủ đề:\nAI"),
            ChatMessage(ChatRole.ASSISTANT, "Dàn ý"),
            ChatMessage(ChatRole.USER, ""),
        ),
        temperature = 0.3,
    )

    @Test
    fun `OpenAI text-only request body is unchanged`() = runTest {
        val transport = FakeSseTransport(openAiFrames)

        OpenAiClient(transport).streamChat(
            request,
            LlmModelConfiguration(LlmProvider.OPENAI, "gpt-6-luna"),
            syntheticKey(),
        ).toList()

        assertEquals(
            """{"model":"gpt-6-luna","stream":true,"store":false,"temperature":0.3,"input":[""" +
                """{"role":"system","content":"Viết bài \"ngắn\"."},""" +
                """{"role":"user","content":"Chủ đề:\nAI"},""" +
                """{"role":"assistant","content":"Dàn ý"},""" +
                """{"role":"user","content":""}]}""",
            transport.requests.single().rawBody(),
        )
    }

    @Test
    fun `Gemini text-only request body is unchanged`() = runTest {
        val transport = FakeSseTransport(geminiFrames)

        GeminiClient(transport).streamChat(
            request,
            LlmModelConfiguration(LlmProvider.GEMINI, "gemini-2.5-flash"),
            syntheticKey(),
        ).toList()

        assertEquals(
            """{"systemInstruction":{"parts":[{"text":"Viết bài \"ngắn\"."}]},"contents":[""" +
                """{"role":"user","parts":[{"text":"Chủ đề:\nAI"}]},""" +
                """{"role":"model","parts":[{"text":"Dàn ý"}]},""" +
                """{"role":"user","parts":[{"text":""}]}],""" +
                """"generationConfig":{"candidateCount":1,"temperature":0.3}}""",
            transport.requests.single().rawBody(),
        )
    }

    private fun Request.rawBody(): String = Buffer().also { requireNotNull(body).writeTo(it) }.readUtf8()
}
