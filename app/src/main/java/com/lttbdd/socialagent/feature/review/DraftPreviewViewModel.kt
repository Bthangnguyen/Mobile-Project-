package com.lttbdd.socialagent.feature.review

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.ai.ContentAgent
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.RewriteInstruction
import com.lttbdd.socialagent.data.review.ImageAltTextRules
import com.lttbdd.socialagent.data.review.PrePublishWarning
import com.lttbdd.socialagent.data.review.PrePublishWarningAnalyzer
import com.lttbdd.socialagent.feature.review.hook.OpeningLine
import com.lttbdd.socialagent.feature.review.hook.OpeningLineSuggester
import com.lttbdd.socialagent.feature.review.hook.OpeningOptionUi
import com.lttbdd.socialagent.feature.review.hook.OpeningSuggestionUiState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * ViewModel quản lý xem trước theo giao diện từng kênh, chỉnh sửa thủ công và đếm ký tự
 * theo giới hạn [ChannelType.maxChars] (F4, Issue #34), viết lại từng đoạn và sinh lại ảnh
 * qua hợp đồng [ContentAgent] (F4, Issue #35), cùng xem và sửa alt text của ảnh (Issue #64)
 * và gợi ý 3 phương án câu mở đầu (Issue #63).
 */
@HiltViewModel
class DraftPreviewViewModel @Inject constructor(
    private val repository: DraftEditorRepository,
    private val contentAgent: ContentAgent,
    private val openingLineSuggester: OpeningLineSuggester,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DraftPreviewUiState())
    val uiState: StateFlow<DraftPreviewUiState> = _uiState.asStateFlow()

    private val _openingSuggestion = MutableStateFlow<OpeningSuggestionUiState>(OpeningSuggestionUiState.Hidden)

    /** Trạng thái hộp chọn câu mở đầu (#63); giữ trong ViewModel nên xoay màn hình không gọi lại LLM. */
    val openingSuggestion: StateFlow<OpeningSuggestionUiState> = _openingSuggestion.asStateFlow()

    private val _events = Channel<DraftPreviewEvent>(Channel.BUFFERED)
    val events: Flow<DraftPreviewEvent> = _events.receiveAsFlow()

    private var rewriteJob: Job? = null
    private var regenerateImageJob: Job? = null

    /** Lần lưu alt text đang chạy (#64), dùng để bỏ qua lần bấm "Lưu alt text" thứ hai khi lần đầu chưa xong. */
    private var altTextSaveJob: Job? = null

    private var openingJob: Job? = null

    /** Các phương án đã hiển thị, gửi kèm khi sinh lại để LLM đưa ra câu khác. */
    private var shownOpeningOptions: List<String> = emptyList()

    /** Nội dung trước và sau lần thay câu mở đầu gần nhất, dùng cho nút Hoàn tác. */
    private var openingUndo: OpeningUndo? = null

    private data class OpeningUndo(val textBefore: String, val textAfter: String)

    init {
        loadDraft()
    }

    private fun loadDraft() {
        viewModelScope.launch {
            val draftId = savedStateHandle.get<String>(ARG_DRAFT_ID)
            val draft = if (!draftId.isNullOrBlank()) {
                repository.getDraft(draftId)
            } else {
                null
            }

            if (draft == null) {
                _uiState.value = DraftPreviewUiState(
                    isLoading = false,
                    isDraftNotFound = true,
                )
                return@launch
            }

            val isLocked = repository.hasActivePublishingPosts(draft.id)
            val restoredText = savedStateHandle.get<String>(KEY_EDITED_TEXT)
            val restoredAltText = savedStateHandle.get<String>(KEY_EDITED_ALT_TEXT)
            val restoredChannel = savedStateHandle.get<String>(KEY_SELECTED_CHANNEL)
                ?.let { name -> ChannelType.entries.firstOrNull { it.name == name } }

            val activeChannel = restoredChannel ?: draft.channel
            val activeText = if (isLocked) draft.text else (restoredText ?: draft.text)
            val savedAltText = draft.imageAltText.orEmpty()
            val activeAltText = if (isLocked) savedAltText else (restoredAltText ?: savedAltText)

            _uiState.value = buildState(
                isLoading = false,
                isEditingLockedByPublishing = isLocked,
                draft = draft,
                selectedChannel = activeChannel,
                editedText = activeText,
                editedAltText = activeAltText,
                showBlankError = false,
                selectedParagraphIndex = 0,
            )
        }
    }

    /** Tải lại bản nháp mới nhất từ DB sau khi người dùng khôi phục phiên bản ở màn Lịch sử (#62). */
    fun reloadDraftFromStorage() {
        rewriteJob?.cancel()
        regenerateImageJob?.cancel()
        savedStateHandle.remove<String>(KEY_EDITED_TEXT)
        savedStateHandle.remove<String>(KEY_EDITED_ALT_TEXT)
        loadDraft()
    }

    /** Cập nhật nội dung khi người dùng sửa tay và tính lại bộ đếm ký tự theo thời gian thực. */
    fun onTextChanged(newText: String) {
        var didUpdate = false
        _uiState.update { current ->
            if (current.isEditingLockedByPublishing ||
                current.isRewritingParagraph ||
                newText == current.editedText
            ) {
                return@update current
            }
            didUpdate = true
            buildState(
                isLoading = current.isLoading,
                isEditingLockedByPublishing = current.isEditingLockedByPublishing,
                draft = current.draft,
                selectedChannel = current.selectedChannel,
                editedText = newText,
                editedAltText = current.editedAltText,
                showBlankError = true,
                selectedParagraphIndex = current.selectedParagraphIndex,
                isRewritingParagraph = current.isRewritingParagraph,
                isRegeneratingImage = current.isRegeneratingImage,
            )
        }
        if (didUpdate) {
            persistEditedTextSafely(newText)
        }
    }

    /** Chọn đoạn văn cần viết lại bằng AI (#35). */
    fun onParagraphSelected(index: Int) {
        _uiState.update { current ->
            if (current.isRewritingParagraph || index !in current.paragraphs.indices) {
                return@update current
            }
            current.copy(selectedParagraphIndex = index)
        }
    }

    /**
     * Yêu cầu AI viết lại duy nhất đoạn đang chọn theo [instruction] (#35).
     * Khi thành công: thay thế đúng đoạn đã chọn, lưu vào Room (ghi lịch sử + thu hồi duyệt).
     * Khi lỗi: giữ nguyên nội dung cũ và báo lỗi an toàn.
     */
    fun onRewriteParagraphClicked(instruction: RewriteInstruction) {
        val current = _uiState.value
        val draft = current.draft ?: return
        if (current.isEditingLockedByPublishing) {
            _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_publishing_locked_warning))
            return
        }
        if (current.isRewritingParagraph) return

        val targetParagraph = current.selectedParagraph
        if (targetParagraph == null || targetParagraph.text.isBlank()) {
            _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_rewrite_empty_paragraph))
            return
        }

        val draftId = draft.id
        val baseEditedText = current.editedText
        val requestDraft = draft.copy(text = baseEditedText)

        _uiState.update { it.copy(isRewritingParagraph = true, canSave = false) }

        rewriteJob = viewModelScope.launch {
            try {
                val rewritten = contentAgent.rewriteParagraph(
                    draft = requestDraft,
                    paragraph = targetParagraph.text,
                    instruction = instruction,
                )
                val updatedText = DraftParagraphEditor.replaceParagraph(
                    originalText = baseEditedText,
                    target = targetParagraph,
                    rewrittenParagraph = rewritten,
                )
                if (updatedText == null) {
                    finishRewriteWithoutSaving()
                    _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_rewrite_failed))
                    return@launch
                }

                // Tránh ghi đè nếu người dùng đã chuyển sang bản nháp khác trong lúc chờ AI.
                val latest = _uiState.value
                if (latest.draft?.id != draftId) {
                    finishRewriteWithoutSaving()
                    return@launch
                }

                when (val saveResult = repository.saveEditedDraft(draftId, updatedText)) {
                    is DraftSaveResult.Saved -> {
                        val saved = saveResult.draft
                        persistEditedTextSafely(saved.text)
                        _uiState.update { state ->
                            buildState(
                                isLoading = false,
                                isEditingLockedByPublishing = false,
                                draft = saved,
                                selectedChannel = state.selectedChannel,
                                editedText = saved.text,
                                editedAltText = state.editedAltText,
                                showBlankError = false,
                                selectedParagraphIndex = targetParagraph.index,
                                isRewritingParagraph = false,
                                isRegeneratingImage = state.isRegeneratingImage,
                            )
                        }
                        _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_rewrite_success))
                    }
                    is DraftSaveResult.SavedWithoutHistory -> {
                        val saved = saveResult.draft
                        persistEditedTextSafely(saved.text)
                        _uiState.update { state ->
                            buildState(
                                isLoading = false,
                                isEditingLockedByPublishing = false,
                                draft = saved,
                                selectedChannel = state.selectedChannel,
                                editedText = saved.text,
                                editedAltText = state.editedAltText,
                                showBlankError = false,
                                selectedParagraphIndex = targetParagraph.index,
                                isRewritingParagraph = false,
                                isRegeneratingImage = state.isRegeneratingImage,
                            )
                        }
                        _events.trySend(
                            DraftPreviewEvent.ShowMessage(R.string.preview_save_success_without_history),
                        )
                    }
                    DraftSaveResult.BlockedOverLimit -> {
                        persistEditedTextSafely(updatedText)
                        _uiState.update { state ->
                            buildState(
                                isLoading = false,
                                isEditingLockedByPublishing = state.isEditingLockedByPublishing,
                                draft = state.draft,
                                selectedChannel = state.selectedChannel,
                                editedText = updatedText,
                                editedAltText = state.editedAltText,
                                showBlankError = false,
                                selectedParagraphIndex = targetParagraph.index,
                                isRewritingParagraph = false,
                                isRegeneratingImage = state.isRegeneratingImage,
                            )
                        }
                        _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_error_over_limit))
                    }
                    DraftSaveResult.BlockedByActivePublish -> {
                        _uiState.update { it.copy(isRewritingParagraph = false) }
                        lockEditingByActivePublish()
                    }
                    DraftSaveResult.BlockedBlankContent -> {
                        finishRewriteWithoutSaving()
                        _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_rewrite_failed))
                    }
                    DraftSaveResult.NotFound -> {
                        _uiState.value = DraftPreviewUiState(isLoading = false, isDraftNotFound = true)
                    }
                    DraftSaveResult.BlockedNoImage, is DraftSaveResult.StorageError -> {
                        finishRewriteWithoutSaving()
                        _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_save_failed))
                    }
                }
            } catch (ce: CancellationException) {
                finishRewriteWithoutSaving()
                throw ce
            } catch (_: Exception) {
                finishRewriteWithoutSaving()
                _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_rewrite_failed))
            }
        }
    }

    /** Huỷ lượt viết lại đoạn đang chạy. */
    fun onCancelRewriteClicked() {
        rewriteJob?.cancel()
        rewriteJob = null
        finishRewriteWithoutSaving()
    }

    private fun finishRewriteWithoutSaving() {
        _uiState.update { state ->
            val draft = state.draft
            state.copy(
                isRewritingParagraph = false,
                canSave = draft != null &&
                    !state.isEditingLockedByPublishing &&
                    DraftCharacterCounter.canSave(state.editedText, draft.channel),
            )
        }
    }

    /**
     * Sinh lại ảnh minh họa cho bản nháp qua [ContentAgent.regenerateImage] (#35).
     * Khi thành công: lưu URI ảnh mới xuống Room (thu hồi duyệt, dọn ảnh cũ) và giữ nguyên
     * văn bản người dùng đang sửa dở (nếu có).
     */
    fun onRegenerateImageClicked() {
        val current = _uiState.value
        val draft = current.draft ?: return
        if (current.isEditingLockedByPublishing) {
            _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_publishing_locked_warning))
            return
        }
        if (current.isRegeneratingImage) return

        val draftId = draft.id
        val requestDraft = draft.copy(text = current.editedText.ifBlank { draft.text })

        _uiState.update { it.copy(isRegeneratingImage = true) }

        regenerateImageJob = viewModelScope.launch {
            try {
                val newImageUri = contentAgent.regenerateImage(requestDraft).trim()
                if (newImageUri.isEmpty()) {
                    _uiState.update { it.copy(isRegeneratingImage = false) }
                    _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_regenerate_image_failed))
                    return@launch
                }

                val latest = _uiState.value
                if (latest.draft?.id != draftId) {
                    withContext(NonCancellable) {
                        repository.discardUncommittedImage(newImageUri)
                    }
                    _uiState.update { it.copy(isRegeneratingImage = false) }
                    return@launch
                }

                when (val saveResult = repository.saveRegeneratedImage(draftId, newImageUri)) {
                    is DraftSaveResult.Saved -> {
                        val saved = saveResult.draft
                        val syncedAltText = saved.imageAltText.orEmpty()
                        persistEditedAltTextSafely(syncedAltText)
                        _uiState.update { state ->
                            buildState(
                                isLoading = false,
                                isEditingLockedByPublishing = false,
                                draft = saved,
                                selectedChannel = state.selectedChannel,
                                editedText = state.editedText,
                                editedAltText = syncedAltText,
                                showBlankError = state.textErrorRes == R.string.preview_error_empty,
                                cachedWarnings = state.prePublishWarnings,
                                selectedParagraphIndex = state.selectedParagraphIndex,
                                isRewritingParagraph = state.isRewritingParagraph,
                                isRegeneratingImage = false,
                            )
                        }
                        _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_regenerate_image_success))
                    }
                    is DraftSaveResult.SavedWithoutHistory -> {
                        val saved = saveResult.draft
                        val syncedAltText = saved.imageAltText.orEmpty()
                        persistEditedAltTextSafely(syncedAltText)
                        _uiState.update { state ->
                            buildState(
                                isLoading = false,
                                isEditingLockedByPublishing = false,
                                draft = saved,
                                selectedChannel = state.selectedChannel,
                                editedText = state.editedText,
                                editedAltText = syncedAltText,
                                showBlankError = state.textErrorRes == R.string.preview_error_empty,
                                cachedWarnings = state.prePublishWarnings,
                                selectedParagraphIndex = state.selectedParagraphIndex,
                                isRewritingParagraph = state.isRewritingParagraph,
                                isRegeneratingImage = false,
                            )
                        }
                        _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_regenerate_image_success))
                    }
                    DraftSaveResult.BlockedByActivePublish -> {
                        _uiState.update { it.copy(isRegeneratingImage = false) }
                        lockEditingByActivePublish()
                    }
                    DraftSaveResult.NotFound -> {
                        _uiState.value = DraftPreviewUiState(isLoading = false, isDraftNotFound = true)
                    }
                    DraftSaveResult.BlockedBlankContent,
                    DraftSaveResult.BlockedOverLimit,
                    DraftSaveResult.BlockedNoImage,
                    is DraftSaveResult.StorageError,
                    -> {
                        _uiState.update { it.copy(isRegeneratingImage = false) }
                        _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_regenerate_image_failed))
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update { it.copy(isRegeneratingImage = false) }
                throw ce
            } catch (_: Exception) {
                _uiState.update { it.copy(isRegeneratingImage = false) }
                _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_regenerate_image_failed))
            }
        }
    }

    /** Huỷ lượt sinh lại ảnh đang chạy. */
    fun onCancelRegenerateImageClicked() {
        regenerateImageJob?.cancel()
        regenerateImageJob = null
        _uiState.update { it.copy(isRegeneratingImage = false) }
    }

    /** Cập nhật alt text người dùng đang sửa (Issue #64) và tính lại bộ đếm ký tự. */
    fun onAltTextChanged(newAltText: String) {
        var didUpdate = false
        _uiState.update { current ->
            if (current.isEditingLockedByPublishing || newAltText == current.editedAltText) {
                return@update current
            }
            didUpdate = true
            buildState(
                isLoading = current.isLoading,
                isEditingLockedByPublishing = current.isEditingLockedByPublishing,
                draft = current.draft,
                selectedChannel = current.selectedChannel,
                editedText = current.editedText,
                editedAltText = newAltText,
                showBlankError = current.textErrorRes == R.string.preview_error_empty,
                cachedWarnings = current.prePublishWarnings,
                selectedParagraphIndex = current.selectedParagraphIndex,
                isRewritingParagraph = current.isRewritingParagraph,
                isRegeneratingImage = current.isRegeneratingImage,
            )
        }
        if (didUpdate) {
            persistEditedAltTextSafely(newAltText)
        }
    }

    /**
     * Chuyển kênh xem trước (Facebook Page / LinkedIn): chỉ đổi giao diện xem trước và bộ đếm hiển thị,
     * KHÔNG làm thay đổi kênh thật (`draft.channel`) của bản nháp khi lưu.
     */
    fun onChannelPreviewSelected(channel: ChannelType) {
        var didUpdate = false
        _uiState.update { current ->
            if (channel == current.selectedChannel) return@update current
            didUpdate = true
            buildState(
                isLoading = current.isLoading,
                isEditingLockedByPublishing = current.isEditingLockedByPublishing,
                draft = current.draft,
                selectedChannel = channel,
                editedText = current.editedText,
                editedAltText = current.editedAltText,
                showBlankError = current.textErrorRes == R.string.preview_error_empty,
                cachedWarnings = current.prePublishWarnings,
                selectedParagraphIndex = current.selectedParagraphIndex,
                isRewritingParagraph = current.isRewritingParagraph,
                isRegeneratingImage = current.isRegeneratingImage,
            )
        }
        if (didUpdate) {
            savedStateHandle[KEY_SELECTED_CHANNEL] = channel.name
        }
    }

    /** Khôi phục nội dung về bản nháp đã lưu gần nhất. */
    fun onResetEdits() {
        var restoredText: String? = null
        _uiState.update { current ->
            if (current.isEditingLockedByPublishing || current.isRewritingParagraph) return@update current
            val originalText = current.draft?.text.orEmpty()
            restoredText = originalText
            buildState(
                isLoading = current.isLoading,
                isEditingLockedByPublishing = current.isEditingLockedByPublishing,
                draft = current.draft,
                selectedChannel = current.selectedChannel,
                editedText = originalText,
                editedAltText = current.editedAltText,
                showBlankError = false,
                selectedParagraphIndex = current.selectedParagraphIndex,
                isRewritingParagraph = current.isRewritingParagraph,
                isRegeneratingImage = current.isRegeneratingImage,
            )
        }
        restoredText?.let { persistEditedTextSafely(it) }
    }

    /**
     * Lưu nội dung đã chỉnh sửa xuống Room theo kênh thật của bản nháp (`draft.channel`).
     */
    fun onSaveClicked() {
        val current = _uiState.value
        val draft = current.draft ?: return
        if (current.isRewritingParagraph) return
        if (current.isEditingLockedByPublishing) {
            _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_publishing_locked_warning))
            return
        }

        if (current.editedText.isBlank()) {
            _uiState.update { it.copy(textErrorRes = R.string.preview_error_empty, canSave = false) }
            return
        }
        if (DraftCharacterCounter.evaluate(current.editedText, draft.channel).isOverLimit) {
            _uiState.update { it.copy(textErrorRes = R.string.preview_error_over_limit, canSave = false) }
            return
        }

        viewModelScope.launch {
            when (val result = repository.saveEditedDraft(draft.id, current.editedText)) {
                is DraftSaveResult.Saved -> {
                    val saved = result.draft
                    persistEditedTextSafely(saved.text)
                    _uiState.update { state ->
                        buildState(
                            isLoading = false,
                            isEditingLockedByPublishing = false,
                            draft = saved,
                            selectedChannel = state.selectedChannel,
                            editedText = saved.text,
                            editedAltText = state.editedAltText,
                            showBlankError = false,
                            selectedParagraphIndex = state.selectedParagraphIndex,
                            isRewritingParagraph = state.isRewritingParagraph,
                            isRegeneratingImage = state.isRegeneratingImage,
                        )
                    }
                    _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_save_success))
                }
                is DraftSaveResult.SavedWithoutHistory -> {
                    val saved = result.draft
                    persistEditedTextSafely(saved.text)
                    _uiState.update { state ->
                        buildState(
                            isLoading = false,
                            isEditingLockedByPublishing = false,
                            draft = saved,
                            selectedChannel = state.selectedChannel,
                            editedText = saved.text,
                            editedAltText = state.editedAltText,
                            showBlankError = false,
                            selectedParagraphIndex = state.selectedParagraphIndex,
                            isRewritingParagraph = state.isRewritingParagraph,
                            isRegeneratingImage = state.isRegeneratingImage,
                        )
                    }
                    _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_save_success_without_history))
                }
                DraftSaveResult.BlockedByActivePublish -> lockEditingByActivePublish()
                DraftSaveResult.BlockedBlankContent -> {
                    _uiState.update { it.copy(textErrorRes = R.string.preview_error_empty, canSave = false) }
                }
                DraftSaveResult.BlockedOverLimit -> {
                    _uiState.update { it.copy(textErrorRes = R.string.preview_error_over_limit, canSave = false) }
                }
                DraftSaveResult.NotFound -> {
                    _uiState.value = DraftPreviewUiState(isLoading = false, isDraftNotFound = true)
                }
                // BlockedNoImage chỉ xảy ra khi lưu alt text; xử lý như lỗi lưu để `when` đủ nhánh.
                DraftSaveResult.BlockedNoImage, is DraftSaveResult.StorageError -> {
                    _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_save_failed))
                }
            }
        }
    }

    /**
     * Sinh 3 phương án câu mở đầu cho nội dung đang soạn (#63). Dùng cho cả nút Gợi ý, Thử lại
     * và Sinh 3 phương án khác. Mỗi lần gọi đúng một request LLM; đang có request chạy thì bỏ qua.
     * Prompt theo kênh thật của bản nháp (`draft.channel`), không theo tab xem trước.
     */
    fun onSuggestOpeningClicked() {
        val current = _uiState.value
        val draft = current.draft ?: return
        if (!current.canSuggestOpening || openingJob?.isActive == true) return

        val sourceText = current.editedText
        val currentOpening = OpeningLine.find(sourceText)
        val avoid = shownOpeningOptions
        setOpeningSuggestion(OpeningSuggestionUiState.Loading(currentOpening))
        openingJob = viewModelScope.launch {
            val result = try {
                val options = openingLineSuggester.suggest(sourceText, draft.channel, avoid)
                // Đã đóng hộp chọn trong lúc chờ thì không cập nhật state nữa.
                ensureActive()
                shownOpeningOptions = options
                OpeningSuggestionUiState.Ready(
                    currentOpening = currentOpening,
                    options = options.map { option -> toOptionUi(sourceText, draft, option) },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                // Không hiển thị chi tiết lỗi: thông điệp có thể chứa dữ liệu nhà cung cấp.
                OpeningSuggestionUiState.Error(currentOpening)
            }
            setOpeningSuggestion(result)
        }
    }

    /**
     * Lưu alt text của ảnh (Issue #64), tách khỏi nút lưu nội dung bài. Alt text trống được lưu thành `null`.
     * Lưu thành công thì bản nháp bị thu hồi duyệt; nội dung bài đang sửa dở (nếu có) được giữ nguyên.
     */
    fun onSaveAltTextClicked() {
        val current = _uiState.value
        val draft = current.draft ?: return
        if (current.isEditingLockedByPublishing) {
            _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_publishing_locked_warning))
            return
        }
        if (!current.canSaveAltText) return
        // Chống bấm đúp: lần lưu trước chưa xong thì bỏ qua, tránh hai lần ghi và hai Snackbar.
        if (altTextSaveJob?.isActive == true) return

        altTextSaveJob = viewModelScope.launch {
            val altText = ImageAltTextRules.normalize(current.editedAltText)
            when (val result = repository.saveImageAltText(draft.id, altText)) {
                is DraftSaveResult.Saved -> onAltTextSaved(result.draft, R.string.preview_alt_text_save_success)
                is DraftSaveResult.SavedWithoutHistory ->
                    onAltTextSaved(result.draft, R.string.preview_alt_text_save_success_without_history)
                DraftSaveResult.BlockedByActivePublish -> lockEditingByActivePublish()
                DraftSaveResult.BlockedOverLimit -> {
                    _uiState.update {
                        it.copy(altTextErrorRes = R.string.preview_alt_text_error_over_limit, canSaveAltText = false)
                    }
                }
                DraftSaveResult.NotFound -> {
                    _uiState.value = DraftPreviewUiState(isLoading = false, isDraftNotFound = true)
                }
                DraftSaveResult.BlockedBlankContent,
                DraftSaveResult.BlockedNoImage,
                is DraftSaveResult.StorageError,
                -> {
                    _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_alt_text_save_failed))
                }
            }
        }
    }

    /**
     * Thay câu mở đầu trong ô soạn thảo bằng phương án thứ [index]. KHÔNG ghi DB, không duyệt, không đăng:
     * người dùng vẫn phải bấm Lưu, và lưu đi qua [DraftEditorRepository.saveEditedDraft] như sửa tay.
     */
    fun onOpeningSelected(index: Int) {
        val ready = _openingSuggestion.value as? OpeningSuggestionUiState.Ready ?: return
        val option = ready.options.getOrNull(index) ?: return
        val current = _uiState.value
        val draft = current.draft ?: return
        // Đang viết lại đoạn (#35) thì onTextChanged bỏ qua mọi thay đổi: không báo "đã thay" khi thực ra chưa thay.
        if (current.isEditingLockedByPublishing || current.isRewritingParagraph) return

        val newText = OpeningLine.replace(current.editedText, option.text)
        if (DraftCharacterCounter.evaluate(newText, draft.channel).isOverLimit) return

        openingUndo = OpeningUndo(textBefore = current.editedText, textAfter = newText)
        hideOpeningSuggestions()
        onTextChanged(newText)
        _events.trySend(DraftPreviewEvent.OpeningReplaced)
    }

    /**
     * Hoàn tác lần thay câu mở đầu gần nhất. Nếu người dùng đã sửa tiếp sau khi thay thì bỏ qua,
     * để không ghi đè phần vừa sửa.
     */
    fun onUndoOpeningReplace() {
        val undo = openingUndo ?: return
        val current = _uiState.value
        // Đang viết lại đoạn (#35) thì ô soạn thảo không nhận thay đổi: giữ lại undo, không làm gì.
        if (current.isRewritingParagraph) return
        openingUndo = null
        if (current.editedText != undo.textAfter) return
        onTextChanged(undo.textBefore)
    }

    /** Đóng hộp chọn (Giữ nguyên, vuốt xuống, bấm ra ngoài): huỷ request LLM đang chạy nếu có. */
    fun onOpeningSuggestionDismissed() {
        openingJob?.cancel()
        openingJob = null
        hideOpeningSuggestions()
    }

    private fun hideOpeningSuggestions() {
        setOpeningSuggestion(OpeningSuggestionUiState.Hidden)
        shownOpeningOptions = emptyList()
    }

    /** Đổi trạng thái gợi ý và cập nhật [DraftPreviewUiState.isSuggestingOpening] (tắt nút khi đang sinh). */
    private fun setOpeningSuggestion(state: OpeningSuggestionUiState) {
        _openingSuggestion.value = state
        _uiState.update { it.copy(isSuggestingOpening = state is OpeningSuggestionUiState.Loading) }
    }

    private fun toOptionUi(sourceText: String, draft: Draft, option: String): OpeningOptionUi =
        OpeningOptionUi(
            text = option,
            characterCount = DraftCharacterCounter.countCharacters(option),
            exceedsChannelLimit = DraftCharacterCounter
                .evaluate(OpeningLine.replace(sourceText, option), draft.channel)
                .isOverLimit,
        )

    private fun onAltTextSaved(saved: Draft, @StringRes messageRes: Int) {
        val savedAltText = saved.imageAltText.orEmpty()
        persistEditedAltTextSafely(savedAltText)
        _uiState.update { current ->
            buildState(
                isLoading = false,
                isEditingLockedByPublishing = false,
                draft = saved,
                selectedChannel = current.selectedChannel,
                editedText = current.editedText,
                editedAltText = savedAltText,
                showBlankError = current.textErrorRes == R.string.preview_error_empty,
                selectedParagraphIndex = current.selectedParagraphIndex,
                isRewritingParagraph = current.isRewritingParagraph,
                isRegeneratingImage = current.isRegeneratingImage,
            )
        }
        _events.trySend(DraftPreviewEvent.ShowMessage(messageRes))
    }

    /** Bản nháp vừa có bài chờ đăng/đang đăng: khoá sửa cả nội dung lẫn alt text và báo cho người dùng. */
    private fun lockEditingByActivePublish() {
        _uiState.update {
            buildState(
                isLoading = false,
                isEditingLockedByPublishing = true,
                draft = it.draft,
                selectedChannel = it.selectedChannel,
                editedText = it.editedText,
                editedAltText = it.editedAltText,
                showBlankError = false,
                selectedParagraphIndex = it.selectedParagraphIndex,
                isRewritingParagraph = it.isRewritingParagraph,
                isRegeneratingImage = it.isRegeneratingImage,
            )
        }
        _events.trySend(DraftPreviewEvent.ShowMessage(R.string.preview_publishing_locked_warning))
    }

    /**
     * Giới hạn dung lượng lưu vào [SavedStateHandle] để tránh `TransactionTooLargeException`
     * khi người dùng soạn bài Facebook rất dài (tới 63.206 ký tự).
     */
    private fun persistEditedTextSafely(text: String) {
        if (text.length <= MAX_SAVED_STATE_CHARS) {
            savedStateHandle[KEY_EDITED_TEXT] = text
        } else {
            savedStateHandle.remove<String>(KEY_EDITED_TEXT)
        }
    }

    private fun persistEditedAltTextSafely(altText: String) {
        if (altText.length <= MAX_SAVED_STATE_CHARS) {
            savedStateHandle[KEY_EDITED_ALT_TEXT] = altText
        } else {
            savedStateHandle.remove<String>(KEY_EDITED_ALT_TEXT)
        }
    }

    private fun buildState(
        isLoading: Boolean,
        isEditingLockedByPublishing: Boolean,
        draft: Draft?,
        selectedChannel: ChannelType,
        editedText: String,
        editedAltText: String,
        showBlankError: Boolean,
        cachedWarnings: List<PrePublishWarning>? = null,
        selectedParagraphIndex: Int = 0,
        isRewritingParagraph: Boolean = false,
        isRegeneratingImage: Boolean = false,
    ): DraftPreviewUiState {
        val previewCount = DraftCharacterCounter.evaluate(editedText, selectedChannel)
        val draftChannelOverLimit = draft != null &&
            DraftCharacterCounter.evaluate(editedText, draft.channel).isOverLimit
        val errorRes = when {
            draftChannelOverLimit -> R.string.preview_error_over_limit
            showBlankError && editedText.isBlank() -> R.string.preview_error_empty
            else -> null
        }
        val hasUnsavedChanges = draft != null && !isEditingLockedByPublishing && editedText != draft.text
        val canSave = draft != null &&
            !isEditingLockedByPublishing &&
            !isRewritingParagraph &&
            DraftCharacterCounter.canSave(editedText, draft.channel)
        val paragraphs = DraftParagraphEditor.splitParagraphs(editedText)
        val clampedParagraphIndex = if (paragraphs.isEmpty()) {
            0
        } else {
            selectedParagraphIndex.coerceIn(0, paragraphs.lastIndex)
        }

        // Alt text (Issue #64): chỉ có ý nghĩa khi bản nháp có ảnh; so sánh sau chuẩn hoá để khoảng trắng thừa
        // không bị coi là thay đổi.
        val hasImage = draft?.imageUri != null
        val savedAltText = draft?.imageAltText
        val altTextCount = ImageAltTextCounter.evaluate(editedAltText)
        val hasUnsavedAltTextChanges = hasImage &&
            !isEditingLockedByPublishing &&
            ImageAltTextRules.normalize(editedAltText) != savedAltText

        return DraftPreviewUiState(
            isLoading = isLoading,
            isDraftNotFound = draft == null && !isLoading,
            isEditingLockedByPublishing = isEditingLockedByPublishing,
            draft = draft,
            selectedChannel = selectedChannel,
            editedText = editedText,
            characterCount = previewCount,
            hasUnsavedChanges = hasUnsavedChanges,
            canSave = canSave,
            textErrorRes = errorRes,
            prePublishWarnings = cachedWarnings ?: PrePublishWarningAnalyzer.analyze(editedText),
            paragraphs = paragraphs,
            selectedParagraphIndex = clampedParagraphIndex,
            isRewritingParagraph = isRewritingParagraph,
            isRegeneratingImage = isRegeneratingImage,
            isSuggestingOpening = _openingSuggestion.value is OpeningSuggestionUiState.Loading,
            hasImage = hasImage,
            isAltTextMissing = hasImage && savedAltText == null,
            editedAltText = editedAltText,
            altTextCount = altTextCount,
            hasUnsavedAltTextChanges = hasUnsavedAltTextChanges,
            canSaveAltText = hasUnsavedAltTextChanges && !altTextCount.isOverLimit,
            altTextErrorRes = if (altTextCount.isOverLimit) R.string.preview_alt_text_error_over_limit else null,
        )
    }

    companion object {
        const val ARG_DRAFT_ID = "draftId"
        const val MAX_SAVED_STATE_CHARS = 8_000
        private const val KEY_EDITED_TEXT = "preview_edited_text"
        private const val KEY_EDITED_ALT_TEXT = "preview_edited_alt_text"
        private const val KEY_SELECTED_CHANNEL = "preview_selected_channel"
    }
}
