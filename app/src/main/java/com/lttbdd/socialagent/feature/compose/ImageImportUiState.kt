package com.lttbdd.socialagent.feature.compose

import androidx.annotation.StringRes
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.imageinput.ImageImportFailure
import com.lttbdd.socialagent.data.imageinput.ImageNotesFailure

/**
 * Trạng thái khu vực Nhập từ ảnh trên màn Tạo bài (F3, Issue #59).
 * Chỉ giữ đường dẫn file ảnh tạm (đã thu nhỏ, đã xóa EXIF), không giữ dữ liệu ảnh.
 */
data class ImageImportUiState(
    /** Người dùng đã bật Nhập từ ảnh. */
    val isEnabled: Boolean = false,
    /** Ảnh đã chuẩn bị xong, theo thứ tự chọn/chụp. */
    val images: List<String> = emptyList(),
    /** Số ảnh đang được thu nhỏ/nén. */
    val processingCount: Int = 0,
    val status: ImageReadStatus = ImageReadStatus.Idle,
    /** Thông báo ngắn về ảnh (ảnh hỏng, vượt số lượng...); `null` khi không có. */
    @param:StringRes val message: Int? = null,
    /** Nội dung trích từ ảnh người dùng đang sửa; `null` khi chưa đọc ảnh. */
    val notes: String? = null,
    /** Số ảnh của lượt đọc đã tạo ra [notes]. */
    val readImageCount: Int = 0,
    @param:StringRes val notesError: Int? = null,
) {
    val isReading: Boolean get() = status is ImageReadStatus.Reading

    /** Đang chuẩn bị ảnh hoặc đang đọc: chưa được bấm Tiếp tục. */
    val isBusy: Boolean get() = isReading || processingCount > 0

    val canAddImages: Boolean get() = !isReading && images.size + processingCount < MAX_IMAGES

    val canRead: Boolean get() = images.isNotEmpty() && !isBusy

    companion object {
        /** Trùng `ChatImageRules.MAX_IMAGES` (#141): một request gửi tối đa 5 ảnh. */
        const val MAX_IMAGES = 5
    }
}

sealed interface ImageReadStatus {
    data object Idle : ImageReadStatus

    /** AI đang đọc ảnh; người dùng có thể hủy (hủy dừng cả request). */
    data object Reading : ImageReadStatus

    data class Error(val failure: ImageNotesFailure) : ImageReadStatus
}

/** Đổi lý do lỗi của Nhập từ ảnh thành chuỗi EN/VI. */
object ImageImportMessages {

    @StringRes
    fun importErrorRes(failure: ImageImportFailure): Int = when (failure) {
        ImageImportFailure.UNSUPPORTED_FORMAT -> R.string.compose_image_error_unsupported
        ImageImportFailure.CORRUPT -> R.string.compose_image_error_corrupt
        ImageImportFailure.UNREADABLE -> R.string.compose_image_error_unreadable
        ImageImportFailure.STORAGE -> R.string.compose_image_error_storage
    }

    @StringRes
    fun readErrorRes(failure: ImageNotesFailure): Int = when (failure) {
        ImageNotesFailure.NO_TEXT -> R.string.compose_image_error_no_text
        ImageNotesFailure.INVALID_RESPONSE -> R.string.compose_image_error_invalid_response
        ImageNotesFailure.MODEL_UNSUPPORTED -> R.string.compose_image_error_model_unsupported
        ImageNotesFailure.IMAGES_MISSING -> R.string.compose_image_error_images_missing
        ImageNotesFailure.AI_NOT_CONFIGURED -> R.string.compose_image_error_ai_not_configured
        ImageNotesFailure.AI_MISSING_KEY -> R.string.compose_image_error_ai_missing_key
        ImageNotesFailure.AI_AUTH -> R.string.compose_image_error_ai_auth
        ImageNotesFailure.AI_BUDGET -> R.string.compose_image_error_ai_budget
        ImageNotesFailure.AI_RATE_LIMIT -> R.string.compose_image_error_ai_rate_limit
        ImageNotesFailure.AI_NETWORK -> R.string.compose_image_error_ai_network
        ImageNotesFailure.AI_BLOCKED -> R.string.compose_image_error_ai_blocked
        ImageNotesFailure.AI_PROVIDER -> R.string.compose_image_error_ai_provider
        ImageNotesFailure.UNKNOWN -> R.string.compose_image_error_unknown
    }

    /** Lỗi do model đang chọn: hiện nút mở màn chọn model (F8) thay cho Thử lại. */
    fun opensModelSelection(failure: ImageNotesFailure): Boolean = failure == ImageNotesFailure.MODEL_UNSUPPORTED

    /** Thử lại có ích không: model không đọc được ảnh hoặc ảnh đã mất thì thử lại vẫn lỗi y như cũ. */
    fun canRetry(failure: ImageNotesFailure): Boolean =
        failure != ImageNotesFailure.MODEL_UNSUPPORTED && failure != ImageNotesFailure.IMAGES_MISSING
}
