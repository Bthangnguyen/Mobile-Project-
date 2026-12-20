package com.lttbdd.socialagent.feature.analytics

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import com.lttbdd.socialagent.data.analytics.ReportLanguage
import com.lttbdd.socialagent.data.analytics.StoredWeeklyReport
import com.lttbdd.socialagent.data.analytics.WeeklyReportError
import com.lttbdd.socialagent.data.analytics.WeeklyReportRepository
import com.lttbdd.socialagent.data.analytics.WeeklyReportStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WeeklyReportViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var db: AppDatabase
    private lateinit var store: InMemoryWeeklyReportStore
    private lateinit var llmClient: ControllableLlmClient
    private lateinit var repository: WeeklyReportRepository

    private val day = TimeUnit.DAYS.toMillis(1)
    private val now = day * 50

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        store = InMemoryWeeklyReportStore()
        llmClient = ControllableLlmClient()
        repository = WeeklyReportRepository(
            metricsDao = db.metricsDao(),
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            llmClient = llmClient,
            reportStore = store,
            now = { now },
            defaultDispatcher = dispatcher,
        )
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `exposes cached offline report immediately on initialization`() = runTest(dispatcher) {
        val cached = StoredWeeklyReport("Báo cáo đã lưu offline", now - day, "vi")
        store.save(cached)

        val viewModel = WeeklyReportViewModel(repository)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(cached, state.latestReport)
        assertEquals("Báo cáo đã lưu offline", state.displayedReportText)
        assertTrue(state.isShowingSavedReport)
    }

    @Test
    fun `streams report, guards duplicate clicks, and saves final result`() = runTest(dispatcher) {
        seedRealPost()
        val gate = CompletableDeferred<Unit>()
        llmClient.onStream = {
            emit(ChatChunk("Phần 1: Tăng trưởng tốt. "))
            gate.await()
            emit(ChatChunk("Phần 2: Nội dung hữu ích."))
        }

        val viewModel = WeeklyReportViewModel(repository)
        advanceUntilIdle()

        viewModel.generateReport(ReportLanguage.VI)
        runCurrent()

        // Bấm lặp trong khi đang sinh: phải bị bỏ qua.
        viewModel.generateReport(ReportLanguage.VI)
        runCurrent()

        assertEquals(1, llmClient.callCount)
        assertTrue(viewModel.uiState.value.isGenerating)
        assertEquals("Phần 1: Tăng trưởng tốt. ", viewModel.uiState.value.displayedReportText)

        gate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value
        assertFalse(finalState.isGenerating)
        assertNull(finalState.error)
        assertEquals(
            "Phần 1: Tăng trưởng tốt. Phần 2: Nội dung hữu ích.",
            finalState.latestReport?.content,
        )
        assertEquals(finalState.latestReport, store.current)
    }

    @Test
    fun `cancelling generation stops stream and preserves previous cached report`() = runTest(dispatcher) {
        seedRealPost()
        val cached = StoredWeeklyReport("Báo cáo cũ", now - day, "vi")
        store.save(cached)
        val neverComplete = CompletableDeferred<Unit>()
        llmClient.onStream = {
            emit(ChatChunk("Đang viết dở..."))
            neverComplete.await()
        }

        val viewModel = WeeklyReportViewModel(repository)
        advanceUntilIdle()

        viewModel.generateReport(ReportLanguage.VI)
        runCurrent()
        assertTrue(viewModel.uiState.value.isGenerating)

        viewModel.cancelGeneration()
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isGenerating)
        assertTrue(state.wasCancelled)
        assertEquals(cached, state.latestReport)
        assertEquals("Báo cáo cũ", state.displayedReportText)
    }

    @Test
    fun `cancelling and immediately regenerating does not reset isGenerating or overlap jobs`() = runTest(dispatcher) {
        seedRealPost()
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        llmClient.onStream = {
            if (llmClient.callCount == 1) {
                emit(ChatChunk("Lượt 1 đang dở..."))
                firstGate.await()
            } else {
                emit(ChatChunk("Lượt 2 phần 1. "))
                secondGate.await()
                emit(ChatChunk("Lượt 2 hoàn tất."))
            }
        }

        val viewModel = WeeklyReportViewModel(repository)
        advanceUntilIdle()

        viewModel.generateReport(ReportLanguage.VI)
        runCurrent()
        assertEquals(1, llmClient.callCount)
        assertTrue(viewModel.uiState.value.isGenerating)

        // Huỷ lượt 1 rồi gọi tạo lại ngay trước khi khối finally của lượt 1 chạy.
        viewModel.cancelGeneration()
        viewModel.generateReport(ReportLanguage.VI)
        runCurrent()

        // Lượt 1 kết thúc sau khi bị huỷ không được reset isGenerating của lượt 2 về false.
        assertEquals(2, llmClient.callCount)
        assertTrue(viewModel.uiState.value.isGenerating)
        assertFalse(viewModel.uiState.value.wasCancelled)
        assertEquals("Lượt 2 phần 1. ", viewModel.uiState.value.displayedReportText)

        // Gọi lặp trong khi lượt 2 đang chạy phải bị chặn, không chạy chồng 2 job.
        viewModel.generateReport(ReportLanguage.VI)
        runCurrent()
        assertEquals(2, llmClient.callCount)

        secondGate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value
        assertFalse(finalState.isGenerating)
        assertNull(finalState.error)
        assertEquals("Lượt 2 phần 1. Lượt 2 hoàn tất.", finalState.latestReport?.content)
    }

    @Test
    fun `shows insufficient data state when database has no real metrics`() = runTest(dispatcher) {
        val viewModel = WeeklyReportViewModel(repository)
        advanceUntilIdle()

        viewModel.generateReport(ReportLanguage.EN)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isGenerating)
        assertTrue(state.insufficientData)
        assertNull(state.error)
        assertEquals(0, llmClient.callCount)
    }

    @Test
    fun `maps budget exceeded error cleanly without losing saved report`() = runTest(dispatcher) {
        seedRealPost()
        val cached = StoredWeeklyReport("Cached report", now - day, "en")
        store.save(cached)
        llmClient.onStream = {
            throw LlmException(LlmFailure.BUDGET_DAILY_EXCEEDED)
        }

        val viewModel = WeeklyReportViewModel(repository)
        advanceUntilIdle()

        viewModel.generateReport(ReportLanguage.EN)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isGenerating)
        assertEquals(WeeklyReportError.BUDGET_DAILY_EXCEEDED, state.error)
        assertEquals(cached, state.latestReport)
    }

    @Test
    fun `exposes unsaved report state when DataStore save throws without faking offline badge`() = runTest(dispatcher) {
        seedRealPost()
        val previousSaved = StoredWeeklyReport("Báo cáo cũ đã lưu", now - day, "vi")
        store.save(previousSaved)
        store.failOnSave = true
        llmClient.onStream = {
            emit(ChatChunk("Báo cáo mới chỉ nằm trong bộ nhớ"))
        }

        val viewModel = WeeklyReportViewModel(repository)
        advanceUntilIdle()

        viewModel.generateReport(ReportLanguage.VI)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isGenerating)
        assertNull(state.error)
        assertEquals(previousSaved, state.latestReport)
        assertEquals("Báo cáo mới chỉ nằm trong bộ nhớ", state.unsavedReport?.content)
        assertEquals("Báo cáo mới chỉ nằm trong bộ nhớ", state.displayedReportText)
        assertTrue(state.isSaveFailed)
        assertFalse(state.isShowingSavedReport)
    }

    private suspend fun seedRealPost() {
        db.postDao().insertIfAbsent(
            PostEntity(
                id = "p1",
                draftId = null,
                channel = ChannelType.FACEBOOK,
                status = PostStatus.PUBLISHED,
                idempotencyKey = "v1:p1",
                remotePostId = "fb_1",
                url = null,
                errorMessage = null,
                attemptCount = 1,
                createdAtMillis = now - 2 * day,
                updatedAtMillis = now - 2 * day,
            ),
        )
        db.metricsDao().insert(
            MetricsSnapshotEntity(
                channel = ChannelType.FACEBOOK,
                remotePostId = "fb_1",
                likes = 25,
                comments = 5,
                shares = 2,
                impressions = 300,
                capturedAtMillis = now - day,
            ),
        )
    }

    private class InMemoryWeeklyReportStore : WeeklyReportStore {
        private val flow = MutableStateFlow<StoredWeeklyReport?>(null)
        var failOnSave: Boolean = false
        val current: StoredWeeklyReport? get() = flow.value
        override fun observeLatest(): Flow<StoredWeeklyReport?> = flow
        override suspend fun save(report: StoredWeeklyReport) {
            if (failOnSave) throw java.io.IOException("simulated DataStore write failure")
            flow.value = report
        }

        override suspend fun clear() {
            flow.value = null
        }
    }

    private class ControllableLlmClient : LlmClient {
        var callCount = 0
        var onStream: suspend kotlinx.coroutines.flow.FlowCollector<ChatChunk>.(ChatRequest) -> Unit = {}

        override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
            callCount++
            onStream(request)
        }

        override suspend fun classifyComment(comment: Comment): CommentCategory = CommentCategory.PRAISE
        override suspend fun draftReply(comment: Comment, postText: String): String = ""
    }
}
