package com.lttbdd.socialagent.feature.compose

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.core.model.SourceArticle
import com.lttbdd.socialagent.core.model.SourceKind
import com.lttbdd.socialagent.core.model.TopicBrief
import com.lttbdd.socialagent.data.imageinput.ImageImportException
import com.lttbdd.socialagent.data.imageinput.ImageImportFailure
import com.lttbdd.socialagent.data.imageinput.ImageImportRepository
import com.lttbdd.socialagent.data.imageinput.ImageNotes
import com.lttbdd.socialagent.data.imageinput.ImageNotesException
import com.lttbdd.socialagent.data.imageinput.ImageNotesFailure
import com.lttbdd.socialagent.data.source.ArticleFetchException
import com.lttbdd.socialagent.data.source.ArticleFetchFailure
import com.lttbdd.socialagent.data.source.SourceArticleRepository
import com.lttbdd.socialagent.data.source.SourceBriefIds
import com.lttbdd.socialagent.data.source.SourceUrl
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ViewModel quản lý biểu mẫu nhập topic, validation, khôi phục trạng thái qua [SavedStateHandle]
 * (an toàn khi process death) và đóng gói [com.lttbdd.socialagent.core.model.TopicBrief].
 *
 * Nhập từ URL (Issue #58): đọc bài qua [SourceArticleRepository], hiện bản xem trước và điền sẵn Topic bằng tiêu đề.
 * Nội dung bài không nằm trong UI state, [SavedStateHandle] hay `Bundle` điều hướng: bài được lưu trong repository
 * theo khoá phiên (để xoay màn hình/khôi phục tiến trình không mất bản xem trước) và theo `brief.id` khi bấm Tiếp tục.
 *
 * Nhập từ ảnh (Issue #59): ảnh được thu nhỏ, xóa EXIF và lưu tạm qua [ImageImportRepository] theo mã phiên;
 * [SavedStateHandle] chỉ giữ đường dẫn, nên xoay màn hình không mất ảnh và không gọi AI lại. Bấm Đọc ảnh gọi AI
 * một lần; đọc xong thì xóa file ảnh, hiện nội dung trích để người dùng sửa và điền sẵn Topic bằng tiêu đề.
 * Agent không tự chạy: bấm Tiếp tục mới gửi brief, nội dung trích đi theo cơ chế tư liệu nguồn của #58
 * (`TopicBrief.source` với [SourceKind.IMAGE_NOTES]). Nhập từ URL và Nhập từ ảnh không bật cùng lúc.
 */
@HiltViewModel
class ComposeViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val sourceArticles: SourceArticleRepository,
    private val imageImport: ImageImportRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        ComposeUiState(
            formState = restoreFormState(),
            urlImport = restoreUrlImportState(),
            imageImport = restoreImageImportState(),
        ),
    )
    val uiState: StateFlow<ComposeUiState> = _uiState.asStateFlow()

    private val _events = Channel<ComposeEvent>(Channel.BUFFERED)
    val events: Flow<ComposeEvent> = _events.receiveAsFlow()

    /** Lượt đọc bài đang chạy; huỷ khi người dùng bấm Huỷ, đổi URL hoặc tắt Nhập từ URL. */
    private var readJob: Job? = null

    /** Bài đầy đủ của bản xem trước hiện tại. Sau process death được nạp lại từ repository theo khoá phiên. */
    private var loadedArticle: SourceArticle? = null

    /** Mã phiên ảnh tạm (#59); giữ qua process death để tìm lại ảnh đã chọn. */
    private val imageSessionId: String = savedStateHandle.get<String>(KEY_IMAGE_SESSION)
        ?: UUID.randomUUID().toString().also { savedStateHandle[KEY_IMAGE_SESSION] = it }

    /** Lượt AI đọc ảnh đang chạy; hủy khi người dùng bấm Hủy hoặc tắt Nhập từ ảnh. */
    private var imageReadJob: Job? = null

    /** Đang chuẩn bị file cho camera: chặn bấm Chụp ảnh lặp. */
    private var captureJob: Job? = null

    init {
        if (_uiState.value.urlImport.status is UrlImportStatus.Preview) {
            viewModelScope.launch { reloadPreviewArticle() }
        }
        viewModelScope.launch { restoreImages() }
    }

    fun onTopicChanged(topic: String) {
        _uiState.update { current ->
            if (topic == current.formState.topic) return@update current
            savedStateHandle[KEY_TOPIC] = topic
            val updated = current.formState.copy(
                topic = topic,
                topicError = TopicFormValidator.validateTopic(topic),
            )
            current.copy(formState = updateValidity(updated))
        }
    }

    fun onTopicFocusLost() {
        _uiState.update { current ->
            val updated = current.formState.copy(
                topicError = TopicFormValidator.validateTopic(current.formState.topic),
            )
            current.copy(formState = updated)
        }
    }

    /**
     * Hợp nhất văn bản nhận dạng từ giọng nói vào trường chủ đề (Issue #57).
     * Không ghi đè nội dung đã có và không tự động gọi [onSubmit] để người dùng kiểm tra lại trước khi tiếp tục.
     */
    fun onVoiceTopicRecognized(transcript: String?) {
        val cleaned = transcript?.trim().orEmpty()
        if (cleaned.isEmpty()) return

        _uiState.update { current ->
            if (current.isSubmitting) return@update current
            val merged = VoiceTopicInput.mergeTopicText(current.formState.topic, cleaned)
            if (merged == current.formState.topic) return@update current
            savedStateHandle[KEY_TOPIC] = merged
            val updated = current.formState.copy(
                topic = merged,
                topicError = TopicFormValidator.validateTopic(merged),
            )
            current.copy(formState = updateValidity(updated))
        }
    }

    /**
     * Người dùng chọn một gợi ý topic (Issue #61): chỉ thay nội dung ô Topic, giữ nguyên các trường khác
     * và không tự gửi tạo bài.
     */
    fun onTopicSuggestionSelected(topic: String?) {
        val cleaned = topic?.trim().orEmpty()
        if (cleaned.isEmpty() || _uiState.value.isSubmitting) return
        onTopicChanged(cleaned)
    }

    /** Điền chủ đề/link được chia sẻ từ app khác (Issue #60); không tự động gửi tạo bài. */
    fun onSharedTopicReceived(sharedTopic: String) {
        val cleaned = sharedTopic.trim()
        if (cleaned.isEmpty() || _uiState.value.isSubmitting) return
        onTopicChanged(cleaned)
        // Nhớ nguyên văn đoạn được chia sẻ để Nhập từ URL (#58) biết Topic này do app khác điền, không phải người dùng gõ.
        savedStateHandle[KEY_SHARED_TOPIC] = cleaned
    }

    fun onGoalChanged(goal: String) {
        _uiState.update { current ->
            if (goal == current.formState.goal) return@update current
            savedStateHandle[KEY_GOAL] = goal
            val updated = current.formState.copy(
                goal = goal,
                goalError = TopicFormValidator.validateGoal(goal),
            )
            current.copy(formState = updateValidity(updated))
        }
    }

    fun onGoalFocusLost() {
        _uiState.update { current ->
            val updated = current.formState.copy(
                goalError = TopicFormValidator.validateGoal(current.formState.goal),
            )
            current.copy(formState = updated)
        }
    }

    fun onAudienceChanged(audience: String) {
        _uiState.update { current ->
            if (audience == current.formState.audience) return@update current
            savedStateHandle[KEY_AUDIENCE] = audience
            val updated = current.formState.copy(
                audience = audience,
                audienceError = TopicFormValidator.validateAudience(audience),
            )
            current.copy(formState = updateValidity(updated))
        }
    }

    fun onAudienceFocusLost() {
        _uiState.update { current ->
            val updated = current.formState.copy(
                audienceError = TopicFormValidator.validateAudience(current.formState.audience),
            )
            current.copy(formState = updated)
        }
    }

    fun onToneChanged(tone: String) {
        _uiState.update { current ->
            if (tone == current.formState.tone) return@update current
            savedStateHandle[KEY_TONE] = tone
            val updated = current.formState.copy(
                tone = tone,
                toneError = TopicFormValidator.validateTone(tone),
            )
            current.copy(formState = updateValidity(updated))
        }
    }

    fun onToneFocusLost() {
        _uiState.update { current ->
            val updated = current.formState.copy(
                toneError = TopicFormValidator.validateTone(current.formState.tone),
            )
            current.copy(formState = updated)
        }
    }

    fun onLanguageChanged(language: ContentLanguage) {
        _uiState.update { current ->
            if (language == current.formState.language) return@update current
            savedStateHandle[KEY_LANGUAGE] = language.name
            val updated = current.formState.copy(language = language)
            current.copy(formState = updateValidity(updated))
        }
    }

    fun onChannelToggled(channel: ChannelType, isSelected: Boolean) {
        _uiState.update { current ->
            val newChannels = if (isSelected) {
                current.formState.selectedChannels + channel
            } else {
                current.formState.selectedChannels - channel
            }
            if (newChannels == current.formState.selectedChannels) return@update current
            savedStateHandle[KEY_CHANNELS] = ArrayList(newChannels.map { it.name })
            val updated = current.formState.copy(
                selectedChannels = newChannels,
                channelsError = TopicFormValidator.validateChannels(newChannels),
            )
            current.copy(formState = updateValidity(updated))
        }
    }

    /**
     * Xác thực toàn bộ biểu mẫu. Nếu có trường lỗi, gắn thông báo lỗi tương ứng.
     * Trả về true nếu toàn bộ dữ liệu hợp lệ.
     */
    fun validate(): Boolean {
        val updatedState = _uiState.updateAndGet { current ->
            val state = current.formState
            val topicError = TopicFormValidator.validateTopic(state.topic)
            val goalError = TopicFormValidator.validateGoal(state.goal)
            val audienceError = TopicFormValidator.validateAudience(state.audience)
            val toneError = TopicFormValidator.validateTone(state.tone)
            val channelsError = TopicFormValidator.validateChannels(state.selectedChannels)

            val isValid = topicError == null &&
                goalError == null &&
                audienceError == null &&
                toneError == null &&
                channelsError == null

            val validatedForm = state.copy(
                topicError = topicError,
                goalError = goalError,
                audienceError = audienceError,
                toneError = toneError,
                channelsError = channelsError,
                isFormValid = isValid,
            )
            current.copy(formState = validatedForm)
        }
        return updatedState.formState.isFormValid
    }

    /**
     * Xác thực và bàn giao [com.lttbdd.socialagent.core.model.TopicBrief] qua [ComposeEvent.BriefSubmitted].
     * ViewModel màn tiến độ (#29) sở hữu lượt chạy agent; Compose không khởi chạy hoặc collect agent.
     * Chặn bấm lặp bằng cờ `isSubmitting` cho tới khi người dùng quay lại màn Tạo bài ([onSubmitReady]).
     *
     * Đang bật Nhập từ URL (#58) thì bắt buộc đã đọc được bài (có bản xem trước): chưa đọc, đang lỗi hoặc URL đã đổi
     * thì không gửi brief mà báo lỗi ở ô URL. Muốn nhập topic bằng tay thì tắt Nhập từ URL.
     */
    fun onSubmit() {
        val current = _uiState.value
        if (current.isSubmitting || current.urlImport.isLoading || current.imageImport.isBusy) return
        val formValid = validate()
        val preview = current.urlImport.status as? UrlImportStatus.Preview
        val articleMissing = current.urlImport.isEnabled && preview == null
        if (articleMissing) {
            _uiState.update {
                it.copy(urlImport = it.urlImport.copy(urlError = R.string.compose_url_error_read_first))
            }
        }
        if (!formValid || articleMissing) return

        if (current.imageImport.isEnabled) {
            submitWithImageNotes(_uiState.value.formState.toTopicBrief(), current.imageImport)
            return
        }

        if (!current.urlImport.isEnabled) {
            submitBrief(_uiState.value.formState.toTopicBrief())
            return
        }

        // Nhập từ URL (#58): lưu bài theo brief.id trước khi điều hướng; Bundle chỉ mang các trường ngắn của brief.
        // Id dạng SourceBriefIds cho agent biết brief này bắt buộc có bài nguồn, kể cả sau khi khôi phục tiến trình.
        val brief = _uiState.value.formState.toTopicBrief(id = SourceBriefIds.newId())
        _uiState.update { it.copy(isSubmitting = true) }
        viewModelScope.launch {
            try {
                val article = loadedArticle ?: savedStateHandle.get<String>(KEY_SOURCE_KEY)?.let {
                    sourceArticles.find(it)
                }
                if (article == null) {
                    clearPreview()
                    _uiState.update {
                        it.copy(
                            isSubmitting = false,
                            urlImport = it.urlImport.copy(
                                status = UrlImportStatus.Idle,
                                urlError = R.string.compose_url_error_expired,
                            ),
                        )
                    }
                    return@launch
                }
                val briefWithSource = brief.copy(source = article)
                sourceArticles.save(briefWithSource.id, article)
                submitBrief(briefWithSource)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        urlImport = it.urlImport.copy(status = UrlImportStatus.Error(ArticleFetchFailure.UNKNOWN)),
                    )
                }
            }
        }
    }

    private fun submitBrief(brief: TopicBrief) {
        _uiState.update { current ->
            current.copy(submittedBrief = brief, isSubmitting = true)
        }
        _events.trySend(ComposeEvent.BriefSubmitted(brief, R.string.compose_submit_success))
    }

    /**
     * Bật/tắt Nhập từ URL. Tắt khi đang đọc bài thì huỷ lượt đọc; bản xem trước được giữ nếu người dùng bật lại.
     * Bật Nhập từ URL thì tắt Nhập từ ảnh (#59): brief chỉ có một tư liệu nguồn.
     */
    fun onUrlImportToggled(enabled: Boolean) {
        val current = _uiState.value
        if (current.isSubmitting || current.urlImport.isEnabled == enabled) return
        if (enabled && current.imageImport.isEnabled) setImageImportEnabled(false)
        setUrlImportEnabled(enabled)
    }

    private fun setUrlImportEnabled(enabled: Boolean) {
        savedStateHandle[KEY_URL_ENABLED] = enabled
        if (!enabled && _uiState.value.urlImport.isLoading) cancelRead()
        _uiState.update { it.copy(urlImport = it.urlImport.copy(isEnabled = enabled, urlError = null)) }
    }

    /** Người dùng sửa URL: bỏ lỗi cũ; URL khác với bài đang xem trước thì bỏ bản xem trước (đã cũ). */
    fun onUrlChanged(url: String) {
        val current = _uiState.value.urlImport
        if (url == current.url) return
        savedStateHandle[KEY_URL] = url
        val status = current.status
        val keepPreview = status is UrlImportStatus.Preview && url.trim() == status.requestedUrl
        if (status is UrlImportStatus.Loading) readJob?.cancel()
        if (status is UrlImportStatus.Preview && !keepPreview) clearPreview()
        _uiState.update {
            it.copy(
                urlImport = it.urlImport.copy(
                    url = url,
                    urlError = null,
                    status = if (keepPreview) status else UrlImportStatus.Idle,
                ),
            )
        }
    }

    /**
     * Bấm Đọc bài (hoặc Thử lại): URL sai định dạng thì báo lỗi ngay và không gửi request.
     * Đọc được thì hiện bản xem trước và điền sẵn Topic bằng tiêu đề; các trường brief khác giữ nguyên.
     */
    fun onReadArticle() {
        val state = _uiState.value
        if (state.isSubmitting || state.urlImport.isLoading) return
        val requestedUrl = state.urlImport.url.trim()
        if (SourceUrl.parse(requestedUrl) == null) {
            _uiState.update { it.copy(urlImport = it.urlImport.copy(urlError = R.string.compose_url_error_invalid)) }
            return
        }

        clearPreview()
        _uiState.update {
            it.copy(urlImport = it.urlImport.copy(urlError = null, status = UrlImportStatus.Loading))
        }
        readJob = viewModelScope.launch {
            try {
                val article = sourceArticles.read(requestedUrl)
                val key = UUID.randomUUID().toString()
                sourceArticles.save(key, article)
                showPreview(key, requestedUrl, article)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ArticleFetchException) {
                showReadError(UrlImportStatus.Error(error.failure, error.httpCode))
            } catch (_: Exception) {
                showReadError(UrlImportStatus.Error(ArticleFetchFailure.UNKNOWN))
            }
        }
    }

    /** Huỷ lượt đọc bài đang chạy (dừng cả request mạng). URL vẫn giữ nguyên để đọc lại. */
    fun onCancelReadArticle() {
        if (!_uiState.value.urlImport.isLoading) return
        cancelRead()
    }

    private fun cancelRead() {
        readJob?.cancel()
        readJob = null
        _uiState.update { it.copy(urlImport = it.urlImport.copy(status = UrlImportStatus.Idle)) }
    }

    private fun showReadError(error: UrlImportStatus.Error) {
        _uiState.update { it.copy(urlImport = it.urlImport.copy(status = error)) }
    }

    private fun showPreview(key: String, requestedUrl: String, article: SourceArticle) {
        val preview = UrlImportStatus.Preview(
            requestedUrl = requestedUrl,
            sourceUrl = article.url,
            title = article.title,
            siteName = article.siteName,
            excerpt = SourcePreviewExcerpt.of(article.text),
        )
        loadedArticle = article
        savedStateHandle[KEY_SOURCE_KEY] = key
        savedStateHandle[KEY_PREVIEW_REQUESTED_URL] = preview.requestedUrl
        savedStateHandle[KEY_PREVIEW_SOURCE_URL] = preview.sourceUrl
        savedStateHandle[KEY_PREVIEW_TITLE] = preview.title
        savedStateHandle[KEY_PREVIEW_SITE] = preview.siteName
        savedStateHandle[KEY_PREVIEW_EXCERPT] = preview.excerpt
        _uiState.update { current ->
            current.copy(
                formState = prefillTopic(current.formState, preview.title, requestedUrl) ?: current.formState,
                urlImport = current.urlImport.copy(status = preview),
            )
        }
    }

    /**
     * Điền Topic bằng tiêu đề (bài nguồn #58 hoặc nội dung trích từ ảnh #59) khi chắc chắn Topic không phải do
     * người dùng tự viết:
     * - Topic còn trống, hoặc đang là tiêu đề đã điền tự động lần trước;
     * - Topic đúng bằng link đang đọc (dán link vào ô Topic);
     * - Topic là đoạn chữ app khác chia sẻ sang (#60), chưa bị sửa, và có chứa link đang đọc.
     *
     * Topic người dùng tự gõ được giữ nguyên, kể cả khi trong đó có link (ví dụ "Phân tích bài này: <link>").
     * Không đoán nguồn gốc Topic bằng việc Topic có chứa link hay không. Trả về `null` nếu không đổi.
     */
    private fun prefillTopic(form: TopicFormState, title: String, requestedUrl: String? = null): TopicFormState? {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return null
        val topic = form.topic.trim()
        val autoFilled = savedStateHandle.get<String>(KEY_AUTO_TOPIC)
        val shared = savedStateHandle.get<String>(KEY_SHARED_TOPIC)
        val isUneditedSharedLink = requestedUrl != null && shared != null && topic == shared && shared.contains(requestedUrl)
        val replaceable = topic.isEmpty() || topic == autoFilled ||
            (requestedUrl != null && topic == requestedUrl) || isUneditedSharedLink
        if (!replaceable || topic == cleanTitle) return null
        savedStateHandle[KEY_TOPIC] = cleanTitle
        savedStateHandle[KEY_AUTO_TOPIC] = cleanTitle
        return updateValidity(form.copy(topic = cleanTitle, topicError = null))
    }

    /** Sau process death: nạp lại bài đầy đủ từ repository; cache đã bị dọn thì bỏ bản xem trước và nhờ đọc lại. */
    private suspend fun reloadPreviewArticle() {
        val key = savedStateHandle.get<String>(KEY_SOURCE_KEY) ?: return
        val article = try {
            sourceArticles.find(key)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        // Người dùng đã đọc bài khác trong lúc chờ thì bỏ kết quả này.
        if (savedStateHandle.get<String>(KEY_SOURCE_KEY) != key) return
        if (article != null) {
            loadedArticle = article
            return
        }
        clearPreview()
        _uiState.update { current ->
            if (current.urlImport.status !is UrlImportStatus.Preview) return@update current
            current.copy(
                urlImport = current.urlImport.copy(
                    status = UrlImportStatus.Idle,
                    urlError = R.string.compose_url_error_expired,
                ),
            )
        }
    }

    private fun clearPreview() {
        loadedArticle = null
        PREVIEW_KEYS.forEach { savedStateHandle.remove<String>(it) }
    }

    /**
     * Bật/tắt Nhập từ ảnh (#59). Tắt khi đang đọc thì hủy lượt đọc; ảnh và nội dung trích được giữ nếu bật lại.
     * Bật Nhập từ ảnh thì tắt Nhập từ URL.
     */
    fun onImageImportToggled(enabled: Boolean) {
        val current = _uiState.value
        if (current.isSubmitting || current.imageImport.isEnabled == enabled) return
        if (enabled && current.urlImport.isEnabled) setUrlImportEnabled(false)
        setImageImportEnabled(enabled)
    }

    private fun setImageImportEnabled(enabled: Boolean) {
        savedStateHandle[KEY_IMAGE_ENABLED] = enabled
        if (!enabled && _uiState.value.imageImport.isReading) cancelImageRead()
        updateImageImport { it.copy(isEnabled = enabled, message = null, notesError = null) }
    }

    /**
     * Ảnh chọn từ Photo Picker ([uris] dạng chuỗi). Chỉ nhận tới đủ [ImageImportUiState.MAX_IMAGES] ảnh, ảnh thừa
     * bị bỏ qua kèm thông báo. Mỗi ảnh được thu nhỏ, xóa EXIF và lưu tạm theo thứ tự chọn.
     */
    fun onImagesPicked(uris: List<String>) {
        if (uris.isEmpty()) return
        val state = _uiState.value
        val image = state.imageImport
        if (state.isSubmitting || !image.isEnabled || image.isReading) return
        val capacity = (ImageImportUiState.MAX_IMAGES - image.images.size - image.processingCount).coerceAtLeast(0)
        val accepted = uris.take(capacity)
        updateImageImport {
            it.copy(
                processingCount = it.processingCount + accepted.size,
                message = if (accepted.size < uris.size) R.string.compose_image_limit else null,
                status = it.status.withoutError(),
            )
        }
        if (accepted.isEmpty()) return
        viewModelScope.launch {
            accepted.forEach { uri -> importImage { imageImport.importPicked(imageSessionId, uri) } }
        }
    }

    /** Bấm Chụp ảnh: tạo file tạm rồi yêu cầu Fragment mở camera hệ thống ([ComposeEvent.LaunchCamera]). */
    fun onTakePhotoRequested() {
        val state = _uiState.value
        if (state.isSubmitting || !state.imageImport.isEnabled || !state.imageImport.canAddImages) return
        if (captureJob?.isActive == true) return
        captureJob = viewModelScope.launch {
            try {
                val target = imageImport.createCaptureTarget(imageSessionId)
                savedStateHandle[KEY_IMAGE_PENDING_CAPTURE] = target.path
                _events.send(ComposeEvent.LaunchCamera(target.uri))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                updateImageImport { it.copy(message = R.string.compose_image_camera_failed) }
            }
        }
    }

    /** Kết quả camera. Hủy chụp thì xóa file rỗng; chụp xong thì xử lý như ảnh chọn. */
    fun onPhotoCaptured(success: Boolean) {
        val path = takePendingCapture() ?: return
        val image = _uiState.value.imageImport
        if (!success || image.images.size + image.processingCount >= ImageImportUiState.MAX_IMAGES) {
            viewModelScope.launch { deleteQuietly(listOf(path)) }
            return
        }
        updateImageImport {
            it.copy(processingCount = it.processingCount + 1, message = null, status = it.status.withoutError())
        }
        viewModelScope.launch { importImage { imageImport.importCaptured(imageSessionId, path) } }
    }

    /** Máy không có ứng dụng camera: xóa file chụp đã tạo và báo cho người dùng. */
    fun onCameraUnavailable() {
        takePendingCapture()?.let { path -> viewModelScope.launch { deleteQuietly(listOf(path)) } }
        updateImageImport { it.copy(message = R.string.compose_image_camera_unavailable) }
    }

    /** Xóa một ảnh khỏi danh sách và xóa luôn file tạm. */
    fun onImageRemoved(path: String) {
        val state = _uiState.value
        val image = state.imageImport
        if (state.isSubmitting || image.isReading || path !in image.images) return
        setImages(image.images - path)
        updateImageImport { it.copy(message = null, status = it.status.withoutError()) }
        viewModelScope.launch { deleteQuietly(listOf(path)) }
    }

    /**
     * Bấm Đọc ảnh (hoặc Thử lại): một lượt AI đọc tất cả ảnh. Đọc xong thì xóa file ảnh tạm, hiện nội dung trích
     * để sửa và điền sẵn Topic bằng tiêu đề; agent không tự chạy.
     */
    fun onReadImages() {
        val state = _uiState.value
        val image = state.imageImport
        if (state.isSubmitting || !image.isEnabled || !image.canRead) return
        val paths = image.images
        updateImageImport { it.copy(status = ImageReadStatus.Reading, message = null) }
        imageReadJob = viewModelScope.launch {
            try {
                val notes = imageImport.read(paths)
                showImageNotes(paths, notes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ImageNotesException) {
                if (error.failure == ImageNotesFailure.IMAGES_MISSING) dropMissingImages()
                updateImageImport { it.copy(status = ImageReadStatus.Error(error.failure)) }
            } catch (_: Exception) {
                updateImageImport { it.copy(status = ImageReadStatus.Error(ImageNotesFailure.UNKNOWN)) }
            }
        }
    }

    /** Hủy lượt đọc ảnh (dừng cả request tới AI). Ảnh vẫn giữ để đọc lại. */
    fun onCancelReadImages() {
        if (!_uiState.value.imageImport.isReading) return
        cancelImageRead()
    }

    /** Người dùng sửa nội dung trích từ ảnh. */
    fun onImageNotesChanged(text: String) {
        val image = _uiState.value.imageImport
        if (image.notes == null || text == image.notes) return
        savedStateHandle[KEY_IMAGE_NOTES] = text
        updateImageImport { it.copy(notes = text, notesError = null) }
    }

    private fun cancelImageRead() {
        imageReadJob?.cancel()
        imageReadJob = null
        updateImageImport { it.copy(status = ImageReadStatus.Idle) }
    }

    private suspend fun showImageNotes(paths: List<String>, notes: ImageNotes) {
        val text = notes.toEditableText()
        savedStateHandle[KEY_IMAGE_NOTES] = text
        savedStateHandle[KEY_IMAGE_READ_COUNT] = paths.size
        setImages(_uiState.value.imageImport.images - paths.toSet())
        _uiState.update { current ->
            current.copy(
                formState = prefillTopic(current.formState, notes.title) ?: current.formState,
                imageImport = current.imageImport.copy(
                    status = ImageReadStatus.Idle,
                    notes = text,
                    readImageCount = paths.size,
                    notesError = null,
                ),
            )
        }
        // Đọc xong thì không giữ ảnh nữa (Quy tắc 5, không lưu ảnh lâu dài).
        deleteQuietly(paths)
    }

    /** Chuẩn bị một ảnh; lỗi được báo bằng thông báo ngắn, các ảnh khác vẫn tiếp tục. */
    private suspend fun importImage(load: suspend () -> String) {
        var path: String? = null
        var failure: ImageImportFailure? = null
        try {
            path = load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ImageImportException) {
            failure = error.failure
        } catch (_: Exception) {
            failure = ImageImportFailure.UNREADABLE
        } finally {
            val added = path
            if (added != null) setImages(_uiState.value.imageImport.images + added)
            updateImageImport { current ->
                current.copy(
                    processingCount = (current.processingCount - 1).coerceAtLeast(0),
                    message = failure?.let(ImageImportMessages::importErrorRes) ?: current.message,
                )
            }
        }
    }

    /**
     * Nộp brief khi đang bật Nhập từ ảnh. Chưa chọn ảnh nào thì nộp như topic thường; đã chọn ảnh mà chưa đọc thì
     * nhắc bấm Đọc ảnh; nội dung trích bị xóa trống thì báo lỗi ở ô nội dung.
     */
    private fun submitWithImageNotes(brief: TopicBrief, image: ImageImportUiState) {
        val notes = image.notes?.trim()
        if (notes == null) {
            if (image.images.isNotEmpty()) {
                updateImageImport { it.copy(message = R.string.compose_image_not_read) }
            } else {
                submitBrief(brief)
            }
            return
        }
        if (notes.isEmpty()) {
            updateImageImport { it.copy(notesError = R.string.compose_image_notes_empty) }
            return
        }
        val article = SourceArticle(
            url = "",
            title = notesTitle(notes),
            siteName = "",
            text = notes,
            kind = SourceKind.IMAGE_NOTES,
            imageCount = image.readImageCount.coerceAtLeast(1),
        )
        _uiState.update { it.copy(isSubmitting = true) }
        viewModelScope.launch {
            try {
                // Cùng cơ chế với #58: nội dung không đi qua Bundle điều hướng mà lưu theo brief.id.
                sourceArticles.save(brief.id, article)
                submitBrief(brief.copy(source = article))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _uiState.update { it.copy(isSubmitting = false) }
                updateImageImport { it.copy(message = R.string.compose_image_error_storage) }
            }
        }
    }

    /** Tiêu đề lấy từ dòng đầu của nội dung đã sửa (người dùng có thể đã sửa tiêu đề). */
    private fun notesTitle(notes: String): String =
        notes.lineSequence().map { it.removePrefix(ImageNotes.BULLET).trim() }.firstOrNull { it.isNotEmpty() }
            .orEmpty()
            .take(NOTES_TITLE_MAX_CHARS)

    /** Sau xoay màn hình hoặc process death: dọn ảnh tạm của phiên cũ và bỏ ảnh đã bị hệ thống xóa. */
    private suspend fun restoreImages() {
        try {
            imageImport.pruneOtherSessions(imageSessionId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Dọn lần sau.
        }
        if (_uiState.value.imageImport.images.isNotEmpty() && dropMissingImages()) {
            updateImageImport { it.copy(message = R.string.compose_image_error_images_missing) }
        }
    }

    /** Bỏ khỏi danh sách những ảnh không còn file. Trả về `true` nếu có ảnh bị bỏ. */
    private suspend fun dropMissingImages(): Boolean {
        val current = _uiState.value.imageImport.images
        val existing = try {
            imageImport.existing(current).toSet()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        val kept = _uiState.value.imageImport.images.filter { it in existing || it !in current }
        if (kept.size == _uiState.value.imageImport.images.size) return false
        setImages(kept)
        return true
    }

    private fun takePendingCapture(): String? =
        savedStateHandle.get<String>(KEY_IMAGE_PENDING_CAPTURE)?.also {
            savedStateHandle.remove<String>(KEY_IMAGE_PENDING_CAPTURE)
        }

    private fun setImages(images: List<String>) {
        savedStateHandle[KEY_IMAGE_PATHS] = ArrayList(images)
        updateImageImport { it.copy(images = images) }
    }

    private suspend fun deleteQuietly(paths: List<String>) {
        try {
            imageImport.delete(paths)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // File tạm sót lại sẽ bị dọn khi màn hình đóng hoặc ở lần mở sau.
        }
    }

    private inline fun updateImageImport(crossinline transform: (ImageImportUiState) -> ImageImportUiState) {
        _uiState.update { it.copy(imageImport = transform(it.imageImport)) }
    }

    private fun ImageReadStatus.withoutError(): ImageReadStatus =
        if (this is ImageReadStatus.Error) ImageReadStatus.Idle else this

    /** Màn Tạo bài đóng hẳn: xóa mọi ảnh tạm của phiên (chạy nền, không chờ). */
    override fun onCleared() {
        imageImport.releaseSession(imageSessionId)
        super.onCleared()
    }

    /** Cho phép gửi lại khi màn Tạo bài hiển thị lại (ví dụ sau khi người dùng bấm Quay lại). */
    fun onSubmitReady() {
        if (!_uiState.value.isSubmitting) return
        _uiState.update { it.copy(isSubmitting = false) }
    }

    private fun restoreFormState(): TopicFormState {
        val topic = savedStateHandle.get<String>(KEY_TOPIC).orEmpty()
        val goal = savedStateHandle.get<String>(KEY_GOAL).orEmpty()
        val audience = savedStateHandle.get<String>(KEY_AUDIENCE).orEmpty()
        val tone = savedStateHandle.get<String>(KEY_TONE).orEmpty()
        val language = savedStateHandle.get<String>(KEY_LANGUAGE)
            ?.let { name -> ContentLanguage.entries.firstOrNull { it.name == name } }
            ?: ContentLanguage.VI
        val channels = savedStateHandle.get<List<String>>(KEY_CHANNELS)
            ?.mapNotNull { name -> ChannelType.entries.firstOrNull { it.name == name } }
            ?.toSet()
            ?: emptySet()

        return updateValidity(
            TopicFormState(
                topic = topic,
                goal = goal,
                audience = audience,
                tone = tone,
                language = language,
                selectedChannels = channels,
            ),
        )
    }

    private fun restoreUrlImportState(): UrlImportUiState {
        val preview = savedStateHandle.get<String>(KEY_SOURCE_KEY)?.let {
            val requestedUrl = savedStateHandle.get<String>(KEY_PREVIEW_REQUESTED_URL)
            val sourceUrl = savedStateHandle.get<String>(KEY_PREVIEW_SOURCE_URL)
            val title = savedStateHandle.get<String>(KEY_PREVIEW_TITLE)
            if (requestedUrl == null || sourceUrl == null || title == null) return@let null
            UrlImportStatus.Preview(
                requestedUrl = requestedUrl,
                sourceUrl = sourceUrl,
                title = title,
                siteName = savedStateHandle.get<String>(KEY_PREVIEW_SITE).orEmpty(),
                excerpt = savedStateHandle.get<String>(KEY_PREVIEW_EXCERPT).orEmpty(),
            )
        }
        return UrlImportUiState(
            isEnabled = savedStateHandle.get<Boolean>(KEY_URL_ENABLED) ?: false,
            url = savedStateHandle.get<String>(KEY_URL).orEmpty(),
            status = preview ?: UrlImportStatus.Idle,
        )
    }

    private fun restoreImageImportState(): ImageImportUiState = ImageImportUiState(
        isEnabled = savedStateHandle.get<Boolean>(KEY_IMAGE_ENABLED) ?: false,
        images = savedStateHandle.get<List<String>>(KEY_IMAGE_PATHS).orEmpty(),
        notes = savedStateHandle.get<String>(KEY_IMAGE_NOTES),
        readImageCount = savedStateHandle.get<Int>(KEY_IMAGE_READ_COUNT) ?: 0,
    )

    private fun updateValidity(state: TopicFormState): TopicFormState {
        val valid = TopicFormValidator.isFormValid(
            topic = state.topic,
            goal = state.goal,
            audience = state.audience,
            tone = state.tone,
            channels = state.selectedChannels,
        )
        return state.copy(isFormValid = valid)
    }

    private companion object {
        const val KEY_TOPIC = "compose_topic"
        const val KEY_GOAL = "compose_goal"
        const val KEY_AUDIENCE = "compose_audience"
        const val KEY_TONE = "compose_tone"
        const val KEY_LANGUAGE = "compose_language"
        const val KEY_CHANNELS = "compose_channels"

        // Nhập từ URL (#58): chỉ lưu chuỗi ngắn; nội dung bài nằm trong repository theo KEY_SOURCE_KEY.
        const val KEY_URL_ENABLED = "compose_url_enabled"
        const val KEY_URL = "compose_url"
        // Tiêu đề đã điền tự động vào Topic, dùng chung cho Nhập từ URL và Nhập từ ảnh (#59).
        const val KEY_AUTO_TOPIC = "compose_url_auto_topic"
        const val KEY_SHARED_TOPIC = "compose_shared_topic"
        const val KEY_SOURCE_KEY = "compose_source_key"
        const val KEY_PREVIEW_REQUESTED_URL = "compose_source_requested_url"
        const val KEY_PREVIEW_SOURCE_URL = "compose_source_url"
        const val KEY_PREVIEW_TITLE = "compose_source_title"
        const val KEY_PREVIEW_SITE = "compose_source_site"
        const val KEY_PREVIEW_EXCERPT = "compose_source_excerpt"

        // Nhập từ ảnh (#59): chỉ lưu đường dẫn ảnh tạm và nội dung trích (chữ), không lưu dữ liệu ảnh.
        const val KEY_IMAGE_ENABLED = "compose_image_enabled"
        const val KEY_IMAGE_SESSION = "compose_image_session"
        const val KEY_IMAGE_PATHS = "compose_image_paths"
        const val KEY_IMAGE_PENDING_CAPTURE = "compose_image_pending_capture"
        const val KEY_IMAGE_NOTES = "compose_image_notes"
        const val KEY_IMAGE_READ_COUNT = "compose_image_read_count"
        const val NOTES_TITLE_MAX_CHARS = 200

        val PREVIEW_KEYS = listOf(
            KEY_SOURCE_KEY,
            KEY_PREVIEW_REQUESTED_URL,
            KEY_PREVIEW_SOURCE_URL,
            KEY_PREVIEW_TITLE,
            KEY_PREVIEW_SITE,
            KEY_PREVIEW_EXCERPT,
        )
    }
}
