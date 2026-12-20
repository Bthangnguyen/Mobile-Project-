package com.lttbdd.socialagent.data.fake

import com.lttbdd.socialagent.core.model.ChatImage
import com.lttbdd.socialagent.core.model.ChatMessage
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.ChatRole
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.data.imageinput.ImageNotesParser
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/** LLM giả của chế độ Demo với request có ảnh (#59): trả JSON mẫu đúng dạng, tự nói rõ là nội dung mẫu. */
class FakeLlmClientImageNotesTest {

    private fun request(images: List<ChatImage>) = ChatRequest(
        task = LlmTask.WRITE_POST,
        messages = listOf(ChatMessage(ChatRole.SYSTEM, "Đọc ảnh."), ChatMessage(ChatRole.USER, "{}", images)),
    )

    @Test
    fun `request có ảnh nhận JSON mẫu mà parser chấp nhận`() = runTest {
        val text = FakeLlmClient(chunkDelayMillis = 0)
            .streamChat(request(listOf(ChatImage("image/jpeg", "AAAA"))))
            .toList()
            .joinToString("") { it.delta }

        val notes = ImageNotesParser.parse(text)

        assertTrue(notes.title.contains("Demo"))
        assertTrue(notes.keyPoints.first().contains("không phải chữ trong ảnh của bạn"))
    }

    @Test
    fun `request không có ảnh vẫn nhận bài mẫu thường, không phải JSON ghi chú ảnh`() = runTest {
        val text = FakeLlmClient(chunkDelayMillis = 0).streamChat(request(emptyList())).toList()
            .joinToString("") { it.delta }

        assertTrue(text.isNotBlank())
        assertTrue(!text.contains("Ghi chú mẫu của chế độ Demo"))
        assertTrue(!text.trimStart().startsWith("{"))
    }
}
