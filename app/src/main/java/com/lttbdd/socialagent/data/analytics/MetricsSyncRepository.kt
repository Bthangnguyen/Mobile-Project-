package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Các kênh đang kết nối; DI nối với kho kênh của F1 để `data/analytics` không phụ thuộc màn Kênh. */
fun interface ConnectedChannelTypes {
    suspend fun current(): Set<ChannelType>
}

/** Kết quả một lượt đồng bộ, để worker quyết định có thử lại hay không. */
data class MetricsSyncResult(
    val postSnapshotsStored: Int = 0,
    val followerSnapshotsStored: Int = 0,
    /** Kênh mà client chưa hỗ trợ lấy số liệu (chưa làm #46): bỏ qua, không lưu số nào. */
    val unsupportedChannels: Set<ChannelType> = emptySet(),
    val failures: Int = 0,
    val networkFailures: Int = 0,
) {
    /** Chỉ thử lại khi mọi lỗi đều do mạng và không lưu được gì: lỗi khác thử lại cũng vô ích. */
    val shouldRetry: Boolean
        get() = networkFailures > 0 && networkFailures == failures &&
            postSnapshotsStored == 0 && followerSnapshotsStored == 0
}

/**
 * Lưu số liệu định kỳ để vẽ đường tăng trưởng (F7, #47). Dashboard (#48), phân tích (#67), báo cáo tuần (#68)
 * và mục tiêu (#70) chỉ đọc Room qua [MetricsDao], không gọi mạng.
 *
 * - Chỉ lấy bài đã đăng thật ([PostStatus.PUBLISHED], có `remotePostId`) trong [POST_WINDOW_MILLIS] gần nhất.
 *   Bài Demo bị bỏ qua để không trộn số giả vào thống kê thật.
 * - Client báo [UnsupportedOperationException] (hoặc `TODO()`) thì cả kênh bị bỏ qua trong lượt này.
 * - Chỉ thêm snapshot khi số liệu đổi hoặc bản mới nhất đã quá [MIN_INTERVAL_MILLIS], để bảng không phình.
 * - Lỗi của một bài hay một kênh không chặn phần còn lại; một kênh lỗi liên tiếp [MAX_CONSECUTIVE_FAILURES] lần
 *   thì dừng kênh đó trong lượt này để không dội API.
 * - Cuối lượt dọn dữ liệu cũ hơn [RETENTION_MILLIS] nhưng giữ bản mới nhất của mỗi bài/kênh.
 * - Không log số liệu, id bài hay token.
 */
