package com.lttbdd.socialagent.feature.agent

import androidx.lifecycle.SavedStateHandle
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.AgentEvent
import com.lttbdd.socialagent.core.model.AgentStep
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.TokenUsage
import com.lttbdd.socialagent.core.ui.components.ai.AgentStepStatus
import com.lttbdd.socialagent.data.ai.ChannelFailureReason
import com.lttbdd.socialagent.data.ai.LlmFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit test cho Issue #30: huỷ giữa chừng, một kênh lỗi không ảnh hưởng kênh khác, chạy lại riêng từng kênh.
 * Dùng [ControllableContentAgent] và [FakeDraftReviewRepository], không gọi API thật.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentProgressCancelRetryTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var draftRepository: FakeDraftReviewRepository

    private val fb = ChannelType.FACEBOOK
    private val li = ChannelType.LINKEDIN
    private val bothChannels = setOf(ChannelType.FACEBOOK, ChannelType.LINKEDIN)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        draftRepository = FakeDraftReviewRepository()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // region Huỷ giữa chừng

    @Test
    fun `cancel while running cancels the flow, keeps finished draft and marks unfinished channel cancelled`() =
        runTest(testDispatcher) {
            val probe = CancellationProbe()
            val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 32)
            val agent = ControllableContentAgent(generateFlow = { probe.track(events) })
            val viewModel = newViewModel(agent)

            viewModel.startGeneration(sampleBrief(bothChannels))
            advanceUntilIdle()
            events.emit(AgentEvent.BriefReady("Brief"))
            events.emit(AgentEvent.StepStarted(fb, AgentStep.DRAFT))
            events.emit(AgentEvent.ChannelDone(sampleDraft(fb, "Bài Facebook")))
            events.emit(AgentEvent.StepStarted(li, AgentStep.DRAFT))
            events.emit(AgentEvent.TextDelta(li, AgentStep.DRAFT, "Nội dung LinkedIn dở"))
            advanceUntilIdle()

            viewModel.cancelGeneration()
            advanceUntilIdle()

            // Flow bị huỷ: không còn ai nhận stream nên không tốn thêm token.
            assertTrue(probe.cancelled)
            assertEquals(0, events.subscriptionCount.value)

            val state = viewModel.uiState.value
            assertEquals(AgentRunStatus.CANCELLED, state.runStatus)
            assertFalse(state.isCancelling)
            assertFalse(state.isRunning)
            assertTrue(state.isFinished)
            // Huỷ không bị báo thành lỗi.
            assertEquals(0, state.failedChannelCount)

            val fbState = state.channel(fb)
            assertEquals(ChannelRunStatus.DONE, fbState.status)
            assertEquals("brief-1-facebook", fbState.savedDraftId)

            val liState = state.channel(li)
            assertEquals(ChannelRunStatus.CANCELLED, liState.status)
            assertNull(liState.failureReasonCode)
            assertNull(liState.failedStep)
            assertNull(liState.activeStep)
            assertEquals(AgentStepStatus.WAITING, liState.stepStatuses[AgentStep.DRAFT])
            assertTrue(liState.isRetryable)

            // Nội dung stream dở không được lưu thành bản nháp.
            assertEquals(listOf(fb), draftRepository.savedDrafts.map { it.channel })
        }

    @Test
    fun `cancel during draft save waits for the save to finish so database and UI agree`() =
        runTest(testDispatcher) {
            val saveGate = CompletableDeferred<Unit>()
            draftRepository.saveGate = saveGate
            val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 32)
            val viewModel = newViewModel(ControllableContentAgent(generateFlow = { events }))

            viewModel.startGeneration(sampleBrief(bothChannels))
            advanceUntilIdle()
            events.emit(AgentEvent.StepStarted(li, AgentStep.DRAFT))
            events.emit(AgentEvent.ChannelDone(sampleDraft(fb, "Bài Facebook")))
            advanceUntilIdle()
            assertEquals(1, draftRepository.saveCallCount)

            viewModel.cancelGeneration()
            advanceUntilIdle()

            // Đang lưu dở: chưa chốt huỷ.
            val waiting = viewModel.uiState.value
            assertTrue(waiting.isCancelling)
            assertEquals(AgentRunStatus.RUNNING, waiting.runStatus)

            saveGate.complete(Unit)
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertFalse(state.isCancelling)
            assertEquals(AgentRunStatus.CANCELLED, state.runStatus)
            assertEquals(ChannelRunStatus.DONE, state.channel(fb).status)
            assertEquals("brief-1-facebook", state.channel(fb).savedDraftId)
            assertEquals(ChannelRunStatus.CANCELLED, state.channel(li).status)
            assertEquals(listOf("brief-1-facebook"), draftRepository.savedDrafts.map { it.id })
        }

    @Test
    fun `cancel reconciles a draft the pipeline saved even when ChannelDone never reached the screen`() =
        runTest(testDispatcher) {
            val saveGate = CompletableDeferred<Unit>()
            val savedByPipeline = sampleDraft(fb, "Bài do pipeline lưu")
            // Giả lập SavingContentAgent: lưu trong NonCancellable rồi mới phát ChannelDone.
            val agent = ControllableContentAgent(
                generateFlow = {
                    flow {
                        emit(AgentEvent.BriefReady("Brief"))
                        emit(AgentEvent.StepStarted(li, AgentStep.DRAFT))
                        emit(AgentEvent.StepStarted(fb, AgentStep.PACKAGE))
                        withContext(NonCancellable) {
                            saveGate.await()
                            draftRepository.saveAgentDraft(savedByPipeline)
                        }
                        emit(AgentEvent.ChannelDone(savedByPipeline))
                    }
                },
            )
            val viewModel = newViewModel(agent)

            viewModel.startGeneration(sampleBrief(bothChannels))
            advanceUntilIdle()
            viewModel.cancelGeneration()
            advanceUntilIdle()
            saveGate.complete(Unit)
            advanceUntilIdle()

            val state = viewModel.uiState.value
            val fbState = state.channel(fb)
            assertEquals(ChannelRunStatus.DONE, fbState.status)
            assertEquals(savedByPipeline.id, fbState.savedDraftId)
            assertEquals("Bài do pipeline lưu", fbState.streamedContent)
            assertEquals(ChannelRunStatus.CANCELLED, state.channel(li).status)
            assertEquals(AgentRunStatus.CANCELLED, state.runStatus)
            // Không lưu đúp từ phía màn hình.
            assertEquals(1, draftRepository.saveCallCount)
        }

    @Test
    fun `cancel is ignored when the run is not running`() = runTest(testDispatcher) {
        val agent = ControllableContentAgent(
            generateFlow = { flowOf(AgentEvent.ChannelDone(sampleDraft(fb, "Bài Facebook"))) },
        )
        val viewModel = newViewModel(agent)
        viewModel.startGeneration(sampleBrief(setOf(fb)))
        advanceUntilIdle()

        viewModel.cancelGeneration()
        advanceUntilIdle()

        assertEquals(AgentRunStatus.COMPLETED, viewModel.uiState.value.runStatus)
        assertFalse(viewModel.uiState.value.isCancelling)
    }

    @Test
    fun `cancellation exception from the agent without user cancel is reported as a failure`() =
        runTest(testDispatcher) {
            val agent = ControllableContentAgent(
                generateFlow = {
                    flow {
                        emit(AgentEvent.StepStarted(fb, AgentStep.OUTLINE))
                        throw CancellationException("Timeout lọt ra từ tầng dưới")
                    }
                },
            )
            val viewModel = newViewModel(agent)

            viewModel.startGeneration(sampleBrief(setOf(fb)))
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertEquals(AgentRunStatus.FAILED, state.runStatus)
            assertEquals(ChannelRunStatus.FAILED, state.channel(fb).status)
            assertEquals(ChannelFailureReason.UNKNOWN, state.channel(fb).failureReasonCode)
        }

    // endregion

    // region Một kênh lỗi không ảnh hưởng kênh khác

    @Test
    fun `draft save failure on one channel does not affect the other channel`() = runTest(testDispatcher) {
        draftRepository.failSaveForDraftIds = setOf("brief-1-facebook")
        val agent = ControllableContentAgent(
            generateFlow = {
                flow {
                    emit(AgentEvent.BriefReady("Brief"))
                    emit(AgentEvent.StepStarted(li, AgentStep.DRAFT))
                    emit(AgentEvent.ChannelDone(sampleDraft(fb, "Bài Facebook")))
                    emit(AgentEvent.TextDelta(li, AgentStep.DRAFT, "Bài LinkedIn"))
                    emit(AgentEvent.StepFinished(li, AgentStep.DRAFT, TokenUsage(5, 5, 0.0)))
                    emit(AgentEvent.ChannelDone(sampleDraft(li, "Bài LinkedIn")))
                }
            },
        )
        val viewModel = newViewModel(agent)

        viewModel.startGeneration(sampleBrief(bothChannels))
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(AgentRunStatus.PARTIAL_FAILURE, state.runStatus)

        val fbState = state.channel(fb)
        assertEquals(ChannelRunStatus.FAILED, fbState.status)
        assertEquals(AgentErrorMapper.DRAFT_SAVE_FAILED, fbState.failureReasonCode)
        assertEquals(R.string.agent_error_save_draft_failed, AgentErrorMapper.toMessageRes(fbState.failureReasonCode))

        val liState = state.channel(li)
        assertEquals(ChannelRunStatus.DONE, liState.status)
        assertEquals("brief-1-linkedin", liState.savedDraftId)
        assertEquals(listOf("brief-1-linkedin"), draftRepository.savedDrafts.map { it.id })
    }

    // endregion

    // region Chạy lại riêng từng kênh

    @Test
    fun `retry failed channel calls regenerate with the run brief and resets only that channel`() =
        runTest(testDispatcher) {
            val retryEvents = Channel<AgentEvent>(Channel.UNLIMITED)
            val agent = ControllableContentAgent(
                generateFlow = {
                    flow {
                        emit(AgentEvent.BriefReady("Brief"))
                        emit(AgentEvent.StepStarted(fb, AgentStep.DRAFT))
                        emit(AgentEvent.TextDelta(fb, AgentStep.DRAFT, "Nội dung lỗi"))
                        emit(
                            AgentEvent.ChannelFailed(
                                fb,
                                AgentStep.DRAFT,
                                ChannelFailureReason.fromLlm(LlmFailure.RATE_LIMIT),
                            ),
                        )
                        emit(AgentEvent.ChannelDone(sampleDraft(li, "Bài LinkedIn")))
                    }
                },
                regenerateFlow = { _, _ -> retryEvents.receiveAsFlow() },
            )
            val viewModel = newViewModel(agent)
            val brief = sampleBrief(bothChannels)

            viewModel.startGeneration(brief)
            advanceUntilIdle()
            assertEquals(AgentRunStatus.PARTIAL_FAILURE, viewModel.uiState.value.runStatus)
            val linkedInBefore = viewModel.uiState.value.channel(li)

            viewModel.retryChannel(fb)
            advanceUntilIdle()

            assertEquals(listOf(brief to fb), agent.regenerateCalls)
            val resetState = viewModel.uiState.value
            assertEquals(AgentRunStatus.RUNNING, resetState.runStatus)
            val fbReset = resetState.channel(fb)
            assertEquals(ChannelRunStatus.RUNNING, fbReset.status)
            assertEquals("", fbReset.streamedContent)
            assertNull(fbReset.failureReasonCode)
            assertNull(fbReset.failedStep)
            AgentStep.entries.forEach { step ->
                assertEquals(AgentStepStatus.WAITING, fbReset.stepStatuses[step])
            }
            assertEquals(linkedInBefore, resetState.channel(li))

            retryEvents.send(AgentEvent.StepStarted(fb, AgentStep.DRAFT))
            retryEvents.send(AgentEvent.TextDelta(fb, AgentStep.DRAFT, "Bài Facebook mới"))
            retryEvents.send(AgentEvent.ChannelDone(sampleDraft(fb, "Bài Facebook mới")))
            retryEvents.close()
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertEquals(AgentRunStatus.COMPLETED, state.runStatus)
            assertEquals(ChannelRunStatus.DONE, state.channel(fb).status)
            assertEquals("brief-1-facebook", state.channel(fb).savedDraftId)
            assertEquals(linkedInBefore, state.channel(li))
            // Không tự duyệt (Quy tắc 6).
            assertFalse(draftRepository.savedDrafts.first { it.channel == fb }.approved)
        }

    @Test
    fun `retry cancelled channel after cancel recomputes the run status`() = runTest(testDispatcher) {
        val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 32)
        val agent = ControllableContentAgent(
            generateFlow = { events },
            regenerateFlow = { _, channel ->
                flowOf(
                    AgentEvent.StepStarted(channel, AgentStep.DRAFT),
                    AgentEvent.ChannelDone(sampleDraft(channel, "Bài chạy lại")),
                )
            },
        )
        val viewModel = newViewModel(agent)
        val brief = sampleBrief(bothChannels)

        viewModel.startGeneration(brief)
        advanceUntilIdle()
        events.emit(AgentEvent.ChannelDone(sampleDraft(fb, "Bài Facebook")))
        events.emit(AgentEvent.StepStarted(li, AgentStep.OUTLINE))
        advanceUntilIdle()
        viewModel.cancelGeneration()
        advanceUntilIdle()
        assertEquals(AgentRunStatus.CANCELLED, viewModel.uiState.value.runStatus)
        val facebookBefore = viewModel.uiState.value.channel(fb)

        viewModel.retryChannel(li)
        advanceUntilIdle()

        assertEquals(listOf(brief to li), agent.regenerateCalls)
        val state = viewModel.uiState.value
        assertEquals(AgentRunStatus.COMPLETED, state.runStatus)
        assertEquals(ChannelRunStatus.DONE, state.channel(li).status)
        assertEquals("brief-1-linkedin", state.channel(li).savedDraftId)
        assertEquals(facebookBefore, state.channel(fb))
    }

    @Test
    fun `retry runs while another channel is still running and double tap starts a single run`() =
        runTest(testDispatcher) {
            val mainEvents = Channel<AgentEvent>(Channel.UNLIMITED)
            val retryEvents = Channel<AgentEvent>(Channel.UNLIMITED)
            val agent = ControllableContentAgent(
                generateFlow = { mainEvents.receiveAsFlow() },
                regenerateFlow = { _, _ -> retryEvents.receiveAsFlow() },
            )
            val viewModel = newViewModel(agent)

            viewModel.startGeneration(sampleBrief(bothChannels))
            advanceUntilIdle()
            mainEvents.send(AgentEvent.ChannelFailed(fb, AgentStep.OUTLINE, ChannelFailureReason.TIMEOUT))
            mainEvents.send(AgentEvent.StepStarted(li, AgentStep.DRAFT))
            mainEvents.send(AgentEvent.TextDelta(li, AgentStep.DRAFT, "LinkedIn đang viết"))
            advanceUntilIdle()

            viewModel.retryChannel(fb)
            viewModel.retryChannel(fb)
            advanceUntilIdle()
            // Kênh đang chạy thì không chạy lại được.
            viewModel.retryChannel(li)
            advanceUntilIdle()

            assertEquals(listOf(fb), agent.regenerateCalls.map { it.second })
            val during = viewModel.uiState.value
            assertEquals(ChannelRunStatus.RUNNING, during.channel(fb).status)
            assertEquals(ChannelRunStatus.RUNNING, during.channel(li).status)
            assertEquals(AgentStep.DRAFT, during.channel(li).activeStep)
            assertEquals("LinkedIn đang viết", during.channel(li).streamedContent)

            // Lần chạy chính xong trước, lượt chạy lại vẫn đang chạy nên trạng thái tổng vẫn là đang chạy.
            mainEvents.send(AgentEvent.ChannelDone(sampleDraft(li, "Bài LinkedIn")))
            mainEvents.close()
            advanceUntilIdle()
            assertEquals(AgentRunStatus.RUNNING, viewModel.uiState.value.runStatus)
            assertEquals(ChannelRunStatus.DONE, viewModel.uiState.value.channel(li).status)
            assertEquals(ChannelRunStatus.RUNNING, viewModel.uiState.value.channel(fb).status)

            retryEvents.send(AgentEvent.ChannelDone(sampleDraft(fb, "Bài Facebook")))
            retryEvents.close()
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertEquals(AgentRunStatus.COMPLETED, state.runStatus)
            assertEquals(ChannelRunStatus.DONE, state.channel(fb).status)
            assertEquals(1, agent.regenerateCalls.size)

            // Kênh đã xong thì không chạy lại được.
            viewModel.retryChannel(fb)
            advanceUntilIdle()
            assertEquals(1, agent.regenerateCalls.size)
        }

    @Test
    fun `failed retry returns the channel to failed with the new reason`() = runTest(testDispatcher) {
        val agent = ControllableContentAgent(
            generateFlow = {
                flowOf(
                    AgentEvent.ChannelFailed(fb, AgentStep.DRAFT, ChannelFailureReason.TIMEOUT),
                    AgentEvent.ChannelDone(sampleDraft(li, "Bài LinkedIn")),
                )
            },
            regenerateFlow = { _, channel ->
                flowOf(
                    AgentEvent.StepStarted(channel, AgentStep.SELF_REVIEW),
                    AgentEvent.ChannelFailed(
                        channel,
                        AgentStep.SELF_REVIEW,
                        ChannelFailureReason.fromLlm(LlmFailure.NETWORK),
                    ),
                )
            },
        )
        val viewModel = newViewModel(agent)

        viewModel.startGeneration(sampleBrief(bothChannels))
        advanceUntilIdle()
        viewModel.retryChannel(fb)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(AgentRunStatus.PARTIAL_FAILURE, state.runStatus)
        val fbState = state.channel(fb)
        assertEquals(ChannelRunStatus.FAILED, fbState.status)
        assertEquals(AgentStep.SELF_REVIEW, fbState.failedStep)
        assertEquals(ChannelFailureReason.fromLlm(LlmFailure.NETWORK), fbState.failureReasonCode)
        assertEquals(R.string.agent_error_network, AgentErrorMapper.toMessageRes(fbState.failureReasonCode))
        assertTrue(fbState.isRetryable)
        assertEquals(ChannelRunStatus.DONE, state.channel(li).status)
    }

    @Test
    fun `retry that ends without a result marks the channel failed instead of running forever`() =
        runTest(testDispatcher) {
            val agent = ControllableContentAgent(
                generateFlow = {
                    flowOf(AgentEvent.ChannelFailed(fb, AgentStep.DRAFT, ChannelFailureReason.TIMEOUT))
                },
                regenerateFlow = { _, channel -> flowOf(AgentEvent.StepStarted(channel, AgentStep.OUTLINE)) },
            )
            val viewModel = newViewModel(agent)

            viewModel.startGeneration(sampleBrief(setOf(fb)))
            advanceUntilIdle()
            viewModel.retryChannel(fb)
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertEquals(AgentRunStatus.FAILED, state.runStatus)
            assertEquals(ChannelRunStatus.FAILED, state.channel(fb).status)
            assertEquals(ChannelFailureReason.NO_RESULT, state.channel(fb).failureReasonCode)
        }

    @Test
    fun `retry whose save is rejected reports a save error and keeps the approved draft`() =
        runTest(testDispatcher) {
            val agent = ControllableContentAgent(
                generateFlow = {
                    flowOf(AgentEvent.ChannelFailed(fb, AgentStep.PACKAGE, ChannelFailureReason.UNKNOWN))
                },
                regenerateFlow = { _, channel ->
                    flowOf(AgentEvent.ChannelDone(sampleDraft(channel, "Bản AI mới")))
                },
            )
            val viewModel = newViewModel(agent)

            viewModel.startGeneration(sampleBrief(setOf(fb)))
            advanceUntilIdle()
            // Bản nháp cũ của kênh đã được người dùng duyệt (#121 không cho ghi đè).
            draftRepository.seedExisting(sampleDraft(fb, "Bản người dùng đã duyệt").copy(approved = true))

            viewModel.retryChannel(fb)
            advanceUntilIdle()

            val fbState = viewModel.uiState.value.channel(fb)
            assertEquals(ChannelRunStatus.FAILED, fbState.status)
            assertEquals(AgentErrorMapper.DRAFT_SAVE_FAILED, fbState.failureReasonCode)
            assertTrue(fbState.draftSaveError)
            assertNull(fbState.savedDraftId)

            val stored = draftRepository.savedDrafts.single()
            assertEquals("Bản người dùng đã duyệt", stored.text)
            assertTrue(stored.approved)
        }

    @Test
    fun `cancel while a retry is running cancels that retry too`() = runTest(testDispatcher) {
        val retryProbe = CancellationProbe()
        val retryEvents = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 32)
        val agent = ControllableContentAgent(
            generateFlow = {
                flowOf(
                    AgentEvent.ChannelFailed(fb, AgentStep.DRAFT, ChannelFailureReason.TIMEOUT),
                    AgentEvent.ChannelDone(sampleDraft(li, "Bài LinkedIn")),
                )
            },
            regenerateFlow = { _, _ -> retryProbe.track(retryEvents) },
        )
        val viewModel = newViewModel(agent)

        viewModel.startGeneration(sampleBrief(bothChannels))
        advanceUntilIdle()
        viewModel.retryChannel(fb)
        advanceUntilIdle()
        retryEvents.emit(AgentEvent.StepStarted(fb, AgentStep.DRAFT))
        retryEvents.emit(AgentEvent.TextDelta(fb, AgentStep.DRAFT, "Đang viết lại"))
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.isRunning)

        viewModel.cancelGeneration()
        advanceUntilIdle()

        assertTrue(retryProbe.cancelled)
        val state = viewModel.uiState.value
        assertEquals(AgentRunStatus.CANCELLED, state.runStatus)
        assertEquals(ChannelRunStatus.CANCELLED, state.channel(fb).status)
        assertEquals(ChannelRunStatus.DONE, state.channel(li).status)
        assertEquals(listOf("brief-1-linkedin"), draftRepository.savedDrafts.map { it.id })
    }

    @Test
    fun `starting the same brief again during a retry keeps every channel state (rotation)`() =
        runTest(testDispatcher) {
            var generateCalls = 0
            val retryEvents = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 32)
            val agent = ControllableContentAgent(
                generateFlow = {
                    generateCalls++
                    flowOf(
                        AgentEvent.ChannelFailed(fb, AgentStep.DRAFT, ChannelFailureReason.TIMEOUT),
                        AgentEvent.ChannelDone(sampleDraft(li, "Bài LinkedIn")),
                    )
                },
                regenerateFlow = { _, _ -> retryEvents },
            )
            val viewModel = newViewModel(agent)
            val brief = sampleBrief(bothChannels)

            viewModel.startGeneration(brief)
            advanceUntilIdle()
            viewModel.retryChannel(fb)
            advanceUntilIdle()
            retryEvents.emit(AgentEvent.StepStarted(fb, AgentStep.DRAFT))
            advanceUntilIdle()
            val beforeRotation = viewModel.uiState.value

            // Fragment tạo lại view sau khi xoay màn hình và gọi lại startGeneration.
            viewModel.startGeneration(brief)
            advanceUntilIdle()

            assertEquals(1, generateCalls)
            assertEquals(1, agent.regenerateCalls.size)
            assertEquals(beforeRotation, viewModel.uiState.value)
            assertEquals(ChannelRunStatus.RUNNING, viewModel.uiState.value.channel(fb).status)
        }

    // endregion

    // region Hiển thị

    @Test
    fun `cancelled channel shows its own stream label and only failed or cancelled channels are retryable`() {
        val cancelled = ChannelProgressUiState(channel = fb, status = ChannelRunStatus.CANCELLED)
        assertEquals(R.string.agent_stream_stopped_on_cancel, AgentChannelProgressAdapter.streamLabelRes(cancelled))

        assertTrue(cancelled.isRetryable)
        assertTrue(cancelled.copy(status = ChannelRunStatus.FAILED).isRetryable)
        assertFalse(cancelled.copy(status = ChannelRunStatus.RUNNING).isRetryable)
        assertFalse(cancelled.copy(status = ChannelRunStatus.WAITING).isRetryable)
        assertFalse(cancelled.copy(status = ChannelRunStatus.DONE).isRetryable)
    }

    // endregion

    private fun newViewModel(agent: ControllableContentAgent) = AgentProgressViewModel(
        contentAgent = agent,
        draftReviewRepository = draftRepository,
        savedStateHandle = SavedStateHandle(),
        streamThrottleMillis = 0L,
        clockMillis = { 0L },
    )

    private fun AgentProgressUiState.channel(channel: ChannelType): ChannelProgressUiState =
        channels.first { it.channel == channel }
}
