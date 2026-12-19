package com.lttbdd.socialagent.data.comments

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/** Đồng bộ định kỳ qua cùng repository mà hộp thư dùng khi kéo làm mới. */
@HiltWorker
class CommentSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val sync: CommentSync,
    private val preferences: CommentNotificationPreferences,
    private val notifications: CommentNotificationPublisher,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        val result = sync.sync()
        val published = notifications.publish(result.newComments)
        result.pendingIds.forEach { (scope, ids) ->
            val sentIds = ids.filter { it in published }.mapTo(mutableSetOf()) { it.second }
            if (sentIds.isNotEmpty()) preferences.updatePending(scope, add = emptySet(), remove = sentIds)
        }
        if (result.shouldRetry) Result.retry() else Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (_: IOException) {
        Result.retry()
    } catch (_: Exception) {
        // Lần định kỳ sau sẽ đọc lại trạng thái nếu kho lưu trữ chưa sẵn sàng.
        Result.success()
    }

    companion object {
        internal const val WORK_NAME = "comment-sync"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<CommentSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
