package com.lttbdd.socialagent.core.model

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** #141: hợp đồng ảnh kèm `ChatMessage` chỉ thêm field có mặc định và không làm lộ dữ liệu ảnh khi in ra log. */
class ChatImageTest {
    private val data = Base64.getEncoder().encodeToString(ByteArray(300) { it.toByte() })
    private val image = ChatImage("image/jpeg", data)

    @Test
    fun `toString shows only the type and length, never the image data`() {
        assertEquals("ChatImage(mimeType=image/jpeg, length=${data.length})", image.toString())
    }

    @Test
    fun `messages and requests printed for Logcat never contain image data`() {
        val message = ChatMessage(ChatRole.USER, "Đọc slide", listOf(image, image))
        val request = ChatRequest(LlmTask.WRITE_POST, listOf(message))

        for (printed in listOf(message.toString(), request.toString(), listOf(request).toString())) {
            assertFalse(printed.contains(data.take(32)))
        }
    }

    @Test
    fun `existing two-argument messages keep working with no images`() {
        val message = ChatMessage(ChatRole.USER, "Xin chào")
        val (role, content) = message

        assertEquals(emptyList<ChatImage>(), message.images)
        assertEquals(ChatRole.USER, role)
        assertEquals("Xin chào", content)
    }

    @Test
    fun `images compare by value so equal requests stay equal`() {
        val copy = ChatImage("image/jpeg", String(data.toCharArray()))

        assertEquals(image, copy)
        assertEquals(image.hashCode(), copy.hashCode())
        assertEquals(
            ChatMessage(ChatRole.USER, "Đọc", listOf(image)),
            ChatMessage(ChatRole.USER, "Đọc", listOf(copy)),
        )
        assertNotEquals(ChatMessage(ChatRole.USER, "Đọc", listOf(image)), ChatMessage(ChatRole.USER, "Đọc"))
    }
}
