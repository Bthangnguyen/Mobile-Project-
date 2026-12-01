package com.lttbdd.socialagent.feature.agent

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.core.ai.ContentAgent
import com.lttbdd.socialagent.core.model.AgentEvent
import com.lttbdd.socialagent.core.model.AgentStep
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.TopicBrief
import com.lttbdd.socialagent.core.ui.components.ai.AgentStepStatus
import com.lttbdd.socialagent.data.ai.ChannelFailureReason
import com.lttbdd.socialagent.data.review.DraftHistoryWriteException
import com.lttbdd.socialagent.data.review.DraftReviewRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ViewModel điều phối tiến độ từng bước và stream nội dung theo thời gian thực của AI Agent (F2, Issue #29).
 *
 * - Giao tiếp với AI qua hợp đồng [ContentAgent] trong `core/ai/`.
 * - Lưu trạng thái phiên qua [SavedStateHandle] để sau process death không tự gọi lại LLM hay ghi đè
 *   bản nháp người dùng đã chỉnh sửa/duyệt; thay vào đó khôi phục bản nháp đã lưu từ Room.
 * - Gom cập nhật [AgentEvent.TextDelta] theo cửa sổ thời gian [streamThrottleMillis] để tránh tạo
 *   lại chuỗi toàn bộ bộ đệm và phát lại `uiState` trên từng token nhỏ.
 * - Lưu bản nháp hoàn chỉnh qua [DraftReviewRepository.saveAgentDraft] (luôn đảm bảo `approved = false`),
 *   đồng thời bỏ qua ghi đè nếu bản nháp cùng ID đã được duyệt hoặc đã lưu khớp nội dung từ trước.
 */
@HiltViewModel
class AgentProgressViewModel internal constructor(
    private val contentAgent: ContentAgent,
    private val draftReviewRepository: DraftReviewRepository,
    private val savedStateHandle: SavedStateHandle,
    private val streamThrottleMillis: Long,
    private val clockMillis: () -> Long,
) : ViewModel() {

    @Inject
    constructor(
        contentAgent: ContentAgent,
        draftReviewRepository: DraftReviewRepository,
        savedStateHandle: SavedStateHandle,
    ) : this(
        contentAgent = contentAgent,
        draftReviewRepository = draftReviewRepository,
        savedStateHandle = savedStateHandle,
        streamThrottleMillis = DEFAULT_STREAM_THROTTLE_MILLIS,
        clockMillis = System::currentTimeMillis,
    )

    private val _uiState = MutableStateFlow(AgentProgressUiState())
    val uiState: StateFlow<AgentProgressUiState> = _uiState.asStateFlow()

    private var generationJob: Job? = null
    private var pendingFlushJob: Job? = null
    private var activeBriefId: String? = null
    private var lastFlushAtMillis: Long = 0L

    /** Bộ đệm stream theo (kênh -> (bước -> StringBuilder)) giúp cộng dồn delta O(1). */
    private val stepBuffers = mutableMapOf<ChannelType, MutableMap<AgentStep, StringBuilder>>()
    private val dirtyContentStepByChannel = mutableMapOf<ChannelType, AgentStep>()
    private val dirtyImagePromptChannels = mutableSetOf<ChannelType>()

    /**
     * Khởi chạy phiên sinh nội dung cho [brief].
     * - Nếu cùng [brief.id] đang chạy hoặc đã xong trong cùng tiến trình: bỏ qua (an toàn xoay màn hình).
     * - Nếu [brief.id] đã từng khởi chạy trước process death (`SavedStateHandle`): khôi phục từ Room,
     *   tuyệt đối không tự gọi lại LLM hay ghi đè bản nháp người dùng.
     */
    fun startGeneration(brief: TopicBrief) {
        if (brief.channels.isEmpty()) {
            onMissingBrief()
            return
        }
        if (activeBriefId == brief.id && _uiState.value.runStatus != AgentRunStatus.IDLE) {
            return
        }

        val previouslyStartedBriefId = savedStateHandle.get<String>(KEY_STARTED_BRIEF_ID)
        if (previouslyStartedBriefId == brief.id) {
            restoreSessionAfterProcessDeath(brief)
            return
        }

        generationJob?.cancel()
        cancelPendingFlush()
        stepBuffers.clear()
        activeBriefId = brief.id
        savedStateHandle[KEY_STARTED_BRIEF_ID] = brief.id
        savedStateHandle[KEY_BRIEF_SUMMARY] = ""

        val orderedChannels = brief.channels.sortedBy { it.ordinal }
        _uiState.value = AgentProgressUiState(
            brief = brief,
            briefStatus = AgentStepStatus.IN_PROGRESS,
            briefSummary = "",
            channels = orderedChannels.map { channel ->
                ChannelProgressUiState(channel = channel)
            },
            runStatus = AgentRunStatus.RUNNING,
            missingBrief = false,
        )

        generationJob = viewModelScope.launch {
            try {
                contentAgent.generate(brief).collect { event ->
                    handleEvent(event)
                }
                flushPendingDeltas()
                finalizeRun()
            } catch (cancelled: CancellationException) {
                cancelPendingFlush()
                throw cancelled
            } catch (_: Exception) {
                flushPendingDeltas()
                markUnfinishedChannelsFailed(ChannelFailureReason.UNKNOWN)
                finalizeRun()
            }
        }
    }

    /** Đánh dấu trạng thái thiếu dữ liệu đầu vào khi mở màn hình không có brief hợp lệ. */
    fun onMissingBrief() {
        if (_uiState.value.brief != null) return
        _uiState.update { it.copy(missingBrief = true, runStatus = AgentRunStatus.IDLE) }
    }

    /**
     * Khôi phục tiến độ sau khi tiến trình bị hệ điều hành thu hồi: đọc lại các bản nháp đã lưu của
     * [brief] từ Room thay vì tự động chạy lại agent và ghi đè dữ liệu người dùng.
     */
    private fun restoreSessionAfterProcessDeath(brief: TopicBrief) {
        generationJob?.cancel()
        cancelPendingFlush()
        activeBriefId = brief.id

        val orderedChannels = brief.channels.sortedBy { it.ordinal }
        val savedSummary = savedStateHandle.get<String>(KEY_BRIEF_SUMMARY).orEmpty()

        generationJob = viewModelScope.launch {
            val savedByChannel = try {
                draftReviewRepository.observeDrafts()
                    .first()
                    .filter { it.topicId == brief.id }
                    .associateBy { it.channel }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyMap()
            }

            val restoredChannels = orderedChannels.map { channel ->
                val savedDraft = savedByChannel[channel]
                if (savedDraft != null) {
                    ChannelProgressUiState(
                        channel = channel,
                        status = ChannelRunStatus.DONE,
                        stepStatuses = AgentStep.entries.associateWith { AgentStepStatus.COMPLETED },
                        activeStep = null,
                        streamedContent = savedDraft.text,
                        streamingStep = AgentStep.PACKAGE,
                        savedDraftId = savedDraft.id,
                    )
                } else {
                    ChannelProgressUiState(
                        channel = channel,
                        status = ChannelRunStatus.FAILED,
                        stepStatuses = AgentStep.entries.associateWith { AgentStepStatus.WAITING },
                        activeStep = null,
                        failureReasonCode = AgentErrorMapper.INTERRUPTED_BY_SYSTEM,
                    )
                }
            }

            val briefStatus = if (savedSummary.isNotBlank() || savedByChannel.isNotEmpty()) {
                AgentStepStatus.COMPLETED
            } else {
                AgentStepStatus.FAILED
            }

            _uiState.value = AgentProgressUiState(
                brief = brief,
                briefStatus = briefStatus,
                briefSummary = savedSummary,
                channels = restoredChannels,
                runStatus = AgentRunStatus.RUNNING,
                missingBrief = false,
            )
            finalizeRun()
        }
    }

    private suspend fun handleEvent(event: AgentEvent) {
        when (event) {
            is AgentEvent.BriefReady -> {
                savedStateHandle[KEY_BRIEF_SUMMARY] = event.summary
                _uiState.update { current ->
                    current.copy(
                        briefStatus = AgentStepStatus.COMPLETED,
                        briefSummary = event.summary,
                    )
                }
            }

            is AgentEvent.StepStarted -> {
                flushPendingDeltas()
                val channelBuffers = stepBuffers.getOrPut(event.channel) { mutableMapOf() }
                channelBuffers[event.step] = StringBuilder()

                updateChannel(event.channel) { channelState ->
                    val updatedSteps = channelState.stepStatuses.toMutableMap().apply {
                        put(event.step, AgentStepStatus.IN_PROGRESS)
                    }
                    channelState.copy(
                        status = ChannelRunStatus.RUNNING,
                        stepStatuses = updatedSteps,
                        activeStep = event.step,
                    )
                }
            }

            is AgentEvent.TextDelta -> {
                if (event.delta.isEmpty()) return
                val channelBuffers = stepBuffers.getOrPut(event.channel) { mutableMapOf() }
                channelBuffers.getOrPut(event.step) { StringBuilder() }.append(event.delta)

                if (event.step == AgentStep.IMAGE_PROMPT) {
                    dirtyImagePromptChannels.add(event.channel)
                } else {
                    dirtyContentStepByChannel[event.channel] = event.step
                }
                scheduleOrFlushDeltas()
            }

            is AgentEvent.StepFinished -> {
                flushPendingDeltas()
                val stepTokens = event.usage.inputTokens + event.usage.outputTokens
                updateChannel(event.channel) { channelState ->
                    val updatedSteps = channelState.stepStatuses.toMutableMap().apply {
                        put(event.step, AgentStepStatus.COMPLETED)
                    }
                    channelState.copy(
                        stepStatuses = updatedSteps,
                        totalTokens = channelState.totalTokens + stepTokens,
                    )
                }
            }

            is AgentEvent.ChannelDone -> {
                flushPendingDeltas()
                val existingDraft = try {
                    draftReviewRepository.observeDrafts()
                        .first()
                        .firstOrNull { it.id == event.draft.id }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }

                // Không ghi đè bản nháp đã được người dùng duyệt, và không lưu đúp nếu pipeline đã lưu cùng nội dung.
                val skipSave = existingDraft != null && (
                    existingDraft.approved ||
                        (existingDraft.text == event.draft.text && existingDraft.imageUri == event.draft.imageUri)
                    )

                var savedDraftId: String? = existingDraft?.id
                var draftSaveError = false
                var historySaveWarning = false
                var finalDisplayText = event.draft.text

                if (skipSave && existingDraft != null) {
                    finalDisplayText = existingDraft.text
                } else {
                    val saveResult = draftReviewRepository.saveAgentDraft(event.draft)
                    val savedDraft = saveResult.getOrNull()
                    val failure = saveResult.exceptionOrNull()
                    when {
                        savedDraft != null -> {
                            savedDraftId = savedDraft.id
                        }

                        failure is DraftHistoryWriteException -> {
                            savedDraftId = failure.savedDraft.id
                            historySaveWarning = true
                        }

                        else -> {
                            savedDraftId = null
                            draftSaveError = true
                        }
                    }
                }

                updateChannel(event.draft.channel) { channelState ->
                    channelState.copy(
                        status = ChannelRunStatus.DONE,
                        activeStep = null,
                        streamedContent = finalDisplayText,
                        streamingStep = AgentStep.PACKAGE,
                        savedDraftId = savedDraftId,
                        draftSaveError = draftSaveError,
                        historySaveWarning = historySaveWarning,
                        failureReasonCode = null,
                        failedStep = null,
                    )
                }
            }

            is AgentEvent.ChannelFailed -> {
                flushPendingDeltas()
                updateChannel(event.channel) { channelState ->
                    val updatedSteps = channelState.stepStatuses.toMutableMap().apply {
                        put(event.step, AgentStepStatus.FAILED)
                    }
                    channelState.copy(
                        status = ChannelRunStatus.FAILED,
                        stepStatuses = updatedSteps,
                        activeStep = null,
                        failureReasonCode = event.reason,
                        failedStep = event.step,
                    )
                }
            }
        }
    }

    private fun scheduleOrFlushDeltas() {
        val now = clockMillis()
        if (streamThrottleMillis <= 0L || now - lastFlushAtMillis >= streamThrottleMillis) {
            flushPendingDeltas()
            return
        }
        if (pendingFlushJob?.isActive == true) return
        val remaining = (streamThrottleMillis - (now - lastFlushAtMillis)).coerceAtLeast(1L)
        pendingFlushJob = viewModelScope.launch {
            delay(remaining)
            flushPendingDeltas()
        }
    }

    private fun flushPendingDeltas() {
        pendingFlushJob?.cancel()
        pendingFlushJob = null
        if (dirtyContentStepByChannel.isEmpty() && dirtyImagePromptChannels.isEmpty()) return

        val contentUpdates = dirtyContentStepByChannel.mapValues { (channel, step) ->
            step to stepBuffers[channel]?.get(step)?.toString().orEmpty()
        }
        val imagePromptUpdates = dirtyImagePromptChannels.associateWith { channel ->
            stepBuffers[channel]?.get(AgentStep.IMAGE_PROMPT)?.toString().orEmpty()
        }
        dirtyContentStepByChannel.clear()
        dirtyImagePromptChannels.clear()
        lastFlushAtMillis = clockMillis()

        _uiState.update { current ->
            current.copy(
                channels = current.channels.map { item ->
                    val contentUpdate = contentUpdates[item.channel]
                    val imageUpdate = imagePromptUpdates[item.channel]
                    if (contentUpdate == null && imageUpdate == null) {
                        item
                    } else {
                        item.copy(
                            status = ChannelRunStatus.RUNNING,
                            streamedContent = contentUpdate?.second ?: item.streamedContent,
                            streamingStep = contentUpdate?.first ?: item.streamingStep,
                            imageDescriptionPreview = imageUpdate ?: item.imageDescriptionPreview,
                        )
                    }
                },
            )
        }
    }

    private fun cancelPendingFlush() {
        pendingFlushJob?.cancel()
        pendingFlushJob = null
        dirtyContentStepByChannel.clear()
        dirtyImagePromptChannels.clear()
    }

    private fun markUnfinishedChannelsFailed(reason: String) {
        _uiState.update { current ->
            val updatedChannels = current.channels.map { channelState ->
                if (channelState.status == ChannelRunStatus.DONE || channelState.status == ChannelRunStatus.FAILED) {
                    channelState
                } else {
                    val failedStep = channelState.activeStep ?: AgentStep.OUTLINE
                    val updatedSteps = channelState.stepStatuses.toMutableMap().apply {
                        put(failedStep, AgentStepStatus.FAILED)
                    }
                    channelState.copy(
                        status = ChannelRunStatus.FAILED,
                        stepStatuses = updatedSteps,
                        activeStep = null,
                        failureReasonCode = reason,
                        failedStep = failedStep,
                    )
                }
            }
            val updatedBriefStatus = if (current.briefStatus == AgentStepStatus.COMPLETED) {
                AgentStepStatus.COMPLETED
            } else {
                AgentStepStatus.FAILED
            }
            current.copy(
                briefStatus = updatedBriefStatus,
                channels = updatedChannels,
            )
        }
    }

    private fun finalizeRun() {
        _uiState.update { current ->
            val doneCount = current.channels.count { it.status == ChannelRunStatus.DONE }
            val failedCount = current.channels.count { it.status == ChannelRunStatus.FAILED }
            val finalStatus = when {
                current.channels.isEmpty() -> AgentRunStatus.FAILED
                failedCount == 0 && doneCount == current.channels.size -> AgentRunStatus.COMPLETED
                doneCount > 0 -> AgentRunStatus.PARTIAL_FAILURE
                else -> AgentRunStatus.FAILED
            }
            val updatedBriefStatus = if (current.briefStatus == AgentStepStatus.IN_PROGRESS) {
                if (doneCount > 0) AgentStepStatus.COMPLETED else AgentStepStatus.FAILED
            } else {
                current.briefStatus
            }
            current.copy(
                briefStatus = updatedBriefStatus,
                runStatus = finalStatus,
            )
        }
    }

    private fun updateChannel(
        channel: ChannelType,
        transform: (ChannelProgressUiState) -> ChannelProgressUiState,
    ) {
        _uiState.update { current ->
            current.copy(
                channels = current.channels.map { item ->
                    if (item.channel == channel) transform(item) else item
                },
            )
        }
    }

    internal companion object {
        const val DEFAULT_STREAM_THROTTLE_MILLIS = 80L
        const val KEY_STARTED_BRIEF_ID = "agent_progress_started_brief_id"
        const val KEY_BRIEF_SUMMARY = "agent_progress_brief_summary"
    }
}
