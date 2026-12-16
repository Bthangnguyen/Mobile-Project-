package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.ChatMessage
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.ChatRole
import com.lttbdd.socialagent.core.model.LlmProvider
import com.lttbdd.socialagent.core.model.LlmTask
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

/** #141: định dạng ảnh trong body request của từng nhà cung cấp, dùng transport giả. */
class ProviderAdaptersImageTest {
    private val png = testImage(mimeType = "image/png")
    private val jpeg = testImage(bytes = 9, mimeType = "image/jpeg")

    /** Tin có ảnh đứng giữa các tin chữ để thấy tin chữ vẫn giữ dạng cũ trong cùng request. */
    private val request = ChatRequest(
        LlmTask.WRITE_POST,
        listOf(
            ChatMessage(ChatRole.SYSTEM, "Đọc ảnh."),
            ChatMessage(ChatRole.USER, "Trích ý chính", listOf(png, jpeg)),
            ChatMessage(ChatRole.ASSISTANT, "Đã đọc"),
        ),
    )

    @Test
    fun `OpenAI sends images as input_image data URLs after input_text`() = runTest {
        val input = openAiInput(request)

        assertEquals(JsonPrimitive("Đọc ảnh."), input[0].jsonObject["content"])
        assertEquals(
            buildJsonArray {
                add(buildJsonObject {
                    put("type", "input_text")
                    put("text", "Trích ý chính")
                })
                add(buildJsonObject {
                    put("type", "input_image")
                    put("image_url", "data:image/png;base64,${png.base64Data}")
                })
                add(buildJsonObject {
                    put("type", "input_image")
                    put("image_url", "data:image/jpeg;base64,${jpeg.base64Data}")
                })
            },
            input[1].jsonObject["content"],
        )
        assertEquals("user", (input[1].jsonObject["role"] as JsonPrimitive).content)
        assertEquals(JsonPrimitive("Đã đọc"), input[2].jsonObject["content"])
    }

    @Test
    fun `Gemini adds inlineData parts after the text part`() = runTest {
        val contents = geminiContents(request)

        assertEquals(
            buildJsonArray {
                add(buildJsonObject { put("text", "Trích ý chính") })
                add(inlineData("image/png", png.base64Data))
                add(inlineData("image/jpeg", jpeg.base64Data))
            },
            contents[0].jsonObject["parts"],
        )
        assertEquals(
            buildJsonArray { add(buildJsonObject { put("text", "Đã đọc") }) },
            contents[1].jsonObject["parts"],
        )
    }

    @Test
    fun `a user message with only images sends no empty text part`() = runTest {
        val imagesOnly = ChatRequest(
            LlmTask.WRITE_POST,
            listOf(ChatMessage(ChatRole.SYSTEM, "Đọc ảnh."), ChatMessage(ChatRole.USER, "", listOf(png))),
        )

        val openAiParts = openAiInput(imagesOnly)[1].jsonObject["content"]!!.jsonArray
        assertEquals(listOf("input_image"), openAiParts.map { (it.jsonObject["type"] as JsonPrimitive).content })

        val geminiParts = geminiContents(imagesOnly)[0].jsonObject["parts"]!!.jsonArray
        assertEquals(listOf(inlineData("image/png", png.base64Data)), geminiParts.toList())
    }

    private suspend fun openAiInput(request: ChatRequest): JsonArray {
        val transport = FakeSseTransport(openAiFrames)
        OpenAiClient(transport).streamChat(
            request,
            LlmModelConfiguration(LlmProvider.OPENAI, "gpt-6-luna"),
            syntheticKey(),
        ).toList()
        return transport.requests.single().jsonBody()["input"]!!.jsonArray
    }

    private suspend fun geminiContents(request: ChatRequest): JsonArray {
        val transport = FakeSseTransport(geminiFrames)
        GeminiClient(transport).streamChat(
            request,
            LlmModelConfiguration(LlmProvider.GEMINI, "gemini-2.5-flash"),
            syntheticKey(),
        ).toList()
        return transport.requests.single().jsonBody()["contents"]!!.jsonArray
    }

    private fun inlineData(mimeType: String, data: String): JsonObject = buildJsonObject {
        put("inlineData", buildJsonObject {
            put("mimeType", mimeType)
            put("data", data)
        })
    }
}
