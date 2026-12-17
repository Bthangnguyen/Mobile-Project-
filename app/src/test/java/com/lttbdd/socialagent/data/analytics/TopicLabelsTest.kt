package com.lttbdd.socialagent.data.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #67: đọc và chuẩn hoá nhãn chủ đề AI trả về. */
class TopicLabelsTest {

    @Test
    fun `reads the topic from plain JSON`() {
        assertEquals("Mẹo marketing", TopicLabels.parse("""{"topic": "Mẹo marketing"}"""))
    }

    @Test
    fun `reads the topic from a fenced block with a preamble`() {
        val raw = "Here is the label:\n```json\n{\"topic\": \"  Tuyển   dụng  \"}\n```"

        assertEquals("Tuyển dụng", TopicLabels.parse(raw))
    }

    @Test
    fun `strips hashtags quotes and trailing punctuation`() {
        assertEquals("Sản phẩm mới", TopicLabels.normalize("#\"Sản phẩm mới.\""))
    }

    @Test
    fun `invalid JSON or missing topic gives null`() {
        assertNull(TopicLabels.parse("Topic: Marketing"))
        assertNull(TopicLabels.parse("""{"label": "Marketing"}"""))
        assertNull(TopicLabels.parse("""{"topic": 42}"""))
        assertNull(TopicLabels.parse("""{"topic": null}"""))
        assertNull(TopicLabels.parse("""{"topic": "Marketing""""))
    }

    @Test
    fun `labels longer than four words or forty characters are rejected`() {
        assertEquals("Một hai ba bốn", TopicLabels.normalize("Một hai ba bốn"))
        assertNull(TopicLabels.normalize("Một hai ba bốn năm"))
        assertNull(TopicLabels.normalize("A".repeat(TopicLabels.MAX_CHARS + 1)))
    }

    @Test
    fun `blank labels and control characters are rejected`() {
        assertNull(TopicLabels.normalize("   "))
        assertNull(TopicLabels.normalize("..."))
        assertNull(TopicLabels.normalize("Mẹo\u0000hay"))
    }

    @Test
    fun `existing label is reused when only the case differs`() {
        val existing = listOf("Tuyển dụng", "Mẹo marketing")

        assertEquals("Mẹo marketing", TopicLabels.reuseExisting("MẸO MARKETING", existing))
        assertEquals("Sự kiện", TopicLabels.reuseExisting("Sự kiện", existing))
    }
}
