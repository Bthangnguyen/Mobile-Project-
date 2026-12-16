package com.lttbdd.socialagent.data.comments

import android.app.Application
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
                    CommentNotificationPublisher(appContext, CommentNotificationPreferences(appContext)),
                )
            })
            .build()
}
