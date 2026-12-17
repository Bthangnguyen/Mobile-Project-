package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.core.model.SourceArticle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceCitationTest {

    private val source = SourceArticle(
        url = "https://www.example.com/blog/ai-agent",
        title = "Năm bài học khi xây AI agent",
        siteName = "Example Blog",
        text = "Nội dung bài.",
    )

    @Test
    fun `dòng nguồn theo ngôn ngữ bài viết, có tên bài, tên trang và link`() {
        assertEquals(
            "Nguồn: Năm bài học khi xây AI agent (Example Blog) - https://www.example.com/blog/ai-agent",
            SourceCitation.line(source, ContentLanguage.VI),
        )
        assertEquals(
            "Source: Năm bài học khi xây AI agent (Example Blog) - https://www.example.com/blog/ai-agent",
            SourceCitation.line(source, ContentLanguage.EN),
        )
    }

    @Test
    fun `không lặp tên trang khi tiêu đề đã có tên trang, tiêu đề quá dài bị cắt`() {
        val withSiteInTitle = source.copy(title = "Năm bài học - Example Blog")
        assertEquals(
            "Nguồn: Năm bài học - Example Blog - https://www.example.com/blog/ai-agent",
            SourceCitation.line(withSiteInTitle, ContentLanguage.VI),
        )

        val longTitle = source.copy(title = "a".repeat(400), siteName = "")
        val line = SourceCitation.line(longTitle, ContentLanguage.EN)
        assertTrue(line.contains("a".repeat(149) + "…"))
        assertFalse(line.contains("a".repeat(150)))
    }

    @Test
    fun `nhận ra link nguồn đã có dù khác http, www hoặc dấu gạch cuối`() {
        assertTrue(SourceCitation.hasCitation("Đọc thêm: https://www.example.com/blog/ai-agent", source))
        assertTrue(SourceCitation.hasCitation("Đọc thêm: http://example.com/blog/ai-agent/", source))
        assertTrue(SourceCitation.hasCitation("Xem EXAMPLE.COM/blog/ai-agent nhé", source))
        assertFalse(SourceCitation.hasCitation("Bài không có link", source))
        assertFalse(SourceCitation.hasCitation("https://example.com/blog/khac", source))
    }

    @Test
    fun `ensure thêm dòng nguồn khi thiếu và không thêm trùng`() {
        val post = "Bài chia sẻ về AI agent.\n#AI  \n"
        val withCitation = SourceCitation.ensure(post, source, ContentLanguage.VI)
        assertEquals(
            "Bài chia sẻ về AI agent.\n#AI\n\n" + SourceCitation.line(source, ContentLanguage.VI),
            withCitation,
        )
        assertEquals(withCitation, SourceCitation.ensure(withCitation, source, ContentLanguage.VI))

        val llmCited = "Bài chia sẻ.\n\nSource: https://example.com/blog/ai-agent"
        assertEquals(llmCited, SourceCitation.ensure(llmCited, source, ContentLanguage.VI))
    }

    @Test
    fun `ensure giữ nguyên bài khi không có bài nguồn`() {
        assertEquals("Bài thường.", SourceCitation.ensure("Bài thường.", null, ContentLanguage.VI))
    }

    @Test
    fun `promptContent cắt ở ranh giới đoạn và giữ nguyên nội dung ngắn`() {
        assertEquals("ngắn", SourceCitation.promptContent("ngắn", maxChars = 10))

        val text = "a".repeat(60) + "\n\n" + "b".repeat(60)
        assertEquals("a".repeat(60) + "\n…", SourceCitation.promptContent(text, maxChars = 100))

        // Không có ranh giới đoạn đủ xa thì cắt cứng.
        assertEquals("c".repeat(100) + "\n…", SourceCitation.promptContent("c".repeat(300), maxChars = 100))
    }

    @Test
    fun `đếm số câu liên tiếp bị chép nguyên văn, bỏ qua hoa thường, ngoặc kép và câu ngắn`() {
        val sourceText = "Câu thứ nhất nói về mục tiêu rõ ràng. Câu thứ hai nói về công cụ phù hợp. " +
            "Câu thứ ba nói về việc duyệt bài. Ok. Câu thứ tư nói về đo lường kết quả."

        assertEquals(0, SourceCitation.longestCopiedRun("Bài viết bằng lời của agent.", sourceText))

        val twoQuoted = "Tác giả viết: “Câu thứ nhất nói về mục tiêu rõ ràng. CÂU THỨ HAI nói về công cụ phù hợp.”"
        assertEquals(2, SourceCitation.longestCopiedRun(twoQuoted, sourceText))

        val threeCopied = "Câu thứ hai nói về công cụ phù hợp.\nCâu thứ ba nói về việc duyệt bài.\n" +
            "Câu thứ tư nói về đo lường kết quả."
        // "Ok." quá ngắn nên không ngắt chuỗi câu chép.
        assertEquals(3, SourceCitation.longestCopiedRun(threeCopied, sourceText))

        val separated = "Câu thứ nhất nói về mục tiêu rõ ràng. Câu thứ ba nói về việc duyệt bài."
        assertEquals(1, SourceCitation.longestCopiedRun(separated, sourceText))
    }
}
