package com.lttbdd.socialagent.feature.review

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftParagraphEditorTest {

    @Test
    fun `splitParagraphs returns empty list for blank text`() {
        assertTrue(DraftParagraphEditor.splitParagraphs("").isEmpty())
        assertTrue(DraftParagraphEditor.splitParagraphs("   \n\n  ").isEmpty())
    }

    @Test
    fun `splitParagraphs splits blocks separated by blank lines with exact offsets`() {
        val text = "Đoạn 1 dòng A\nĐoạn 1 dòng B\n\nĐoạn 2 ở giữa.\n\n\nĐoạn 3 kết bài."

        val paragraphs = DraftParagraphEditor.splitParagraphs(text)

        assertEquals(3, paragraphs.size)
        assertEquals("Đoạn 1 dòng A\nĐoạn 1 dòng B", paragraphs[0].text)
        assertEquals("Đoạn 2 ở giữa.", paragraphs[1].text)
        assertEquals("Đoạn 3 kết bài.", paragraphs[2].text)
        paragraphs.forEach { p ->
            assertEquals(p.text, text.substring(p.startOffset, p.endOffset))
        }
    }

    @Test
    fun `replaceParagraph replaces only target paragraph and preserves other paragraphs`() {
        val original = "Hook cũ.\n\nThân bài quan trọng.\n\nCTA giữ nguyên."
        val paragraphs = DraftParagraphEditor.splitParagraphs(original)

        val updatedMiddle = DraftParagraphEditor.replaceParagraph(
            originalText = original,
            target = paragraphs[1],
            rewrittenParagraph = "  Thân bài đã rút gọn.  ",
        )

        assertEquals("Hook cũ.\n\nThân bài đã rút gọn.\n\nCTA giữ nguyên.", updatedMiddle)
    }

    @Test
    fun `replaceParagraph returns null when replacement is blank or offsets no longer match`() {
        val original = "Đoạn 1.\n\nĐoạn 2."
        val paragraphs = DraftParagraphEditor.splitParagraphs(original)

        assertNull(DraftParagraphEditor.replaceParagraph(original, paragraphs[0], "   "))
        assertNull(DraftParagraphEditor.replaceParagraph("Nội dung đã đổi khác.", paragraphs[1], "Đoạn mới"))
    }
}
