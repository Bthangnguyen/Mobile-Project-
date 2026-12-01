package com.lttbdd.socialagent.feature.agent

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.core.ai.ContentAgent
import com.lttbdd.socialagent.core.model.AgentEvent
import com.lttbdd.socialagent.core.model.AgentStep
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.TopicBrief
import com.lttbdd.socialagent.core.ui.components.ai.AgentStepStatus
import com.lttbdd.socialagent.data.ai.ChannelFailureReason
import com.lttbdd.socialagent.data.review.DraftHistoryWriteException
import com.lttbdd.socialagent.data.review.DraftReviewRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ViewModel điều phối tiến độ từng bước và stream nội dung theo thời gian thực của AI Agent (F2, Issue #29),
 * kèm huỷ giữa chừng và chạy lại riêng từng kênh (Issue #30).
 *
 * - Giao tiếp với AI qua hợp đồng [ContentAgent] trong `core/ai/`.
 * - Lưu trạng thái phiên qua [SavedStateHandle] để sau process death không tự gọi lại LLM hay ghi đè
 *   bản nháp người dùng đã chỉnh sửa/duyệt; thay vào đó khôi phục bản nháp đã lưu từ Room.
 * - Gom cập nhật [AgentEvent.TextDelta] theo cửa sổ thời gian [streamThrottleMillis] để tránh tạo
 *   lại chuỗi toàn bộ bộ đệm và phát lại `uiState` trên từng token nhỏ.
 * - Lưu bản nháp hoàn chỉnh qua [DraftReviewRepository.saveAgentDraft] (luôn đảm bảo `approved = false`).
 *   Việc lưu chạy trong [NonCancellable] để huỷ không cắt ngang lúc ghi Room. Lưu thất bại hoặc bị từ chối
 *   (bản nháp cũ đã duyệt, còn bài chưa đăng) thì kênh chuyển sang lỗi lưu và không ghi đè.
 * - [cancelGeneration] huỷ lần chạy chính cùng mọi lượt chạy lại, chờ phần lưu dở xong rồi đối chiếu với Room
 *   để UI và DB khớp nhau. [retryChannel] chạy lại riêng một kênh qua [ContentAgent.regenerate].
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
        clockMillis = { System.nanoTime() / NANOS_PER_MILLI },
    )

    private val _uiState = MutableStateFlow(AgentProgressUiState())
    val uiState: StateFlow<AgentProgressUiState> = _uiState.asStateFlow()

    /** Job của lần chạy chính (hoặc của lần khôi phục sau process death). */
    private var generationJob: Job? = null

    /** Job chạy lại theo kênh. Mỗi kênh có tối đa một job để bấm nhiều lần không tạo request trùng. */
    private val retryJobs = mutableMapOf<ChannelType, Job>()

    /** Job chờ các job bị huỷ dừng hẳn rồi chốt trạng thái huỷ. */
    private var cancelJob: Job? = null

    /**
     * Đang xử lý yêu cầu huỷ của người dùng. Trong lúc này không tính lại trạng thái tổng và không nhận
     * chạy lại, để phân biệt huỷ do người dùng với các [CancellationException] khác.
     */
    private var cancelInProgress = false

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

        stopAllWork()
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
            val self = coroutineContext.job
            try {
                contentAgent.generate(brief).collect { event ->
                    // Kênh đang có lượt chạy lại riêng thì lượt đó sở hữu trạng thái kênh.
                    val channel = event.channelOrNull()
                    if (channel != null && retryJobs.containsKey(channel)) return@collect
                    handleEvent(event)
                }
                flushPendingDeltas()
                markUnfinishedChannelsFailed(ChannelFailureReason.NO_RESULT)
            } catch (cancelled: CancellationException) {
                // Huỷ thật (người dùng huỷ, ViewModel bị xoá, chạy brief khác) thì job không còn active.
                if (!isActive) throw cancelled
                flushPendingDeltas()
                markUnfinishedChannelsFailed(ChannelFailureReason.UNKNOWN)
            } catch (_: Exception) {
                flushPendingDeltas()
                markUnfinishedChannelsFailed(ChannelFailureReason.UNKNOWN)
            }
            recomputeRunStatus(finishingJob = self)
        }
    }

    /** Đánh dấu trạng thái thiếu dữ liệu đầu vào khi mở màn hình không có brief hợp lệ. */
    fun onMissingBrief() {
        if (_uiState.value.brief != null) return
        _uiState.update { it.copy(missingBrief = true, runStatus = AgentRunStatus.IDLE) }
    }

    /**
     * Huỷ toàn bộ lần chạy, gồm cả các kênh đang chạy lại (Issue #30).
     *
     * Không chờ kênh nào xong: mọi job bị huỷ ngay nên request LLM/sinh ảnh đang stream cũng dừng.
     * Riêng phần lưu bản nháp đang dở được lưu xong (chạy trong [NonCancellable]) rồi mới chốt trạng thái.
     * Sau đó đối chiếu với Room: kênh chưa xong mà DB đã có bản nháp của lần chạy này thì coi là xong,
     * còn lại chuyển sang [ChannelRunStatus.CANCELLED]. Nội dung stream dở không được lưu thành bản nháp.
     */
    fun cancelGeneration() {
        if (cancelInProgress || !_uiState.value.isRunning) return
        val jobsToCancel = buildList {
            generationJob?.let(::add)
            addAll(retryJobs.values)
        }.filter { it.isActive }

        cancelInProgress = true
        _uiState.update { it.copy(isCancelling = true) }
        jobsToCancel.forEach { it.cancel() }

        cancelJob = viewModelScope.launch {
            jobsToCancel.joinAll()
            retryJobs.clear()
            flushPendingDeltas()

            val briefId = _uiState.value.brief?.id
            val savedByChannel = if (briefId != null) loadSavedDraftsByChannel(briefId) else emptyMap()

            cancelInProgress = false
            _uiState.update { current ->
                current.copy(
                    briefStatus = if (current.briefStatus == AgentStepStatus.IN_PROGRESS) {
                        AgentStepStatus.WAITING
                    } else {
                        current.briefStatus
                    },
                    channels = current.channels.map { channelState ->
                        if (!channelState.isInFlight) return@map channelState
                        val savedDraft = savedByChannel[channelState.channel]
                        if (savedDraft != null) {
                            channelState.toDone(savedDraft, historyWarning = false)
                        } else {
                            channelState.toCancelled()
                        }
                    },
                    isCancelling = false,
                ).withFinalRunStatus()
            }
        }
    }

    /**
     * Chạy lại riêng [channel] với đúng brief của lần chạy (Issue #30).
     *
     * Chỉ nhận kênh [ChannelRunStatus.FAILED]/[ChannelRunStatus.CANCELLED] chưa có lượt chạy lại nào đang chạy.
     * Chỉ reset trạng thái của kênh này; các kênh khác giữ nguyên, kể cả khi lần chạy chính vẫn đang chạy.
     */
    fun retryChannel(channel: ChannelType) {
        val brief = _uiState.value.brief ?: return
        if (cancelInProgress) return
        val channelState = _uiState.value.channels.firstOrNull { it.channel == channel } ?: return
        if (!channelState.isRetryable) return
        if (retryJobs[channel]?.isActive == true) return

        stepBuffers.remove(channel)
        dirtyContentStepByChannel.remove(channel)
        dirtyImagePromptChannels.remove(channel)
        _uiState.update { current ->
            current.copy(
                channels = current.channels.map { item ->
                    if (item.channel == channel) {
                        ChannelProgressUiState(channel = channel, status = ChannelRunStatus.RUNNING)
                    } else {
                        item
                    }
                },
                runStatus = AgentRunStatus.RUNNING,
            )
        }

        // LAZY để job có mặt trong retryJobs trước khi chạy, kể cả khi Flow kết thúc ngay không cần treo.
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            try {
                contentAgent.regenerate(brief, channel).collect { event ->
                    // Chỉ nhận sự kiện của đúng kênh này để không ảnh hưởng kênh khác.
                    if (event.channelOrNull() == channel) handleEvent(event)
                }
                flushPendingDeltas()
                markChannelFailedIfUnfinished(channel, ChannelFailureReason.NO_RESULT)
            } catch (cancelled: CancellationException) {
                if (!isActive) throw cancelled
                flushPendingDeltas()
                markChannelFailedIfUnfinished(channel, ChannelFailureReason.UNKNOWN)
            } catch (_: Exception) {
                flushPendingDeltas()
                markChannelFailedIfUnfinished(channel, ChannelFailureReason.UNKNOWN)
            } finally {
                if (retryJobs[channel] === self) retryJobs.remove(channel)
                recomputeRunStatus(finishingJob = self)
            }
        }
        retryJobs[channel] = job
        job.start()
    }

    /**
     * Khôi phục tiến độ sau khi tiến trình bị hệ điều hành thu hồi: đọc lại các bản nháp đã lưu của
     * [brief] từ Room thay vì tự động chạy lại agent và ghi đè dữ liệu người dùng.
     */
    private fun restoreSessionAfterProcessDeath(brief: TopicBrief) {
        stopAllWork()
        activeBriefId = brief.id

        val orderedChannels = brief.channels.sortedBy { it.ordinal }
        val savedSummary = savedStateHandle.get<String>(KEY_BRIEF_SUMMARY).orEmpty()

        generationJob = viewModelScope.launch {
            val self = coroutineContext.job
            val savedByChannel = loadSavedDraftsByChannel(brief.id)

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
            recomputeRunStatus(finishingJob = self)
        }
    }

    /** Đọc bản nháp đã lưu của brief theo kênh; lỗi đọc DB thì coi như chưa có bản nháp nào. */
    private suspend fun loadSavedDraftsByChannel(briefId: String): Map<ChannelType, Draft> = try {
        draftReviewRepository.observeDrafts()
            .first()
            .filter { it.topicId == briefId }
            .associateBy { it.channel }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        emptyMap()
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
                updateChannel(event.channel) { channelState ->
                    val updatedSteps = channelState.stepStatuses.toMutableMap().apply {
                        put(event.step, AgentStepStatus.COMPLETED)
                    }
                    channelState.copy(stepStatuses = updatedSteps)
                }
            }

            is AgentEvent.ChannelDone -> {
                flushPendingDeltas()
                // Lưu Room và cập nhật UI phải xong cùng nhau kể cả khi người dùng vừa bấm Huỷ: không có chuyện
                // DB đã có bản nháp mà UI báo huỷ, hay ngược lại.
                withContext(NonCancellable) { completeChannel(event) }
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

    /**
     * Lưu bản nháp của kênh vừa xong rồi cập nhật UI.
     * - Pipeline (`SavingContentAgent`) đã lưu đúng nội dung này thì dùng lại, không lưu đúp.
     * - Ngược lại gọi [DraftReviewRepository.saveAgentDraft]; repository từ chối ghi đè bản nháp đã duyệt
     *   hoặc còn bài chưa đăng (#121). Lưu thất bại thì kênh báo lỗi lưu, không tự duyệt hay tự đăng (Quy tắc 6).
     */
    private suspend fun completeChannel(event: AgentEvent.ChannelDone) {
        val channel = event.draft.channel
        val existingDraft = try {
            draftReviewRepository.observeDrafts()
                .first()
                .firstOrNull { it.id == event.draft.id }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

        val alreadySaved = existingDraft?.takeIf {
            it.text == event.draft.text && it.imageUri == event.draft.imageUri
        }
        if (alreadySaved != null) {
            updateChannel(channel) { it.toDone(alreadySaved, historyWarning = event.historyWriteFailed) }
            return
        }

        val saveResult = draftReviewRepository.saveAgentDraft(event.draft)
        val savedDraft = saveResult.getOrNull()
        val failure = saveResult.exceptionOrNull()
        when {
            savedDraft != null -> updateChannel(channel) {
                it.toDone(savedDraft, historyWarning = event.historyWriteFailed)
            }

            failure is DraftHistoryWriteException -> updateChannel(channel) {
                it.toDone(failure.savedDraft, historyWarning = true)
            }

            else -> updateChannel(channel) { it.toSaveFailed() }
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

    /** Dừng mọi job của phiên cũ trước khi bắt đầu hoặc khôi phục một phiên khác. */
    private fun stopAllWork() {
        generationJob?.cancel()
        generationJob = null
        retryJobs.values.forEach { it.cancel() }
        retryJobs.clear()
        cancelJob?.cancel()
        cancelJob = null
        cancelInProgress = false
        cancelPendingFlush()
    }

    /**
     * Đánh dấu lỗi các kênh chưa có sự kiện kết thúc khi lần chạy chính dừng.
     * Bỏ qua kênh đang có lượt chạy lại riêng vì lượt đó tự chốt trạng thái của kênh.
     */
    private fun markUnfinishedChannelsFailed(reason: String) {
        val retryingChannels = retryJobs.keys.toSet()
        _uiState.update { current ->
            val updatedChannels = current.channels.map { channelState ->
                if (channelState.isInFlight && channelState.channel !in retryingChannels) {
                    channelState.toFailed(reason)
                } else {
                    channelState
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

    private fun markChannelFailedIfUnfinished(channel: ChannelType, reason: String) {
        updateChannel(channel) { channelState ->
            if (channelState.isInFlight) channelState.toFailed(reason) else channelState
        }
    }

    /**
     * Tính lại trạng thái tổng sau khi một job kết thúc. [finishingJob] là job đang gọi hàm này (vẫn còn
     * active tại thời điểm gọi) nên không được tính là đang chạy.
     */
    private fun recomputeRunStatus(finishingJob: Job? = null) {
        // Đang huỷ thì cancelGeneration tự chốt trạng thái sau khi mọi job dừng hẳn.
        if (cancelInProgress) return
        val stillRunning = generationJob.isActiveExcept(finishingJob) ||
            retryJobs.values.any { it.isActiveExcept(finishingJob) }
        _uiState.update { current ->
            if (stillRunning) {
                current.copy(runStatus = AgentRunStatus.RUNNING)
            } else {
                current.withFinalRunStatus()
            }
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
        private const val NANOS_PER_MILLI = 1_000_000L
        const val KEY_STARTED_BRIEF_ID = "agent_progress_started_brief_id"
        const val KEY_BRIEF_SUMMARY = "agent_progress_brief_summary"
    }
}

/** Kênh chưa có sự kiện kết thúc (đang chờ hoặc đang chạy). */
private val ChannelProgressUiState.isInFlight: Boolean
    get() = status == ChannelRunStatus.WAITING || status == ChannelRunStatus.RUNNING

private fun ChannelProgressUiState.toDone(draft: Draft, historyWarning: Boolean): ChannelProgressUiState =
    copy(
        status = ChannelRunStatus.DONE,
        activeStep = null,
        streamedContent = draft.text,
        streamingStep = AgentStep.PACKAGE,
        savedDraftId = draft.id,
        draftSaveError = false,
        historySaveWarning = historyWarning,
        failureReasonCode = null,
        failedStep = null,
    )

private fun ChannelProgressUiState.toFailed(reason: String): ChannelProgressUiState {
    val failedStep = activeStep ?: AgentStep.OUTLINE
    return copy(
        status = ChannelRunStatus.FAILED,
        stepStatuses = stepStatuses + (failedStep to AgentStepStatus.FAILED),
        activeStep = null,
        failureReasonCode = reason,
        failedStep = failedStep,
    )
}

/** Lưu bản nháp thất bại hoặc bị từ chối: kênh lỗi ở bước đóng gói, không có bản nháp để mở. */
private fun ChannelProgressUiState.toSaveFailed(): ChannelProgressUiState = copy(
    status = ChannelRunStatus.FAILED,
    stepStatuses = stepStatuses + (AgentStep.PACKAGE to AgentStepStatus.FAILED),
    activeStep = null,
    savedDraftId = null,
    draftSaveError = true,
    failureReasonCode = AgentErrorMapper.DRAFT_SAVE_FAILED,
    failedStep = AgentStep.PACKAGE,
)

/** Huỷ không phải lỗi: bước đang chạy quay về chờ, không gắn lý do lỗi. */
private fun ChannelProgressUiState.toCancelled(): ChannelProgressUiState = copy(
    status = ChannelRunStatus.CANCELLED,
    stepStatuses = stepStatuses.mapValues { (_, stepStatus) ->
        if (stepStatus == AgentStepStatus.IN_PROGRESS) AgentStepStatus.WAITING else stepStatus
    },
    activeStep = null,
    failureReasonCode = null,
    failedStep = null,
)

/** Chốt trạng thái tổng khi không còn job nào chạy. */
private fun AgentProgressUiState.withFinalRunStatus(): AgentProgressUiState {
    val doneCount = completedChannelCount
    val finalStatus = when {
        channels.isEmpty() -> AgentRunStatus.FAILED
        doneCount == channels.size -> AgentRunStatus.COMPLETED
        cancelledChannelCount > 0 -> AgentRunStatus.CANCELLED
        doneCount > 0 -> AgentRunStatus.PARTIAL_FAILURE
        else -> AgentRunStatus.FAILED
    }
    val updatedBriefStatus = when {
        briefStatus != AgentStepStatus.COMPLETED && doneCount > 0 -> AgentStepStatus.COMPLETED
        briefStatus == AgentStepStatus.IN_PROGRESS -> AgentStepStatus.FAILED
        else -> briefStatus
    }
    return copy(runStatus = finalStatus, briefStatus = updatedBriefStatus)
}

private fun Job?.isActiveExcept(other: Job?): Boolean = this != null && this !== other && isActive

private fun AgentEvent.channelOrNull(): ChannelType? = when (this) {
    is AgentEvent.BriefReady -> null
    is AgentEvent.StepStarted -> channel
    is AgentEvent.TextDelta -> channel
    is AgentEvent.StepFinished -> channel
    is AgentEvent.ChannelDone -> draft.channel
    is AgentEvent.ChannelFailed -> channel
}
