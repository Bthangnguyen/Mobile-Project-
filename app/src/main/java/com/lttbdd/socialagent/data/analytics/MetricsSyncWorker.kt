package com.lttbdd.socialagent.data.analytics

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

/** Lấy số liệu định kỳ cho F7 (#47); cùng repository với lượt "làm mới" của dashboard. */
@HiltWorker
class MetricsSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: MetricsSyncRepository,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        if (repository.sync().shouldRetry) Result.retry() else Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Lỗi đọc/ghi Room: lần định kỳ sau sẽ thử lại, không retry dồn dập.
        Result.success()
    }

    companion object {
        internal const val PERIODIC_NAME = "metrics-sync"
        internal const val IMMEDIATE_NAME = "metrics-sync-now"

        /** 6 giờ một lần: đủ dày để vẽ đường tăng trưởng, không tốn quota API của mạng xã hội. */
        internal const val INTERVAL_HOURS = 6L

        private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<MetricsSyncWorker>(INTERVAL_HOURS, TimeUnit.HOURS)
                .setConstraints(constraints())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** Cho nút "làm mới" của dashboard (#48): bấm nhiều lần chỉ chạy một lượt. */
        fun syncNow(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_NAME,
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<MetricsSyncWorker>().setConstraints(constraints()).build(),
            )
        }
    }
}
