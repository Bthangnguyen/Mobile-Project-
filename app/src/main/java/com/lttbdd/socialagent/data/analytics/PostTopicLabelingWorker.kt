package com.lttbdd.socialagent.data.analytics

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
 * Hàng đợi nền gán chủ đề cho bài đã đăng (#67). Một lượt xử lý tuần tự các bài chưa có nhãn.
 *
 * Luôn trả `success`: bài chưa gán được sẽ được xếp lại ở lần mở màn Phân tích sau, nên không cần
 * WorkManager tự thử lại (tránh gửi lặp request khi AI chưa cấu hình hoặc đã chạm trần ngân sách).
 */
@HiltWorker
class PostTopicLabelingWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val labeler: PostTopicLabeler,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        labeler.labelPending()
        return Result.success()
    }

    companion object {
        internal const val WORK_NAME = "post-topic-labeling"

        /** `KEEP`: đã có lượt chờ/đang chạy thì không xếp thêm; lượt đó tự đọc lại danh sách bài. */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<PostTopicLabelingWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}
