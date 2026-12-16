package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.ChatImage
import com.lttbdd.socialagent.core.model.ChatMessage
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.ChatRole
import com.lttbdd.socialagent.core.model.LlmProvider
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.core.model.TokenUsage
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #141: router kiểm tra request có ảnh **trước khi gửi**. Dùng adapter thật với transport giả để chứng minh
 * request bị từ chối không tạo HTTP request nào; không gọi mạng thật, không dùng key thật.
 */
class RoutingLlmClientImageTest {
    private val settings = InMemoryLlmConfiguration()
    private var keyReads = 0
    private val keys = ApiKeySource {
        keyReads++
        syntheticKey()
    }
    private val openAiTransport = FakeSseTransport(openAiFrames)
    private val geminiTransport = FakeSseTransport(geminiFrames)
    private val usage = mutableListOf<Triple<LlmTask, LlmModelConfiguration, TokenUsage>>()
    private val client = RoutingLlmClient(
        settings,
        keys,
        setOf(OpenAiClient(openAiTransport), GeminiClient(geminiTransport)),
        LlmUsageRecorder { task, configuration, tokens -> usage += Triple(task, configuration, tokens) },
    )

    private fun select(provider: LlmProvider, model: String) {
        settings.set(LlmTask.WRITE_POST, LlmModelConfiguration(provider, model))
    }

    private fun assertNoHttpRequest() {
        assertTrue(openAiTransport.requests.isEmpty())
        assertTrue(geminiTransport.requests.isEmpty())
    }

    @Test
    fun `invalid image requests fail with INVALID_REQUEST and send nothing`() = runTest {
        val invalid = mapOf(
            "ảnh ở tin SYSTEM" to ChatRequest(
                LlmTask.WRITE_POST,
                listOf(ChatMessage(ChatRole.SYSTEM, "Đọc", listOf(testImage())), ChatMessage(ChatRole.USER, "Ảnh")),
            ),
            "ảnh ở tin ASSISTANT" to ChatRequest(
                LlmTask.WRITE_POST,
                listOf(ChatMessage(ChatRole.USER, "Ảnh"), ChatMessage(ChatRole.ASSISTANT, "Đây", listOf(testImage()))),
            ),
            "task khác WRITE_POST" to imageRequest().copy(task = LlmTask.CLASSIFY_COMMENT),
            "quá 5 ảnh" to imageRequest(List(ChatImageRules.MAX_IMAGES + 1) { testImage() }),
            "ảnh quá 1 MB" to imageRequest(listOf(testImage(ChatImageRules.MAX_IMAGE_BYTES + 1))),
            "mimeType không hỗ trợ" to imageRequest(listOf(testImage(mimeType = "image/gif"))),
            "base64 hỏng" to imageRequest(listOf(ChatImage("image/png", "@@@@"))),
        )
        for (provider in listOf(LlmProvider.OPENAI, LlmProvider.GEMINI)) {
            select(provider, LlmModelCatalog.firstSuggestion(provider, LlmTask.WRITE_POST)!!)
            invalid.forEach { (case, request) ->
                val error = runCatching { client.streamChat(request).toList() }.exceptionOrNull()
                assertEquals("$provider: $case", LlmFailure.INVALID_REQUEST, (error as? LlmException)?.failure)
            }
        }

        assertNoHttpRequest()
        assertEquals(0, keyReads)
        assertTrue(usage.isEmpty())
    }

    @Test
    fun `model known not to read images fails with UNSUPPORTED_TASK and sends nothing`() = runTest {
        for ((provider, model) in listOf(
            LlmProvider.GEMINI to "gemini-3.1-flash-lite-image",
            LlmProvider.OPENAI to "gpt-image-1",
        )) {
            select(provider, model)
            expectFailure(LlmFailure.UNSUPPORTED_TASK) { client.streamChat(imageRequest()).toList() }
        }

        assertNoHttpRequest()
        assertEquals(0, keyReads)
    }

    @Test
    fun `custom model outside the catalog may still try to read images`() = runTest {
        select(LlmProvider.OPENAI, "my-custom-vision-model")

        client.streamChat(imageRequest()).toList()

        assertEquals(1, openAiTransport.requests.size)
    }

    @Test
    fun `valid OpenAI image request is sent once and records provider usage`() = runTest {
        select(LlmProvider.OPENAI, "gpt-6-luna")

        val text = client.streamChat(imageRequest()).toList().joinToString("") { it.delta }

        assertEquals("Xin chào", text)
        val content = openAiTransport.requests.single().jsonBody()["input"]!!.jsonArray[1].jsonObject["content"]!!
        assertEquals(
            listOf("input_text", "input_image"),
            content.jsonArray.map { (it.jsonObject["type"] as JsonPrimitive).content },
        )
        val (task, configuration, tokens) = usage.single()
        assertEquals(LlmTask.WRITE_POST, task)
        assertEquals(LlmModelConfiguration(LlmProvider.OPENAI, "gpt-6-luna"), configuration)
        assertEquals(12, tokens.inputTokens)
        assertEquals(5, tokens.outputTokens)
    }

    @Test
    fun `valid Gemini image request is sent once and records provider usage`() = runTest {
        select(LlmProvider.GEMINI, "gemini-2.5-flash")

        client.streamChat(imageRequest()).toList()

        val parts = geminiTransport.requests.single().jsonBody()["contents"]!!.jsonArray[0].jsonObject["parts"]!!
        assertTrue(parts.jsonArray.any { it.jsonObject.containsKey("inlineData") })
        val tokens = usage.single().third
        assertEquals(12, tokens.inputTokens)
        assertEquals(7, tokens.outputTokens)
    }

    @Test
    fun `a user message with only images counts as user input`() = runTest {
        select(LlmProvider.OPENAI, "gpt-6-luna")
        val imagesOnly = ChatRequest(
            LlmTask.WRITE_POST,
            listOf(ChatMessage(ChatRole.SYSTEM, "Đọc ảnh."), ChatMessage(ChatRole.USER, "", listOf(testImage()))),
        )

        client.streamChat(imagesOnly).toList()

        assertEquals(1, openAiTransport.requests.size)
    }

    @Test
    fun `budget cap blocks image requests before routing like any other request`() = runTest {
        select(LlmProvider.OPENAI, "gpt-6-luna")

        val blocked = BudgetLlmClient(client) { LlmBudgetDecision.DAILY_EXCEEDED }
        expectFailure(LlmFailure.BUDGET_DAILY_EXCEEDED) { blocked.streamChat(imageRequest()).toList() }
        assertNoHttpRequest()
        assertEquals(0, keyReads)

        val allowed = BudgetLlmClient(client) { LlmBudgetDecision.ALLOWED }
        allowed.streamChat(imageRequest()).toList()
        assertEquals(1, openAiTransport.requests.size)
        assertEquals(1, usage.size)
    }
}
