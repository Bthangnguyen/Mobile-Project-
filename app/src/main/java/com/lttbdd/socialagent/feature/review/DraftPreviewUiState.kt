package com.lttbdd.socialagent.feature.review

import androidx.annotation.StringRes
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.data.review.PrePublishWarning

/**
 * Trạng thái UI cho màn hình xem trước theo kênh, sửa tay và đếm ký tự (F4, Issue #34).
 * [selectedChannel] chỉ phục vụ xem trước giao diện và bộ đếm mô phỏng; việc kiểm tra giới hạn lưu
 * luôn dựa trên kênh thật của [draft] (`draft.channel`).
 *
 * Alt text của ảnh (Issue #64) được sửa và lưu riêng với nội dung bài:
 * - [hasImage]: bản nháp có ảnh thì mới hiện phần alt text.
 * - [isAltTextMissing]: có ảnh nhưng alt text đã lưu đang trống.
 * - [editedAltText], [altTextCount], [hasUnsavedAltTextChanges], [canSaveAltText], [altTextErrorRes]: ô sửa alt text.
 */
data class DraftPreviewUiState(
    val isLoading: Boolean = true,
    val isDraftNotFound: Boolean = false,
    val isEditingLockedByPublishing: Boolean = false,
    val draft: Draft? = null,
    val selectedChannel: ChannelType = ChannelType.FACEBOOK,
    val editedText: String = "",
    val characterCount: CharacterCountStatus = DraftCharacterCounter.evaluate("", ChannelType.FACEBOOK),
    val hasUnsavedChanges: Boolean = false,
    val canSave: Boolean = false,
    @param:StringRes val textErrorRes: Int? = null,
    val prePublishWarnings: List<PrePublishWarning> = emptyList(),
    val paragraphs: List<DraftParagraph> = emptyList(),
    val selectedParagraphIndex: Int = 0,
    val isRewritingParagraph: Boolean = false,
    val isRegeneratingImage: Boolean = false,
    /** Đang có yêu cầu gợi ý câu mở đầu chạy dở (#63). */
    val isSuggestingOpening: Boolean = false,
    val hasImage: Boolean = false,
    val isAltTextMissing: Boolean = false,
    val editedAltText: String = "",
    val altTextCount: CharacterCountStatus = ImageAltTextCounter.evaluate(""),
    val hasUnsavedAltTextChanges: Boolean = false,
    val canSaveAltText: Boolean = false,
    @param:StringRes val altTextErrorRes: Int? = null,
) {
    val selectedParagraph: DraftParagraph?
        get() = paragraphs.getOrNull(selectedParagraphIndex)

    val canRewriteParagraph: Boolean
        get() = draft != null &&
            !isEditingLockedByPublishing &&
            !isRewritingParagraph &&
            selectedParagraph != null

    val canRegenerateImage: Boolean
        get() = draft != null &&
            !isEditingLockedByPublishing &&
            !isRegeneratingImage

    /**
     * Bật nút Gợi ý câu mở đầu (#63): có bản nháp, không bị khoá vì đang đăng, nội dung không rỗng,
     * không đang viết lại đoạn (#35, lúc đó ô soạn thảo không nhận thay đổi) và không có yêu cầu gợi ý chạy dở.
     */
    val canSuggestOpening: Boolean
        get() = draft != null &&
            !isEditingLockedByPublishing &&
            editedText.isNotBlank() &&
            !isRewritingParagraph &&
            !isSuggestingOpening
}

/** Sự kiện dùng một lần phát từ [DraftPreviewViewModel] sang [DraftPreviewFragment]. */
sealed interface DraftPreviewEvent {
    data class ShowMessage(@param:StringRes val messageRes: Int) : DraftPreviewEvent

    /** Đã thay câu mở đầu trong ô soạn thảo (#63): hiện Snackbar kèm nút Hoàn tác. */
    data object OpeningReplaced : DraftPreviewEvent
}
