package com.lttbdd.socialagent.feature.analytics

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.data.analytics.ReportLanguage
import com.lttbdd.socialagent.data.analytics.WeeklyReportGenerationEvent
import com.lttbdd.socialagent.data.analytics.WeeklyReportRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ViewModel cho màn hình Báo cáo tuần do AI viết (F7, #68).
 *
 * - Tự động quan sát bản báo cáo gần nhất từ DataStore để người dùng xem lại khi offline.
 * - Chặn bấm lặp khi đang sinh báo cáo và hỗ trợ huỷ gọn gàng khi người dùng bấm Huỷ hoặc rời màn hình.
 */
@HiltViewModel
class WeeklyReportViewModel @Inject constructor(
    private val repository: WeeklyReportRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(WeeklyReportUiState())
    val uiState: StateFlow<WeeklyReportUiState> = _uiState.asStateFlow()

    private var generationJob: Job? = null

    init {
        viewModelScope.launch {
            repository.observeLatestReport().collect { saved ->
                _uiState.update { it.copy(latestReport = saved) }
            }
        }
    }

    /** Bắt đầu sinh báo cáo tuần mới. Bỏ qua nếu đang có lượt sinh báo cáo chạy. */
    fun generateReport(language: ReportLanguage) {
        if (generationJob?.isActive == true) return
        generationJob?.cancel()

        _uiState.update {
            it.copy(
                isGenerating = true,
                streamingText = "",
                unsavedReport = null,
                insufficientData = false,
                error = null,
                wasCancelled = false,
            )
        }

        // Khởi tạo LAZY rồi gán generationJob trước khi start() để đảm bảo khối finally luôn so khớp đúng Job hiện tại.
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext[Job]
            try {
                repository.generateWeeklyReport(language).collect { event ->
                    when (event) {
                        is WeeklyReportGenerationEvent.DigestReady -> {
                            _uiState.update { it.copy(digest = event.digest) }
                        }

                        WeeklyReportGenerationEvent.InsufficientData -> {
                            _uiState.update {
                                it.copy(
                                    isGenerating = false,
                                    streamingText = "",
                                    insufficientData = true,
                                    error = null,
                                )
                            }
                        }

                        is WeeklyReportGenerationEvent.Streaming -> {
                            _uiState.update { it.copy(streamingText = event.accumulatedText) }
                        }

                        is WeeklyReportGenerationEvent.Completed -> {
                            _uiState.update {
                                it.copy(
                                    isGenerating = false,
                                    streamingText = "",
                                    latestReport = if (event.isSavedOffline) event.report else it.latestReport,
                                    unsavedReport = if (event.isSavedOffline) null else event.report,
                                    digest = event.digest,
                                    insufficientData = false,
                                    error = null,
                                )
                            }
                        }

                        is WeeklyReportGenerationEvent.Failed -> {
                            _uiState.update {
                                it.copy(
                                    isGenerating = false,
                                    streamingText = "",
                                    error = event.error,
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                // Chỉ dọn trạng thái nếu đây vẫn là lượt sinh hiện hành, tránh Job cũ bị huỷ ghi đè Job mới.
                if (generationJob === currentJob) {
                    generationJob = null
                    _uiState.update {
                        if (it.isGenerating) {
                            it.copy(isGenerating = false, streamingText = "")
                        } else {
                            it
                        }
                    }
                }
            }
        }
        generationJob = job
        job.start()
    }

    /** Huỷ lượt sinh báo cáo đang chạy (do người dùng bấm Huỷ hoặc rời màn hình). */
    fun cancelGeneration() {
        val activeJob = generationJob ?: return
        if (!activeJob.isActive) {
            generationJob = null
            return
        }
        generationJob = null
        activeJob.cancel()
        _uiState.update {
            it.copy(
                isGenerating = false,
                streamingText = "",
                wasCancelled = true,
            )
        }
    }

    fun onCancelledNoticeShown() {
        _uiState.update { it.copy(wasCancelled = false) }
    }
}
