package com.lttbdd.socialagent.data.analytics

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WeeklyReportRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var storeScope: CoroutineScope
    private lateinit var store: DataStoreWeeklyReportStore
    private lateinit var llmClient: FakeReportLlmClient
    private lateinit var repository: WeeklyReportRepository

    private val day = TimeUnit.DAYS.toMillis(1)
    private var now = day * 40

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = storeScope,
            produceFile = { File(tempFolder.newFolder(), "weekly_report_test.preferences_pb") },
        )
        store = DataStoreWeeklyReportStore(dataStore)
        llmClient = FakeReportLlmClient()
        repository = WeeklyReportRepository(
            metricsDao = db.metricsDao(),
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            llmClient = llmClient,
            reportStore = store,
            now = { now },
        )
    }

    @After
    fun tearDown() {
        db.close()
        storeScope.cancel()
    }

    @Test
    fun `streams report with WRITE_POST task and persists result to DataStore for offline viewing`() = runTest {
        seedRealPostWithMetrics()
        llmClient.chunks = listOf("1. Tăng / giảm gì\n", "Tương tác tăng.\n", "2. Vì sao\n", "3. Tuần sau nên làm gì")

        val events = repository.generateWeeklyReport(ReportLanguage.VI).toList()

        assertEquals(1, llmClient.requests.size)
        assertEquals(LlmTask.WRITE_POST, llmClient.requests.single().task)
        assertTrue(events.any { it is WeeklyReportGenerationEvent.DigestReady })
        assertTrue(events.any { it is WeeklyReportGenerationEvent.Streaming })

        val completed = events.last() as WeeklyReportGenerationEvent.Completed
        assertEquals(
            "1. Tăng / giảm gì\nTương tác tăng.\n2. Vì sao\n3. Tuần sau nên làm gì",
            completed.report.content,
        )
        assertEquals(now, completed.report.generatedAtMillis)
        assertEquals("vi", completed.report.languageTag)
        assertTrue(completed.isSavedOffline)

        val persisted = repository.observeLatestReport().first()
        assertEquals(completed.report, persisted)
    }

    @Test
    fun `uses pre-window Room baseline snapshot to compute weekly delta for older posts`() = runTest {
        db.postDao().insertIfAbsent(
            PostEntity(
                id = "post-old",
                draftId = null,
                channel = ChannelType.FACEBOOK,
                status = PostStatus.PUBLISHED,
                idempotencyKey = "v1:post-old",
                remotePostId = "fb_old_1",
                url = "https://facebook.com/fb_old_1",
                errorMessage = null,
                attemptCount = 1,
                createdAtMillis = now - 20 * day,
                updatedAtMillis = now - 20 * day,
            ),
        )
        // Snapshot mốc nằm trước cửa sổ 14 ngày
        db.metricsDao().insert(
            MetricsSnapshotEntity(
                channel = ChannelType.FACEBOOK,
                remotePostId = "fb_old_1",
                likes = 500,
                comments = 40,
                shares = 10,
                impressions = 4000,
                capturedAtMillis = now - 16 * day,
            ),
        )
        // Snapshot trong tuần hiện tại
        db.metricsDao().insert(
            MetricsSnapshotEntity(
                channel = ChannelType.FACEBOOK,
                remotePostId = "fb_old_1",
                likes = 530,
                comments = 45,
                shares = 12,
                impressions = 4350,
                capturedAtMillis = now - day,
            ),
        )

        val digest = repository.buildCurrentDigest()

        assertEquals(0, digest.currentWeek.postCount)
        assertEquals(30, digest.currentWeek.totalLikes)
        assertEquals(5, digest.currentWeek.totalComments)
        assertEquals(2, digest.currentWeek.totalShares)
        assertEquals(350, digest.currentWeek.totalImpressions)
    }

    @Test
    fun `marks completed event as not saved offline when report store throws on save`() = runTest {
        seedRealPostWithMetrics()
        val failingStore = object : WeeklyReportStore {
            override fun observeLatest(): Flow<StoredWeeklyReport?> = store.observeLatest()
            override suspend fun save(report: StoredWeeklyReport) {
                throw java.io.IOException("disk full")
            }

            override suspend fun clear() = store.clear()
        }
        val repoWithFailingStore = WeeklyReportRepository(
            metricsDao = db.metricsDao(),
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            llmClient = llmClient,
            reportStore = failingStore,
            now = { now },
        )
        llmClient.chunks = listOf("Báo cáo vừa sinh nhưng không lưu được")

        val events = repoWithFailingStore.generateWeeklyReport(ReportLanguage.VI).toList()

        val completed = events.last() as WeeklyReportGenerationEvent.Completed
        assertEquals("Báo cáo vừa sinh nhưng không lưu được", completed.report.content)
        org.junit.Assert.assertFalse(completed.isSavedOffline)
        assertNull(repoWithFailingStore.observeLatestReport().first())
    }

    @Test
    fun `emits InsufficientData and skips LLM when only demo posts exist`() = runTest {
        db.postDao().insertIfAbsent(
            PostEntity(
                id = "demo-1",
                draftId = null,
                channel = ChannelType.FACEBOOK,
                status = PostStatus.PUBLISHED,
                idempotencyKey = "${DEMO_PUBLISH_KEY_PREFIX}1",
                remotePostId = "fb_demo_1",
                url = null,
                errorMessage = null,
                attemptCount = 1,
                createdAtMillis = now - day,
                updatedAtMillis = now - day,
            ),
        )
        db.metricsDao().insert(
            MetricsSnapshotEntity(
                channel = ChannelType.FACEBOOK,
                remotePostId = "fb_demo_1",
                likes = 99,
                comments = 10,
                shares = 5,
                impressions = 400,
                capturedAtMillis = now - day,
            ),
        )

        val events = repository.generateWeeklyReport(ReportLanguage.VI).toList()

        assertEquals(listOf(WeeklyReportGenerationEvent.InsufficientData), events)
        assertEquals(0, llmClient.requests.size)
        assertNull(repository.observeLatestReport().first())
    }

    @Test
    fun `maps budget and API key LlmException failures cleanly`() = runTest {
        seedRealPostWithMetrics()
        val cases = listOf(
            LlmFailure.BUDGET_DAILY_EXCEEDED to WeeklyReportError.BUDGET_DAILY_EXCEEDED,
            LlmFailure.BUDGET_MONTHLY_EXCEEDED to WeeklyReportError.BUDGET_MONTHLY_EXCEEDED,
            LlmFailure.BUDGET_UNAVAILABLE to WeeklyReportError.BUDGET_UNAVAILABLE,
            LlmFailure.BUDGET_EXCEEDED to WeeklyReportError.BUDGET_EXCEEDED,
            LlmFailure.MISSING_API_KEY to WeeklyReportError.MISSING_API_KEY,
            LlmFailure.NETWORK to WeeklyReportError.NETWORK,
        )

        for ((llmFailure, expectedError) in cases) {
            llmClient.error = LlmException(llmFailure)
            val events = repository.generateWeeklyReport(ReportLanguage.EN).toList()
            val failed = events.last() as WeeklyReportGenerationEvent.Failed
            assertEquals(expectedError, failed.error)
        }
    }

    @Test
    fun `emits EMPTY_RESPONSE when LLM returns whitespace only without overwriting saved report`() = runTest {
        seedRealPostWithMetrics()
        val existing = StoredWeeklyReport("Old report", now - day, "en")
        store.save(existing)
        llmClient.chunks = listOf("   ", "\n")

        val events = repository.generateWeeklyReport(ReportLanguage.EN).toList()

        val failed = events.last() as WeeklyReportGenerationEvent.Failed
        assertEquals(WeeklyReportError.EMPTY_RESPONSE, failed.error)
        assertEquals(existing, repository.observeLatestReport().first())
    }

    private suspend fun seedRealPostWithMetrics() {
        db.draftDao().upsert(
            DraftEntity(
                id = "draft-1",
                topicId = "topic-1",
                channel = ChannelType.FACEBOOK,
                text = "Bài viết chia sẻ kinh nghiệm tăng trưởng tuần này.",
                imageUri = null,
                imageAltText = null,
                approved = true,
                updatedAtMillis = now - 2 * day,
            ),
        )
        db.postDao().insertIfAbsent(
            PostEntity(
                id = "post-1",
                draftId = "draft-1",
                channel = ChannelType.FACEBOOK,
                status = PostStatus.PUBLISHED,
                idempotencyKey = "v1:post-1",
                remotePostId = "fb_real_1",
                url = "https://facebook.com/fb_real_1",
                errorMessage = null,
                attemptCount = 1,
                createdAtMillis = now - 2 * day,
                updatedAtMillis = now - 2 * day,
            ),
        )
        db.metricsDao().insert(
            MetricsSnapshotEntity(
                channel = ChannelType.FACEBOOK,
                remotePostId = "fb_real_1",
                likes = 42,
                comments = 8,
                shares = 3,
                impressions = 600,
                capturedAtMillis = now - day,
            ),
        )
    }

    private class FakeReportLlmClient : LlmClient {
        val requests = mutableListOf<ChatRequest>()
        var chunks: List<String> = emptyList()
        var error: Throwable? = null

        override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
            requests += request
            error?.let { throw it }
            chunks.forEach { emit(ChatChunk(it)) }
        }

        override suspend fun classifyComment(comment: Comment): CommentCategory = CommentCategory.PRAISE
        override suspend fun draftReply(comment: Comment, postText: String): String = ""
    }
}
