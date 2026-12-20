package com.lttbdd.socialagent.data.analytics

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import com.lttbdd.socialagent.data.fake.FakeLlmClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Issue #67: hàng đợi nền gán chủ đề. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PostTopicLabelingWorkerTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `opening the screen repeatedly keeps one queued run that waits for network`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )

        repeat(3) { PostTopicLabelingWorker.enqueue(context) }

        val work = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(PostTopicLabelingWorker.WORK_NAME).get()
        assertEquals(1, work.size)
        assertEquals(NetworkType.CONNECTED, work.single().constraints.requiredNetworkType)
    }

    @Test
    fun `unavailable AI finishes without retry and leaves the post unclassified`() = runTest {
        db.draftDao().upsert(DraftEntity("d1", "t1", ChannelType.FACEBOOK, "Bài đã đăng", null, null, true, 1))
        db.postDao().insertIfAbsent(
            PostEntity("p1", "d1", ChannelType.FACEBOOK, PostStatus.PUBLISHED, "v1:p1", "r1", null, null, 1, 1, 5_000),
        )
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "r1", 1, 0, 0, 10, 6_000))
        var calls = 0
        val failing = object : LlmClient by FakeLlmClient() {
            override fun streamChat(request: ChatRequest): Flow<ChatChunk> =
                flow {
                    calls++
                    throw LlmException(LlmFailure.MISSING_API_KEY)
                }
        }

        // Không tự thử lại: lần mở màn Phân tích sau sẽ xếp lại sau khi người dùng cấu hình AI.
        assertEquals(ListenableWorker.Result.success(), runWorker(failing))
        assertEquals(1, calls)
        assertNull(db.postTopicDao().get(ChannelType.FACEBOOK, "r1"))
    }

    private suspend fun runWorker(llm: LlmClient): ListenableWorker.Result =
        TestListenableWorkerBuilder<PostTopicLabelingWorker>(context)
            .setWorkerFactory(
                object : WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ) = PostTopicLabelingWorker(
                        appContext,
                        workerParameters,
                        PostTopicLabeler(
                            db.postDao(), db.draftDao(), db.metricsDao(), db.postTopicDao(), llm,
                            isDemoMode = { false },
                            now = { 10_000L },
                        ),
                    )
                },
            )
            .build()
            .doWork()
}
