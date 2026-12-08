package com.lttbdd.socialagent.data.comments

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Hàng đợi nền phân loại bình luận (Issue #43). Một lượt xử lý mọi bình luận chưa có nhãn của mọi kênh.
 *
 * Luôn trả `success`: bình luận chưa phân loại được sẽ được xếp lại ở lượt đồng bộ sau
 * (kéo để làm mới hoặc [CommentSyncWorker] định kỳ), nên không cần WorkManager tự thử lại.
 */
@HiltWorker
class CommentClassificationWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val classifier: CommentClassifier,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        classifier.classifyPending()
        return Result.success()
    }

    companion object {
        internal const val WORK_NAME = "comment-classification"

        /**
         * `KEEP`: nếu đã có lượt đang chờ/đang chạy thì không xếp thêm. Lượt đang chạy tự đọc lại danh sách
         * nên vẫn nhận các bình luận vừa đồng bộ.
         */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<CommentClassificationWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}
