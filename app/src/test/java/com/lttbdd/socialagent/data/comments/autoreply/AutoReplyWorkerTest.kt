package com.lttbdd.socialagent.data.comments.autoreply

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
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AutoReplyWorkerTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun periodicAndImmediateWorkAreUniqueAndRequireNetwork() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        repeat(2) { AutoReplyWorker.schedule(context); AutoReplyWorker.enqueue(context) }
        for (name in listOf(AutoReplyWorker.PERIODIC_NAME, AutoReplyWorker.IMMEDIATE_NAME)) {
            val work = WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get().single()
            assertEquals(NetworkType.CONNECTED, work.constraints.requiredNetworkType)
        }
    }

    @Test fun apiTimeoutDoesNotRequestWorkManagerRetry() = runTest {
        val store = MemoryAutoReplyStore()
        val transport = TestAutoReplyTransport().apply { sendError = java.io.IOException("timeout") }
        val processor = AutoReplyProcessor(store, transport, TestAutoReplyPolicy()) { 300 }
        val worker = TestListenableWorkerBuilder<AutoReplyWorker>(context)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                    AutoReplyWorker(appContext, workerParameters, processor)
            }).build()
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertEquals(AutoReplyOutcome.UNKNOWN, store.decisions.value.single().outcome)
    }
}
