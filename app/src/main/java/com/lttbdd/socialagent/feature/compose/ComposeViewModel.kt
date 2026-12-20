package com.lttbdd.socialagent.feature.compose

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.core.model.SourceArticle
import com.lttbdd.socialagent.core.model.TopicBrief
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
 */
@HiltViewModel
class ComposeViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val sourceArticles: SourceArticleRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        ComposeUiState(formState = restoreFormState(), urlImport = restoreUrlImportState()),
    )
    val uiState: StateFlow<ComposeUiState> = _uiState.asStateFlow()

    private val _events = Channel<ComposeEvent>(Channel.BUFFERED)
    val events: Flow<ComposeEvent> = _events.receiveAsFlow()

    /** Lượt đọc bài đang chạy; huỷ khi người dùng bấm Huỷ, đổi URL hoặc tắt Nhập từ URL. */
    private var readJob: Job? = null

    /** Bài đầy đủ của bản xem trước hiện tại. Sau process death được nạp lại từ repository theo khoá phiên. */
    private var loadedArticle: SourceArticle? = null

    init {
        if (_uiState.value.urlImport.status is UrlImportStatus.Preview) {
            viewModelScope.launch { reloadPreviewArticle() }
        }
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
        if (current.isSubmitting || current.urlImport.isLoading) return
        val formValid = validate()
        val preview = current.urlImport.status as? UrlImportStatus.Preview
        val articleMissing = current.urlImport.isEnabled && preview == null
        if (articleMissing) {
            _uiState.update {
                it.copy(urlImport = it.urlImport.copy(urlError = R.string.compose_url_error_read_first))
            }
        }
        if (!formValid || articleMissing) return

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

    /** Bật/tắt Nhập từ URL. Tắt khi đang đọc bài thì huỷ lượt đọc; bản xem trước được giữ nếu người dùng bật lại. */
    fun onUrlImportToggled(enabled: Boolean) {
        val current = _uiState.value
        if (current.isSubmitting || current.urlImport.isEnabled == enabled) return
        savedStateHandle[KEY_URL_ENABLED] = enabled
        if (!enabled && current.urlImport.isLoading) cancelRead()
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
     * Điền Topic bằng tiêu đề bài khi chắc chắn Topic không phải do người dùng tự viết:
     * - Topic còn trống, hoặc đang là tiêu đề đã điền tự động lần trước;
     * - Topic đúng bằng link đang đọc (dán link vào ô Topic);
     * - Topic là đoạn chữ app khác chia sẻ sang (#60), chưa bị sửa, và có chứa link đang đọc.
     *
     * Topic người dùng tự gõ được giữ nguyên, kể cả khi trong đó có link (ví dụ "Phân tích bài này: <link>").
     * Không đoán nguồn gốc Topic bằng việc Topic có chứa link hay không. Trả về `null` nếu không đổi.
     */
    private fun prefillTopic(form: TopicFormState, title: String, requestedUrl: String): TopicFormState? {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return null
        val topic = form.topic.trim()
        val autoFilled = savedStateHandle.get<String>(KEY_AUTO_TOPIC)
        val shared = savedStateHandle.get<String>(KEY_SHARED_TOPIC)
        val isUneditedSharedLink = shared != null && topic == shared && shared.contains(requestedUrl)
        val replaceable = topic.isEmpty() || topic == autoFilled || topic == requestedUrl || isUneditedSharedLink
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
        const val KEY_AUTO_TOPIC = "compose_url_auto_topic"
        const val KEY_SHARED_TOPIC = "compose_shared_topic"
        const val KEY_SOURCE_KEY = "compose_source_key"
        const val KEY_PREVIEW_REQUESTED_URL = "compose_source_requested_url"
        const val KEY_PREVIEW_SOURCE_URL = "compose_source_url"
        const val KEY_PREVIEW_TITLE = "compose_source_title"
        const val KEY_PREVIEW_SITE = "compose_source_site"
        const val KEY_PREVIEW_EXCERPT = "compose_source_excerpt"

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
