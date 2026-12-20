package com.lttbdd.socialagent.data.imageinput

/** Lý do không chuẩn bị được một ảnh người dùng chọn hoặc chụp (Issue #59). */
enum class ImageImportFailure {
    /** Không phải ảnh, hoặc định dạng máy không giải mã được (ví dụ SVG, PDF). */
    UNSUPPORTED_FORMAT,

    /** Đúng loại ảnh nhưng dữ liệu hỏng, không giải mã được. */
    CORRUPT,

    /** Không mở được ảnh (quyền đọc đã hết, file đã bị xóa...). */
    UNREADABLE,

    /** Không ghi được file tạm (hết dung lượng, thiếu bộ nhớ khi giải mã...). */
    STORAGE,
}

class ImageImportException(val failure: ImageImportFailure) : Exception(failure.name)

/** Lý do không đọc được nội dung từ ảnh (Issue #59). Chỉ là mã, không chứa prompt, key hay dữ liệu ảnh. */
enum class ImageNotesFailure {
    /** Ảnh không có chữ đọc được: báo "Không tìm thấy nội dung trong ảnh", không bịa nội dung. */
    NO_TEXT,

    /** AI trả về không đúng JSON `{title, keyPoints}` hoặc vượt giới hạn: không hiển thị kết quả thiếu. */
    INVALID_RESPONSE,

    /** Model đang chọn cho việc viết bài không đọc được ảnh: chỉ tới màn chọn model (F8). */
    MODEL_UNSUPPORTED,

    /** File ảnh tạm không còn (bị hệ thống dọn cache): người dùng chọn lại ảnh. */
    IMAGES_MISSING,
    AI_NOT_CONFIGURED,
    AI_MISSING_KEY,
    AI_AUTH,
    AI_BUDGET,
    AI_RATE_LIMIT,
    AI_NETWORK,
    AI_BLOCKED,
    AI_PROVIDER,
    UNKNOWN,
}

class ImageNotesException(val failure: ImageNotesFailure) : Exception(failure.name)

/** Nội dung AI trích từ ảnh: tiêu đề và các ý chính theo thứ tự đọc. Đã qua [ImageNotesParser]. */
data class ImageNotes(
    val title: String,
    val keyPoints: List<String>,
) {
    /**
     * Văn bản để người dùng xem và sửa: dòng đầu là tiêu đề, mỗi ý chính một dòng bắt đầu bằng `•`.
     * Không dùng cú pháp Markdown.
     */
    fun toEditableText(): String = buildString {
        append(title)
        keyPoints.forEach { point -> append('\n').append(BULLET).append(point) }
    }

    /** Không in nội dung trích khi log hoặc debug. */
    override fun toString(): String = "ImageNotes(titleLength=${title.length}, keyPoints=${keyPoints.size})"

    companion object {
        const val BULLET = "• "
    }
}

/** File chụp ảnh tạm: [path] trên máy và [uri] (FileProvider) đưa cho ứng dụng camera ghi vào. */
data class CaptureTarget(val path: String, val uri: String)