class MetricsSyncRepository(
    private val posts: PostDao,
    private val metrics: MetricsDao,
    private val clients: Set<SocialChannelClient>,
    private val connectedChannels: ConnectedChannelTypes,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Lượt định kỳ và lượt "làm mới" có thể trùng thời điểm: chạy nối tiếp để kiểm tra chống trùng đúng. */
    private val mutex = Mutex()

    suspend fun sync(): MetricsSyncResult = mutex.withLock {
        val startedAt = now()
        val tally = Tally()
        syncPosts(startedAt, tally)
        syncFollowers(startedAt, tally)
        metrics.deleteOlderThanKeepingLatest(startedAt - RETENTION_MILLIS)
        metrics.deleteFollowersOlderThanKeepingLatest(startedAt - RETENTION_MILLIS)
        tally.toResult()
    }

    private suspend fun syncPosts(startedAt: Long, tally: Tally) {
        val candidates = posts.getByStatus(listOf(PostStatus.PUBLISHED)).filter { it.isTrackable(startedAt) }
        for ((channel, channelPosts) in candidates.groupBy { it.channel }) {
            val client = clientFor(channel) ?: continue
            var consecutiveFailures = 0
            for (post in channelPosts) {
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) break
                val remotePostId = post.remotePostId ?: continue
                val outcome = attempt(channel, tally) { client.fetchMetrics(remotePostId) }
                when (outcome) {
                    is Attempt.Unsupported -> break
                    is Attempt.Failed -> consecutiveFailures++
                    is Attempt.Done -> {
                        consecutiveFailures = 0
                        if (storePostSnapshot(post, remotePostId, outcome.value)) tally.postSnapshots++
                    }
                }
            }
        }
    }

    private suspend fun syncFollowers(startedAt: Long, tally: Tally) {
        for (channel in connectedChannels.current().sorted()) {
            val client = clientFor(channel) ?: continue
            val outcome = attempt(channel, tally) { client.fetchFollowerCount() }
            if (outcome is Attempt.Done && storeFollowers(channel, outcome.value, startedAt)) tally.followerSnapshots++
        }
    }

    /** `false` khi số liệu không hợp lệ hoặc không đổi so với bản mới nhất còn mới. */
    private suspend fun storePostSnapshot(post: PostEntity, remotePostId: String, value: PostMetrics): Boolean {
        val valid = value.channel == post.channel && value.remotePostId == remotePostId &&
            value.likes >= 0 && value.comments >= 0 && value.shares >= 0 && (value.impressions ?: 0) >= 0
        if (!valid) return false
        // Dùng đồng hồ của app, không dùng thời điểm client trả về, để thứ tự các snapshot luôn nhất quán.
        val capturedAt = now()
        val latest = metrics.getLatest(post.channel, remotePostId)
        if (latest != null && latest.likes == value.likes && latest.comments == value.comments &&
            latest.shares == value.shares && latest.impressions == value.impressions &&
            capturedAt - latest.capturedAtMillis < MIN_INTERVAL_MILLIS
        ) {
            return false
        }
        metrics.insert(
            MetricsSnapshotEntity(
                channel = post.channel,
                remotePostId = remotePostId,
                likes = value.likes,
                comments = value.comments,
                shares = value.shares,
                impressions = value.impressions,
                capturedAtMillis = capturedAt,
            ),
        )
        return true
    }

    private suspend fun storeFollowers(channel: ChannelType, followers: Int, startedAt: Long): Boolean {
        if (followers < 0) return false
        val capturedAt = maxOf(now(), startedAt)
        val latest = metrics.getLatestFollowers(channel)
        if (latest != null && latest.followers == followers &&
            capturedAt - latest.capturedAtMillis < MIN_INTERVAL_MILLIS
        ) {
            return false
        }
        metrics.insertFollowers(FollowerSnapshotEntity(channel = channel, followers = followers, capturedAtMillis = capturedAt))
        return true
    }

    private fun clientFor(channel: ChannelType): SocialChannelClient? = clients.singleOrNull { it.type == channel }

    private fun PostEntity.isTrackable(startedAt: Long): Boolean =
        !remotePostId.isNullOrBlank() &&
            !idempotencyKey.startsWith(DEMO_PUBLISH_KEY_PREFIX) &&
            createdAtMillis >= startedAt - POST_WINDOW_MILLIS

    private suspend fun <T> attempt(channel: ChannelType, tally: Tally, call: suspend () -> T): Attempt<T> = try {
        Attempt.Done(call())
    } catch (e: CancellationException) {
        throw e
    } catch (_: UnsupportedOperationException) {
        tally.unsupported += channel
        Attempt.Unsupported
    } catch (_: NotImplementedError) {
        tally.unsupported += channel
        Attempt.Unsupported
    } catch (e: Exception) {
        tally.failures++
        if (e is IOException) tally.networkFailures++
        Attempt.Failed
    }

    private sealed interface Attempt<out T> {
        data class Done<T>(val value: T) : Attempt<T>
        data object Unsupported : Attempt<Nothing>
        data object Failed : Attempt<Nothing>
    }

    private class Tally {
        var postSnapshots = 0
        var followerSnapshots = 0
        val unsupported = mutableSetOf<ChannelType>()
        var failures = 0
        var networkFailures = 0

        fun toResult() = MetricsSyncResult(postSnapshots, followerSnapshots, unsupported.toSet(), failures, networkFailures)
    }

    companion object {
        /** Chỉ theo dõi bài đăng trong 90 ngày gần nhất; bài cũ hơn hiếm khi còn tăng tương tác. */
        val POST_WINDOW_MILLIS: Long = TimeUnit.DAYS.toMillis(90)

        /** Số liệu không đổi thì vẫn ghi lại tối thiểu mỗi ngày một lần, để đường tăng trưởng không bị đứt. */
        val MIN_INTERVAL_MILLIS: Long = TimeUnit.HOURS.toMillis(24)

        val RETENTION_MILLIS: Long = TimeUnit.DAYS.toMillis(365)

        const val MAX_CONSECUTIVE_FAILURES = 3
    }
}
