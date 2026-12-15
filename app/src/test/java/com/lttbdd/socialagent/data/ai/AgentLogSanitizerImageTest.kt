package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.AgentStep
import com.lttbdd.socialagent.core.model.ChannelType
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #141: nhật ký agent chỉ ghi vị trí ảnh `[ảnh n]`, không bao giờ ghi dữ liệu base64 của ảnh. */
class AgentLogSanitizerImageTest {
    private val base64 = Base64.getEncoder().encodeToString(ByteArray(600) { it.toByte() })

    @Test
    fun `image data URLs become numbered placeholders`() {
        val raw = "Slide: data:image/png;base64,$base64 và data:image/jpeg;base64,$base64 hết."

        assertEquals("Slide: [ảnh 1] và [ảnh 2] hết.", AgentLogSanitizer.sanitizeText(raw))
    }

    @Test
    fun `long raw base64 without a data URL prefix is removed too`() {
        assertEquals("Ảnh: [ảnh 1]", AgentLogSanitizer.sanitizeText("Ảnh: $base64"))
    }

    @Test
    fun `ordinary text, links, hashes and secrets keep their previous handling`() {
        val text = "Bài về AI https://example.com/blog/2026/12/ai-agent?id=abc123 #AI " +
            "sha256 a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"
        assertEquals(text, AgentLogSanitizer.sanitizeText(text))
        assertEquals("Header [REDACTED]", AgentLogSanitizer.sanitizeText("Header Bearer abcdefgh12345678"))
    }

    @Test
    fun `sanitized run log never contains image data`() {
        val log = AgentRunLog(
            id = "run",
            topicId = "topic",
            topic = "Slide",
            channel = ChannelType.LINKEDIN,
            sharedBriefSummary = "data:image/webp;base64,$base64",
            startedAtMillis = 0,
            steps = listOf(
                AgentStepLogEntry(
                    step = AgentStep.DRAFT,
                    status = AgentStepStatus.SUCCEEDED,
                    prompt = "Ảnh: data:image/png;base64,$base64",
                    output = "Bài viết",
                    startedAtMillis = 0,
                ),
            ),
        )

        val sanitized = AgentLogSanitizer.sanitizeRunLog(log)

        assertFalse(sanitized.toString().contains(base64.take(32)))
        assertEquals("[ảnh 1]", sanitized.sharedBriefSummary)
        assertTrue(sanitized.steps.single().prompt.endsWith("[ảnh 1]"))
    }
}
