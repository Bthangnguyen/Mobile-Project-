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
    fun `so link chính xác - bỏ qua http https, www, hoa thường ở host, dấu gạch cuối và phần #`() {
        val url = "https://www.example.com/blog/ai-agent"
        assertTrue(SourceCitation.isSameUrl(url, "https://www.example.com/blog/ai-agent"))
        assertTrue(SourceCitation.isSameUrl(url, "http://example.com/blog/ai-agent/"))
        assertTrue(SourceCitation.isSameUrl(url, "https://EXAMPLE.com/blog/ai-agent#binh-luan"))
        assertTrue(SourceCitation.isSameUrl(url, "https://example.com:443/blog/ai-agent"))
    }

    @Test
    fun `link cùng tiền tố, khác đường dẫn, query, cổng hoặc domain giả không tính là link nguồn`() {
        val url = "https://example.com/blog/ai"
        listOf(
            "https://example.com/blog/ai-agent",
            "https://example.com/blog/ai-2026",
            "https://example.com/blog/ai/phan-2",
            "https://example.com/blog/AI",
            "https://example.com/blog/ai?page=2",
            "https://example.com:8443/blog/ai",
            "https://notexample.com/blog/ai",
            "https://example.com.evil.net/blog/ai",
            "https://evil.net/https://example.com/blog/ai",
            "https://user:pass@example.com/blog/ai",
            "example.com/blog/ai",
            "",
        ).forEach { other -> assertFalse(other, SourceCitation.isSameUrl(url, other)) }
        assertTrue(SourceCitation.isSameUrl("https://example.com/a?id=1", "https://example.com/a?id=1"))
    }

    @Test
    fun `chỉ tính là đã ghi nguồn khi dòng cuối có tên bài, tên trang và đúng link`() {
        val full = SourceCitation.line(source, ContentLanguage.VI)
        assertTrue(SourceCitation.hasCitation("Bài chia sẻ.\n\n$full\n", source))
        assertTrue(SourceCitation.hasCitation("Bài.\n\n" + SourceCitation.line(source, ContentLanguage.EN), source))
        // Link nguồn bị LLM dính dấu chấm cuối câu vẫn nhận ra.
        assertTrue(SourceCitation.hasCitation("Bài.\n$full.", source))

        // Chỉ có link, thiếu tên bài/tên trang.
        assertFalse(SourceCitation.hasCitation("Bài.\n\nSource: https://example.com/blog/ai-agent", source))
        // Có tên nhưng link sai: cùng tiền tố, domain giả.
        assertFalse(SourceCitation.hasCitation("Bài.\n\n${full}-2026", source))
        assertFalse(
            SourceCitation.hasCitation(full.replace("www.example.com", "notexample.com"), source),
        )
        // Dòng nguồn đầy đủ nhưng không nằm cuối bài.
        assertFalse(SourceCitation.hasCitation("$full\n\nBài chia sẻ.\n#AI", source))
        assertFalse(SourceCitation.hasCitation("Bài không có link", source))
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
    }

    @Test
    fun `ensure - link nguồn chỉ nằm giữa bài thì vẫn thêm dòng nguồn đầy đủ ở cuối`() {
        val post = "Đọc bài https://www.example.com/blog/ai-agent rất hay.\n#AI"
        assertEquals(
            post + "\n\n" + SourceCitation.line(source, ContentLanguage.VI),
            SourceCitation.ensure(post, source, ContentLanguage.VI),
        )
    }

    @Test
    fun `ensure - link khác cùng tiền tố không được coi là đã ghi nguồn`() {
        val post = "Bài chia sẻ.\n\nNguồn: Năm bài học khi xây AI agent (Example Blog) - " +
            "https://www.example.com/blog/ai-agent-2026"
        assertEquals(
            post + "\n\n" + SourceCitation.line(source, ContentLanguage.VI),
            SourceCitation.ensure(post, source, ContentLanguage.VI),
        )
    }

    @Test
    fun `ensure - dòng nguồn LLM viết thiếu tên hoặc đặt trước hashtag được thay bằng dòng chuẩn ở cuối, không trùng`() {
        val full = SourceCitation.line(source, ContentLanguage.VI)

        val linkOnly = "Bài chia sẻ.\n\nSource: https://example.com/blog/ai-agent"
        assertEquals("Bài chia sẻ.\n\n$full", SourceCitation.ensure(linkOnly, source, ContentLanguage.VI))

        val beforeHashtags = "Bài chia sẻ.\n\n🔗 Nguồn: Example Blog - https://www.example.com/blog/ai-agent\n\n#AI"
        assertEquals("Bài chia sẻ.\n\n#AI\n\n$full", SourceCitation.ensure(beforeHashtags, source, ContentLanguage.VI))

        // Dòng "Nguồn:" của trang khác (không có link nguồn) là nội dung của bài, được giữ nguyên.
        val otherSource = "Theo khảo sát mới.\nNguồn: Gartner"
        assertEquals("$otherSource\n\n$full", SourceCitation.ensure(otherSource, source, ContentLanguage.VI))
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

    private val first = "Câu thứ nhất nói về mục tiêu rõ ràng."
    private val second = "Câu thứ hai nói về công cụ phù hợp."
    private val third = "Câu thứ ba nói về việc duyệt bài."
    private val fourth = "Câu thứ tư nói về đo lường kết quả."
    private val copySource = "$first $second $third\n\n$fourth"

    @Test
    fun `đếm câu chép nguyên văn, bỏ qua hoa thường, ngoặc kép và xuống dòng`() {
        assertEquals(0, SourceCitation.longestCopiedRun("Bài viết bằng lời của agent.", copySource))

        val twoQuoted = "Tác giả viết: “Câu thứ nhất nói về mục tiêu rõ ràng. CÂU THỨ HAI nói về công cụ phù hợp.”"
        assertEquals(2, SourceCitation.longestCopiedRun(twoQuoted, copySource))
    }

    @Test
    fun `ba câu chép đúng thứ tự và liền nhau thì đếm đủ 3, kể cả qua ranh giới đoạn`() {
        assertEquals(3, SourceCitation.longestCopiedRun("Mở bài. $first $second $third Kết bài.", copySource))
        assertEquals(3, SourceCitation.longestCopiedRun("$second\n$third\n\n$fourth", copySource))
    }

    @Test
    fun `ba câu bị đảo thứ tự không tính là chép liên tiếp`() {
        assertEquals(1, SourceCitation.longestCopiedRun("$third $second $first", copySource))
        // Chỉ hai câu đầu còn đúng thứ tự.
        assertEquals(2, SourceCitation.longestCopiedRun("$third $first $second", copySource))
    }

    @Test
    fun `câu tự viết xen giữa thì ngắt chuỗi câu chép`() {
        val interleaved = "$first Đây là nhận xét của agent. $second Thêm một ý riêng. $third"
        assertEquals(1, SourceCitation.longestCopiedRun(interleaved, copySource))

        val partly = "$first Ý riêng của agent. $second $third"
        assertEquals(2, SourceCitation.longestCopiedRun(partly, copySource))
    }

    @Test
    fun `câu ngắn của bài nguồn không chép đúng vị trí thì ngắt chuỗi giữa hai câu dài`() {
        val withShort = "$first Ok. $second $third"
        // Bài bỏ "Ok." nên câu một và câu hai không còn liền nhau như trong bài nguồn.
        assertEquals(2, SourceCitation.longestCopiedRun("$first $second $third", withShort))
        // Chép cả câu ngắn đúng vị trí thì vẫn là 4 câu liên tiếp.
        assertEquals(4, SourceCitation.longestCopiedRun("$first Ok. $second $third", withShort))
    }

    @Test
    fun `ba câu ngắn chép nguyên văn liền nhau vẫn bị phát hiện, câu ngắn trùng ngẫu nhiên thì không`() {
        val shortSource = "Nhanh. Rẻ. Dễ dùng. Đó là lời hứa của công cụ mới."
        assertEquals(3, SourceCitation.longestCopiedRun("Công cụ này: nhanh. Rẻ. Dễ dùng.", shortSource))

        // Các câu ngắn nằm rải rác, không liền nhau theo thứ tự của bài nguồn.
        val scattered = "Rẻ. Agent tự viết đoạn này. Nhanh. Và một ý khác. Dễ dùng."
        assertEquals(1, SourceCitation.longestCopiedRun(scattered, shortSource))
        // Câu ngắn "Ai." trùng phần cuối của từ "hai." không bị tính là chép.
        assertEquals(0, SourceCitation.longestCopiedRun("Đây là lần thứ hai.", "Ai. Đó là câu hỏi lớn."))
    }
}
