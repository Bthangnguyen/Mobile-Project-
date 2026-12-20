package com.lttbdd.socialagent.feature.compose

import androidx.annotation.StringRes
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.source.ArticleFetchFailure

/**
 * Trạng thái khu vực Nhập từ URL trên màn Tạo bài (F3, Issue #58).
 * Chỉ chứa dữ liệu ngắn để hiển thị; nội dung đầy đủ của bài nguồn nằm trong repository, không nằm trong UI state.
 */
data class UrlImportUiState(
    /** Người dùng đã bật lựa chọn Nhập từ URL. */
    val isEnabled: Boolean = false,
    val url: String = "",
    @param:StringRes val urlError: Int? = null,
    val status: UrlImportStatus = UrlImportStatus.Idle,
) {
    val isLoading: Boolean get() = status is UrlImportStatus.Loading
}

sealed interface UrlImportStatus {
    /** Chưa đọc bài, hoặc URL đã đổi sau lần đọc trước. */
    data object Idle : UrlImportStatus

    /** Đang tải và trích bài; người dùng có thể huỷ. */
    data object Loading : UrlImportStatus

    /** Đọc được bài: hiển thị bản xem trước. [requestedUrl] là URL người dùng đã nhập. */
    data class Preview(
        val requestedUrl: String,
        val sourceUrl: String,
        val title: String,
        val siteName: String,
        val excerpt: String,
    ) : UrlImportStatus

    /** Không đọc được bài; có nút thử lại. [httpCode] có giá trị với lỗi HTTP. */
    data class Error(
        val failure: ArticleFetchFailure,
        val httpCode: Int? = null,
    ) : UrlImportStatus
}

/** Đổi lý do lỗi đọc bài thành chuỗi hiển thị EN/VI. Chuỗi lỗi HTTP nhận mã HTTP làm tham số `%1$d`. */
object UrlImportErrorMessages {

    @StringRes
    fun messageRes(failure: ArticleFetchFailure): Int = when (failure) {
        ArticleFetchFailure.INVALID_URL -> R.string.compose_url_error_invalid
        ArticleFetchFailure.NO_NETWORK -> R.string.compose_url_error_no_network
        ArticleFetchFailure.CONNECTION_FAILED -> R.string.compose_url_error_connection
        ArticleFetchFailure.TIMEOUT -> R.string.compose_url_error_timeout
        ArticleFetchFailure.HTTP_FORBIDDEN -> R.string.compose_url_error_forbidden
        ArticleFetchFailure.HTTP_NOT_FOUND -> R.string.compose_url_error_not_found
        ArticleFetchFailure.HTTP_SERVER_ERROR -> R.string.compose_url_error_server
        ArticleFetchFailure.HTTP_OTHER -> R.string.compose_url_error_http
        ArticleFetchFailure.TOO_MANY_REDIRECTS -> R.string.compose_url_error_redirects
        ArticleFetchFailure.BLOCKED_ADDRESS -> R.string.compose_url_error_blocked_address
        ArticleFetchFailure.NOT_HTML -> R.string.compose_url_error_not_html
        ArticleFetchFailure.TOO_LARGE -> R.string.compose_url_error_too_large
        ArticleFetchFailure.NO_CONTENT -> R.string.compose_url_error_no_content
        ArticleFetchFailure.UNKNOWN -> R.string.compose_url_error_unknown
    }

    /** Lỗi có hiển thị mã HTTP hay không (chuỗi tương ứng có tham số `%1$d`). */
    fun showsHttpCode(failure: ArticleFetchFailure): Boolean = failure in HTTP_FAILURES

    private val HTTP_FAILURES = setOf(
        ArticleFetchFailure.HTTP_FORBIDDEN,
        ArticleFetchFailure.HTTP_NOT_FOUND,
        ArticleFetchFailure.HTTP_SERVER_ERROR,
        ArticleFetchFailure.HTTP_OTHER,
    )
}

/** Tạo đoạn trích ngắn cho bản xem trước từ nội dung bài (hàm thuần). */
object SourcePreviewExcerpt {
    const val MAX_CHARS = 280
    private const val MIN_PARAGRAPH_CHARS = 40

    /** Đoạn đầu tiên đủ dài (bỏ qua tiêu đề phụ ngắn), cắt tối đa [MAX_CHARS] ký tự kèm dấu "…". */
    fun of(text: String): String {
        val paragraphs = text.split("\n\n").map { it.trim() }.filter { it.isNotEmpty() }
        val first = paragraphs.firstOrNull { it.length >= MIN_PARAGRAPH_CHARS } ?: paragraphs.firstOrNull().orEmpty()
        return if (first.length > MAX_CHARS) first.take(MAX_CHARS - 1).trimEnd() + "…" else first
    }
}
