package com.lttbdd.socialagent.data.source

/**
 * Lý do không đọc được bài từ URL (Issue #58). Mỗi lý do có thông báo riêng ở màn Tạo bài.
 */
enum class ArticleFetchFailure {
    /** URL không phải `http`/`https` hoặc sai định dạng; chưa gửi request nào. */
    INVALID_URL,

    /** Máy không có kết nối mạng. */
    NO_NETWORK,

    /** Có mạng nhưng không kết nối được tới trang (sai domain, lỗi TLS, máy chủ không phản hồi). */
    CONNECTION_FAILED,

    /** Quá thời gian tải trang. */
    TIMEOUT,

    /** HTTP 401/403: trang từ chối truy cập. */
    HTTP_FORBIDDEN,

    /** HTTP 404/410: không có trang. */
    HTTP_NOT_FOUND,

    /** HTTP 5xx: máy chủ của trang lỗi. */
    HTTP_SERVER_ERROR,

    /** Mã HTTP lỗi khác (ví dụ 429), hoặc chuyển hướng không hợp lệ. */
    HTTP_OTHER,

    /** Chuyển hướng quá số lần cho phép. */
    TOO_MANY_REDIRECTS,

    /**
     * Link (hoặc đích chuyển hướng, hoặc địa chỉ sau khi phân giải DNS) trỏ tới địa chỉ không công khai:
     * localhost, mạng LAN, link-local, dải dành riêng (chống SSRF, xem [PublicAddressPolicy]).
     */
    BLOCKED_ADDRESS,

    /** Nội dung không phải `text/html` (ví dụ PDF, ảnh). */
    NOT_HTML,

    /** Trang vượt giới hạn kích thước. */
    TOO_LARGE,

    /** Trích được quá ít nội dung (trang cần đăng nhập, paywall, trang trống). */
    NO_CONTENT,

    /** Lỗi không lường trước. */
    UNKNOWN,
}

/**
 * Lỗi đọc bài. [message] chỉ là mã [failure]: không chứa URL, nội dung trang hay thông tin máy chủ.
 * [httpCode] có giá trị với các lỗi HTTP để hiển thị cho người dùng.
 */
class ArticleFetchException(
    val failure: ArticleFetchFailure,
    val httpCode: Int? = null,
) : Exception(failure.name)
