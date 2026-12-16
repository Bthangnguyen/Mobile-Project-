package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.ChatImage
import com.lttbdd.socialagent.core.model.ChatMessage
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.ChatRole
import com.lttbdd.socialagent.core.model.LlmTask
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #141: giới hạn ảnh kiểm tra trước khi gửi. Hàm thuần, không gọi mạng. */
class ChatImageRulesTest {
    @Test
    fun `requests without images are unaffected whatever the task`() {
        for (task in LlmTask.entries) {
            assertTrue(task.name, ChatImageRules.isValid(chatRequest(task)))
        }
    }

    @Test
    fun `jpeg png and webp on a user message for writing are accepted`() {
        val images = listOf("image/jpeg", "image/png", "image/webp").map { testImage(mimeType = it) }

        assertTrue(ChatImageRules.isValid(imageRequest(images)))
    }

    @Test
    fun `at most five images per request counting every user message`() {
        val five = List(ChatImageRules.MAX_IMAGES) { testImage() }
        assertTrue(ChatImageRules.isValid(imageRequest(five)))
        assertFalse(ChatImageRules.isValid(imageRequest(five + testImage())))

        val splitAcrossMessages = ChatRequest(
            LlmTask.WRITE_POST,
            listOf(
                ChatMessage(ChatRole.USER, "Slide 1-3", List(3) { testImage() }),
                ChatMessage(ChatRole.USER, "Slide 4-6", List(3) { testImage() }),
            ),
        )
        assertFalse(ChatImageRules.isValid(splitAcrossMessages))
    }

    @Test
    fun `an image of exactly one MiB is accepted and one byte more is rejected`() {
        assertTrue(ChatImageRules.isValid(imageRequest(listOf(testImage(ChatImageRules.MAX_IMAGE_BYTES)))))
        assertFalse(ChatImageRules.isValid(imageRequest(listOf(testImage(ChatImageRules.MAX_IMAGE_BYTES + 1)))))
    }

    @Test
    fun `unsupported mime types are rejected`() {
        for (mime in listOf("image/gif", "image/svg+xml", "application/pdf", "IMAGE/PNG", "image/jpg", "")) {
            assertFalse(mime, ChatImageRules.isValid(imageRequest(listOf(testImage(mimeType = mime)))))
        }
    }

    @Test
    fun `empty or malformed base64 is rejected`() {
        val valid = testImage().base64Data
        val malformed = listOf(
            "",
            "@@@@",
            "AAAA\nAAA",
            valid.dropLast(1),
            valid.trimEnd('='),
            "data:image/png;base64,$valid",
        )
        for (data in malformed) {
            assertFalse(data, ChatImageRules.isValid(imageRequest(listOf(ChatImage("image/png", data)))))
        }
    }

    @Test
    fun `images are only allowed on user messages`() {
        for (role in listOf(ChatRole.SYSTEM, ChatRole.ASSISTANT)) {
            val request = ChatRequest(
                LlmTask.WRITE_POST,
                listOf(ChatMessage(role, "Ảnh", listOf(testImage())), ChatMessage(ChatRole.USER, "Đọc giúp")),
            )
            assertFalse(role.name, ChatImageRules.isValid(request))
        }
    }

    @Test
    fun `images are only allowed for the writing task`() {
        for (task in LlmTask.entries - LlmTask.WRITE_POST) {
            assertFalse(task.name, ChatImageRules.isValid(imageRequest().copy(task = task)))
        }
    }

    @Test
    fun `hasImages detects images on any message`() {
        assertFalse(chatRequest().hasImages())
        assertTrue(imageRequest().hasImages())
    }
}
