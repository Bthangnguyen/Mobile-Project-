package com.lttbdd.socialagent.data.comments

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
import com.lttbdd.socialagent.core.database.entity.CommentEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import com.lttbdd.socialagent.data.fake.FakeLlmClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CommentClassificationWorkerTest {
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
    fun repeatedSyncKeepsOneQueuedRunThatWaitsForNetwork() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )

        repeat(3) { CommentClassificationWorker.enqueue(context) }

        val work = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(CommentClassificationWorker.WORK_NAME).get()
        assertEquals(1, work.size)
        assertEquals(NetworkType.CONNECTED, work.single().constraints.requiredNetworkType)
    }

    @Test
    fun workerLabelsPendingComments() = runTest {
        db.commentDao().upsertAll(listOf(row("1", "Bao giờ mở bán?")))

        val result = runWorker(FakeLlmClient(chunkDelayMillis = 0))

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(CommentCategory.QUESTION, db.commentDao().observe().first().single().category)
    }

    @Test
    fun unavailableAiFinishesWithoutRetryAndLeavesCommentUnclassified() = runTest {
        db.commentDao().upsertAll(listOf(row("1", "Hay quá")))
        val noProvider = object : LlmClient by FakeLlmClient() {
            override suspend fun classifyComment(comment: Comment): CommentCategory =
                throw LlmException(LlmFailure.MISSING_CONFIGURATION)
        }

        // Không tự thử lại: lượt đồng bộ sau sẽ xếp lại sau khi người dùng cấu hình AI.
        assertEquals(ListenableWorker.Result.success(), runWorker(noProvider))
        assertEquals(null, db.commentDao().observe().first().single().category)
    }

    private suspend fun runWorker(llm: LlmClient): ListenableWorker.Result =
        TestListenableWorkerBuilder<CommentClassificationWorker>(context)
            .setWorkerFactory(
                object : WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ) = CommentClassificationWorker(
                        appContext,
                        workerParameters,
                        CommentClassifier(db.commentClassificationDao(), llm),
                    )
                },
            )
            .build()
            .doWork()

    private fun row(id: String, text: String) =
        CommentEntity(id, ChannelType.FACEBOOK, "post", "Author", text, 0L, null, CommentStatus.NEW)
}
