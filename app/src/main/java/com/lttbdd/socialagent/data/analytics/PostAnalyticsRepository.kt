package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.dao.PostTopicDao
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.database.entity.PostTopicEntity
import com.lttbdd.socialagent.core.database.toModel
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Dữ liệu cho khu vực Phân tích (#67). Chỉ đọc Room: mở màn hình không gọi API mạng xã hội nên offline vẫn xem được.
 */
interface PostAnalyticsRepository {

    /** Bài đã đăng thật có số liệu, kèm định dạng (từ bản nháp) và nhãn chủ đề (nếu đã gán). */
    fun observePosts(): Flow<List<AnalyticsPost>>

    /** Xếp một lượt gán chủ đề nền cho bài chưa có nhãn. Lỗi khi xếp hàng không ảnh hưởng phần còn lại. */
    fun requestTopicLabeling()
}

internal class RoomPostAnalyticsRepository(
    private val postDao: PostDao,
    private val draftDao: DraftDao,
    private val metricsDao: MetricsDao,
    private val topicDao: PostTopicDao,
    private val scheduleTopicLabeling: () -> Unit,
) : PostAnalyticsRepository {

    override fun observePosts(): Flow<List<AnalyticsPost>> = combine(
        postDao.observeAll(),
        draftDao.observeAll(),
        metricsDao.observeLatestPerPost(),
        topicDao.observeAll(),
    ) { posts, drafts, latest, topics ->
        buildPosts(posts, drafts, latest, topics)
    }.distinctUntilChanged()

    override fun requestTopicLabeling() {
        try {
            scheduleTopicLabeling()
        } catch (_: Exception) {
            // Bài vẫn hiện ở nhóm "Chưa phân loại"; lần mở màn hình sau sẽ xếp lại.
        }
    }

    private fun buildPosts(
        posts: List<PostEntity>,
        drafts: List<DraftEntity>,
        latest: List<MetricsSnapshotEntity>,
        topics: List<PostTopicEntity>,
    ): List<AnalyticsPost> {
        val draftsById = drafts.associateBy { it.id }
        val metricsByKey = latest.associateBy { it.channel to it.remotePostId }
        val topicsByKey = topics.associate { (it.channel to it.remotePostId) to it.label }
        return posts.filter { it.isRealPublishedPost() }
            // Phòng trường hợp hai bản ghi cùng trỏ một bài trên mạng xã hội: giữ bản mới nhất như Dashboard (#48).
            .groupBy { it.channel to it.remotePostId!! }
            .map { (_, group) -> group.maxBy { it.updatedAtMillis } }
            .mapNotNull { post ->
                val key = post.channel to post.remotePostId!!
                val metrics = metricsByKey[key]?.takeIf { it.isValid() }?.toModel() ?: return@mapNotNull null
                val draft = post.draftId?.let { draftsById[it] }
                AnalyticsPost(
                    channel = post.channel,
                    remotePostId = key.second,
                    // Mọi câu UPDATE trên `posts` chỉ áp dụng cho bài QUEUED/PUBLISHING, nên với bài PUBLISHED
                    // `updatedAtMillis` chính là lúc bài chuyển sang PUBLISHED (không cần cột riêng).
                    publishedAtMillis = post.updatedAtMillis,
                    textLength = draft?.text?.let(::visibleLength),
                    hasImage = draft?.let { !it.imageUri.isNullOrBlank() },
                    topic = topicsByKey[key],
                    metrics = metrics,
                )
            }
    }

    private fun MetricsSnapshotEntity.isValid(): Boolean =
        likes >= 0 && comments >= 0 && shares >= 0 && (impressions == null || impressions >= 0)

    companion object {
        /** Bài thật đã đăng: bỏ bài Demo (#73) và bài chưa có id trên mạng xã hội. */
        internal fun PostEntity.isRealPublishedPost(): Boolean =
            status == PostStatus.PUBLISHED &&
                !remotePostId.isNullOrBlank() &&
                !idempotencyKey.startsWith(DEMO_PUBLISH_KEY_PREFIX)

        /** Độ dài nội dung tính theo ký tự người đọc thấy (emoji đếm là 1), bỏ khoảng trắng đầu/cuối. */
        internal fun visibleLength(text: String): Int {
            val trimmed = text.trim()
            return trimmed.codePointCount(0, trimmed.length)
        }
    }
}
