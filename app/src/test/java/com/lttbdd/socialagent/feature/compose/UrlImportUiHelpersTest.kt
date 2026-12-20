package com.lttbdd.socialagent.feature.compose

import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.source.ArticleFetchFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlImportUiHelpersTest {

    @Test
    fun `mỗi lý do lỗi có thông báo riêng`() {
        val messages = ArticleFetchFailure.entries.map(UrlImportErrorMessages::messageRes)
        assertEquals(ArticleFetchFailure.entries.size, messages.toSet().size)
        assertEquals(
            R.string.compose_url_error_no_content,
            UrlImportErrorMessages.messageRes(ArticleFetchFailure.NO_CONTENT),
        )
        assertEquals(
            R.string.compose_url_error_not_html,
            UrlImportErrorMessages.messageRes(ArticleFetchFailure.NOT_HTML),
        )
        assertEquals(
            R.string.compose_url_error_blocked_address,
            UrlImportErrorMessages.messageRes(ArticleFetchFailure.BLOCKED_ADDRESS),
        )
        assertFalse(UrlImportErrorMessages.showsHttpCode(ArticleFetchFailure.BLOCKED_ADDRESS))
    }

    @Test
    fun `chỉ lỗi HTTP hiển thị mã HTTP`() {
        assertTrue(UrlImportErrorMessages.showsHttpCode(ArticleFetchFailure.HTTP_FORBIDDEN))
        assertTrue(UrlImportErrorMessages.showsHttpCode(ArticleFetchFailure.HTTP_NOT_FOUND))
        assertTrue(UrlImportErrorMessages.showsHttpCode(ArticleFetchFailure.HTTP_SERVER_ERROR))
        assertTrue(UrlImportErrorMessages.showsHttpCode(ArticleFetchFailure.HTTP_OTHER))
        assertFalse(UrlImportErrorMessages.showsHttpCode(ArticleFetchFailure.TIMEOUT))
        assertFalse(UrlImportErrorMessages.showsHttpCode(ArticleFetchFailure.NO_CONTENT))
    }

    @Test
    fun `đoạn trích lấy đoạn đầu đủ dài, bỏ tiêu đề phụ ngắn`() {
        val text = "Mở đầu\n\nĐây là đoạn đầu tiên đủ dài của bài viết để làm đoạn trích.\n\nĐoạn sau."
        assertEquals("Đây là đoạn đầu tiên đủ dài của bài viết để làm đoạn trích.", SourcePreviewExcerpt.of(text))
    }

    @Test
    fun `đoạn trích dài bị cắt kèm dấu ba chấm`() {
        val excerpt = SourcePreviewExcerpt.of("a".repeat(1_000))
        assertEquals(SourcePreviewExcerpt.MAX_CHARS, excerpt.length)
        assertTrue(excerpt.endsWith("…"))
    }

    @Test
    fun `không có đoạn nào đủ dài thì dùng đoạn đầu, nội dung trống thì trả chuỗi rỗng`() {
        assertEquals("Ngắn", SourcePreviewExcerpt.of("Ngắn\n\nCũng ngắn"))
        assertEquals("", SourcePreviewExcerpt.of(""))
    }
}
