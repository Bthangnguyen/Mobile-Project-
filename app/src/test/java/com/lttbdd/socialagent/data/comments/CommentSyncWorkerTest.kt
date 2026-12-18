package com.lttbdd.socialagent.data.comments

import android.app.Application
import android.app.NotificationManager
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import kotlinx.coroutines.flow.first
import org.robolectric.Shadows.shadowOf
import com.lttbdd.socialagent.data.demo.DataStoreDemoModeStore
import android.content.Context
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
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CommentSyncWorkerTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun schedulesOnlyOnePeriodicWorkWithNetworkConstraint() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )

        repeat(2) { CommentSyncWorker.schedule(context) }

        val work = WorkManager.getInstance(context).getWorkInfosForUniqueWork(CommentSyncWorker.WORK_NAME).get().single()
        assertEquals(NetworkType.CONNECTED, work.constraints.requiredNetworkType)
        assertEquals(900_000L, work.periodicityInfo?.repeatIntervalMillis)
    }

    @Test
    fun retriesTransientFailureAndWaitsForNextPeriodOnPermanentFailure() = runTest {
        val partialTransient = CommentSyncResult(hasFailures = true, shouldRetry = true)
        val permanent = CommentSyncResult(hasFailures = true, shouldRetry = false)

        assertEquals(ListenableWorker.Result.retry(), worker { partialTransient }.doWork())
        assertEquals(ListenableWorker.Result.success(), worker { permanent }.doWork())
    }

    @Test
    @Config(sdk = [33])
    fun workerRespectsPermissionAndChannelAndOpensStoredComment() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val preferences = CommentNotificationPreferences(app)
        assertEquals(CommentNotificationSettings(false, false), preferences.settings.first())
        preferences.setEnabled(ChannelType.FACEBOOK, true)
        assertEquals(CommentNotificationSettings(true, false), CommentNotificationPreferences(app).settings.first())
        CommentNotificationPublisher.createChannel(app)
        val comment = Comment("one", ChannelType.FACEBOOK, "123_1", "Author", "private", 100)
        val sync = CommentSync {
            CommentSyncResult(newComments = listOf(comment, comment.copy(channel = ChannelType.LINKEDIN)))
        }
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        worker(sync).doWork()
        assertEquals(0, manager.activeNotifications.size)
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(ListenableWorker.Result.success(), worker(sync).doWork())
        val pending = manager.activeNotifications.single().notification.contentIntent
        assertEquals(true, pending.isImmutable)
        val intent = shadowOf(pending).savedIntent
        assertEquals("one", intent.getStringExtra(CommentNotificationPublisher.EXTRA_COMMENT_ID))
        assertEquals("FACEBOOK", intent.getStringExtra(CommentNotificationPublisher.EXTRA_CHANNEL))
    }

    private fun worker(sync: CommentSync): CommentSyncWorker =
        TestListenableWorkerBuilder<CommentSyncWorker>(context)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker = CommentSyncWorker(
                    appContext,
                    workerParameters,
                    sync,
                    CommentNotificationPreferences(appContext),
                    CommentNotificationPublisher(appContext, DataStoreDemoModeStore(appContext), CommentNotificationPreferences(appContext)),
                )
            })
            .build()
}
