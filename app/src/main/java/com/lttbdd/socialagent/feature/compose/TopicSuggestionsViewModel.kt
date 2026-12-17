package com.lttbdd.socialagent.feature.compose

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.data.suggestion.SuggestionException
import com.lttbdd.socialagent.data.suggestion.SuggestionFailure
import com.lttbdd.socialagent.data.suggestion.TopicSuggestionRepository
import com.lttbdd.socialagent.data.suggestion.TopicSuggestionSet
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Trạng thái hộp Gợi ý topic (#61). */
sealed interface TopicSuggestionsUiState {
    /** Đang đọc lượt gợi ý đã lưu. */
    data object Initial : TopicSuggestionsUiState

    /** Đang tạo gợi ý (đọc nguồn + gọi AI); hủy được. */
    data object Loading : TopicSuggestionsUiState

    /**
     * Có gợi ý để chọn. [refreshError] khác null khi lần làm mới gần nhất lỗi (ví dụ mất mạng):
     * vẫn hiện [set] cũ kèm thông báo lỗi.
     */
    data class Content(
        val set: TopicSuggestionSet,
        val refreshError: SuggestionFailure? = null,
    ) : TopicSuggestionsUiState

    /** Không có bài nào có số liệu và không tải được xu hướng: không gọi AI. */
    data object Empty : TopicSuggestionsUiState

    data class Error(val failure: SuggestionFailure) : TopicSuggestionsUiState

    /** Người dùng đã hủy lượt tạo đầu tiên (chưa có gợi ý nào để hiện). */
    data object Cancelled : TopicSuggestionsUiState
}

/**
 * ViewModel của [TopicSuggestionsBottomSheet].
 *
 * - Mở hộp: có lượt đã lưu cùng ngôn ngữ thì hiện ngay (kèm "Cập nhật lúc …"), không gọi AI;
 *   chưa có thì tự tạo một lượt (tương ứng lần bấm nút Gợi ý topic).
 * - Mỗi lần bấm Làm mới/Thử lại gọi [TopicSuggestionRepository.generate] đúng một lần; bấm thêm khi đang tạo bị bỏ qua.
 * - Hủy hoặc đóng hộp hủy coroutine, nên hủy luôn request AI đang chạy.
 * - Sau khi tiến trình bị hệ thống thu hồi, không tự gọi lại AI (cờ [KEY_AUTO_STARTED]): người dùng bấm lại nếu cần.
 */
@HiltViewModel
class TopicSuggestionsViewModel @Inject constructor(
    private val repository: TopicSuggestionRepository,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val language: ContentLanguage = savedStateHandle.get<String>(ARG_LANGUAGE)
        ?.let { name -> ContentLanguage.entries.firstOrNull { it.name == name } }
        ?: ContentLanguage.VI

    private val _uiState = MutableStateFlow<TopicSuggestionsUiState>(TopicSuggestionsUiState.Initial)
    val uiState: StateFlow<TopicSuggestionsUiState> = _uiState.asStateFlow()

    /** Lượt gợi ý đang hiển thị (để giữ lại khi làm mới lỗi hoặc bị hủy). */
    private var shown: TopicSuggestionSet? = null
    private var generateJob: Job? = null

    init {
        viewModelScope.launch {
            val cached = repository.cached()?.takeIf { it.language == language && it.suggestions.isNotEmpty() }
            if (cached != null) {
                shown = cached
                _uiState.value = TopicSuggestionsUiState.Content(cached)
            } else if (savedStateHandle.get<Boolean>(KEY_AUTO_STARTED) == true) {
                _uiState.value = TopicSuggestionsUiState.Cancelled
            } else {
                savedStateHandle[KEY_AUTO_STARTED] = true
                generate()
            }
        }
    }

    /** Nút Làm mới, Thử lại hoặc Tạo gợi ý. */
    fun onGenerate() {
        generate()
    }

    fun onCancel() {
        val job = generateJob ?: return
        if (!job.isActive) return
        job.cancel()
        generateJob = null
        _uiState.value = shown?.let { TopicSuggestionsUiState.Content(it) } ?: TopicSuggestionsUiState.Cancelled
    }

    private fun generate() {
        if (generateJob?.isActive == true) return
        _uiState.value = TopicSuggestionsUiState.Loading
        generateJob = viewModelScope.launch {
            val next = try {
                val set = repository.generate(language)
                shown = set
                TopicSuggestionsUiState.Content(set)
            } catch (error: CancellationException) {
                throw error
            } catch (error: SuggestionException) {
                failed(error.failure)
            } catch (_: Exception) {
                failed(SuggestionFailure.UNKNOWN)
            }
            _uiState.value = next
        }
    }

    private fun failed(failure: SuggestionFailure): TopicSuggestionsUiState {
        val previous = shown
        return when {
            previous != null -> TopicSuggestionsUiState.Content(previous, refreshError = failure)
            failure == SuggestionFailure.NO_SOURCES -> TopicSuggestionsUiState.Empty
            else -> TopicSuggestionsUiState.Error(failure)
        }
    }

    companion object {
        const val ARG_LANGUAGE = "topic_suggestions_language"
        internal const val KEY_AUTO_STARTED = "topic_suggestions_auto_started"
    }
}
