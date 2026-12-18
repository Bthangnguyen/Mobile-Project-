package com.lttbdd.socialagent.data.imageinput

import com.lttbdd.socialagent.core.model.ChatImage
import com.lttbdd.socialagent.core.model.LlmProvider
import com.lttbdd.socialagent.data.ai.FakeSseTransport
import com.lttbdd.socialagent.data.ai.GeminiClient
import com.lttbdd.socialagent.data.ai.LlmModelConfiguration
import com.lttbdd.socialagent.data.ai.OpenAiClient
import com.lttbdd.socialagent.data.ai.geminiFrames
import com.lttbdd.socialagent.data.ai.jsonBody
import com.lttbdd.socialagent.data.ai.openAiFrames
import com.lttbdd.socialagent.data.ai.syntheticKey
import java.util.Base64
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Request đọc ảnh của #59 đi qua adapter OpenAI và Gemini (hợp đồng #141) với transport giả:
 * không gọi mạng, key là chuỗi ngẫu nhiên.
 */
class ImageNotesProviderRequestTest {

    private val first = ChatImage("image/jpeg", Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4)))
    private val second = ChatImage("image/jpeg", Base64.getEncoder().encodeToString(byteArrayOf(5, 6, 7, 8, 9)))
    private val request = ImageNotesPrompt.request(listOf(first, second))

    @Test
    fun `OpenAI nhận chỉ thị ở tin hệ thống và hai ảnh dạng data URL theo đúng thứ tự`() = runTest {
        val transport = FakeSseTransport(openAiFrames)
        OpenAiClient(transport).streamChat(
            request,
            LlmModelConfiguration(LlmProvider.OPENAI, "gpt-6-luna"),
            syntheticKey(),
        ).toList()

        val body = transport.requests.single().jsonBody()
        assertEquals("gpt-6-luna", body["model"]!!.jsonPrimitive.content)
        val input = body["input"]!!.jsonArray
        assertTrue(input[0].jsonObject["content"]!!.jsonPrimitive.content.contains("[không rõ]"))
        val parts = input[1].jsonObject["content"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("input_text", "input_image", "input_image"), parts.map { it.type() })
        assertEquals("data:image/jpeg;base64,${first.base64Data}", parts[1]["image_url"]!!.jsonPrimitive.content)
        assertEquals("data:image/jpeg;base64,${second.base64Data}", parts[2]["image_url"]!!.jsonPrimitive.content)
        assertFalse("Body không được chứa dữ liệu ảnh ở tin hệ thống", input[0].toString().contains(first.base64Data))
    }

    @Test
    fun `Gemini nhận chỉ thị hệ thống riêng và hai ảnh dạng inlineData theo đúng thứ tự`() = runTest {
        val transport = FakeSseTransport(geminiFrames)
        GeminiClient(transport).streamChat(
            request,
            LlmModelConfiguration(LlmProvider.GEMINI, "gemini-2.5-flash"),
            syntheticKey(),
        ).toList()

        val body = transport.requests.single().jsonBody()
        assertTrue(body.toString().contains("[không rõ]"))
        val contents = body["contents"]!!.jsonArray
        assertEquals(1, contents.size)
        val parts = contents[0].jsonObject["parts"]!!.jsonArray.map { it.jsonObject }
        assertTrue(parts[0].containsKey("text"))
        assertEquals(
            listOf(first.base64Data, second.base64Data),
            parts.drop(1).map { it["inlineData"]!!.jsonObject["data"]!!.jsonPrimitive.content },
        )
        assertEquals(
            listOf("image/jpeg", "image/jpeg"),
            parts.drop(1).map { it["inlineData"]!!.jsonObject["mimeType"]!!.jsonPrimitive.content },
        )
    }

    private fun JsonObject.type(): String = this["type"]!!.jsonPrimitive.content
}
