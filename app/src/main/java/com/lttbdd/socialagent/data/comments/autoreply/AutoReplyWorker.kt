package com.lttbdd.socialagent.data.comments.autoreply

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

@HiltWorker
class AutoReplyWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val processor: AutoReplyProcessor,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        try {
            processor.run()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Không retry thao tác gửi. Lần chạy sau chỉ được giữ chỗ cho bình luận chưa có quyết định.
        }
        return Result.success()
    }

    companion object {
        internal const val PERIODIC_NAME = "comment-auto-reply-periodic"
        internal const val IMMEDIATE_NAME = "comment-auto-reply-new-comments"

        private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_NAME, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<AutoReplyWorker>(15, TimeUnit.MINUTES).setConstraints(constraints()).build(),
            )
        }

        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_NAME, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<AutoReplyWorker>().setConstraints(constraints()).build(),
            )
        }
    }
}
