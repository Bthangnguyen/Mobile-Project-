package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.database.toModel
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Nguồn danh sách kênh đang kết nối; DI nối với kho kênh F1 để tách phụ thuộc. */
fun interface DashboardConnectedChannels {
    fun observe(): Flow<Set<ChannelType>>
}

/** Cổng kích hoạt đồng bộ số liệu dùng chung với #47 (`MetricsSyncWorker.syncNow`). */
fun interface MetricsSyncTrigger {
    fun enqueueSyncNow()
}

/**
 * Kho dữ liệu Dashboard tăng trưởng (F7, #48):
 * đọc toàn bộ dữ liệu offline-first từ Room ([MetricsDao]) và ủy quyền làm mới cho [MetricsSyncWorker.syncNow].
 */
interface AnalyticsDashboardRepository {
    fun observeDashboard(): Flow<DashboardSnapshot>
    suspend fun refresh(): DashboardRefreshOutcome
}

internal class RoomAnalyticsDashboardRepository(
    private val postDao: PostDao,
    private val draftDao: DraftDao,
    private val metricsDao: MetricsDao,
    private val connectedChannels: DashboardConnectedChannels,
    private val syncTrigger: MetricsSyncTrigger,
    private val isDemoModeEnabled: suspend () -> Boolean = { false },
) : AnalyticsDashboardRepository {

    override fun observeDashboard(): Flow<DashboardSnapshot> {
        val realPublishedPosts = postDao.observeAll().map { posts ->
            posts.filter { it.isRealPublishedPost() }
        }.distinctUntilChanged()

        val draftExcerpts = draftDao.observeAll().map { drafts ->
            drafts.associate { it.id to buildExcerpt(it.text) }
        }.distinctUntilChanged()

        // Dùng truy vấn tổng hợp của #47 (observeLatestPerPost + observeBetween) thay vì mở N Flow cho từng bài.
        val trackedPostsFlow: Flow<List<TrackedPostSnapshot>> = combine(
            realPublishedPosts,
            draftExcerpts,
            metricsDao.observeLatestPerPost(),
            metricsDao.observeBetween(0L, Long.MAX_VALUE),
        ) { posts, excerpts, latestEntities, historyEntities ->
            buildTrackedPosts(posts, excerpts, latestEntities, historyEntities)
        }

        // Đọc lịch sử follower trực tiếp từ bảng Room follower_snapshots (#47) để đồng nhất với LocalChannelDataCleanup.
        val followerHistoryFlow: Flow<Map<ChannelType, List<FollowerPoint>>> = combine(
            metricsDao.observeFollowerHistory(ChannelType.FACEBOOK),
            metricsDao.observeFollowerHistory(ChannelType.LINKEDIN),
        ) { fbEntities, liEntities ->
            buildMap {
                val fb = fbEntities
                    .filter { it.followers >= 0 && it.capturedAtMillis >= 0L }
                    .map { FollowerPoint(it.channel, it.followers, it.capturedAtMillis) }
                if (fb.isNotEmpty()) put(ChannelType.FACEBOOK, fb)

                val li = liEntities
                    .filter { it.followers >= 0 && it.capturedAtMillis >= 0L }
                    .map { FollowerPoint(it.channel, it.followers, it.capturedAtMillis) }
                if (li.isNotEmpty()) put(ChannelType.LINKEDIN, li)
            }
        }

        val postCountsFlow = realPublishedPosts.map { posts ->
            posts.groupBy { it.channel }
                .mapValues { (_, items) -> items.mapNotNull { it.remotePostId }.distinct().size }
        }

        return combine(
            followerHistoryFlow,
            trackedPostsFlow,
            postCountsFlow,
            connectedChannels.observe(),
        ) { followers, trackedPosts, postCounts, connected ->
            DashboardSnapshot(
                followerHistory = followers,
                trackedPosts = trackedPosts,
                publishedPostCountByChannel = postCounts,
                connectedChannels = connected,
            )
        }
    }

    override suspend fun refresh(): DashboardRefreshOutcome {
        if (isDemoModeEnabled()) {
            // Chế độ Demo (#73): không kích hoạt đồng bộ mạng và không trộn số giả vào Room.
            return DashboardRefreshOutcome.DEMO_MODE
        }

        val connected = try {
            connectedChannels.observe().first()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Không fallback sang danh sách bài đã đăng khi đọc trạng thái kênh thất bại.
            return DashboardRefreshOutcome.FAILED
        }

        if (connected.isEmpty()) {
            // Không có kênh đang kết nối -> không kích hoạt đồng bộ mạng.
            return DashboardRefreshOutcome.NO_CONNECTED_CHANNELS
        }

        return try {
            syncTrigger.enqueueSyncNow()
            DashboardRefreshOutcome.SYNC_QUEUED
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            DashboardRefreshOutcome.FAILED
        }
    }

    private fun buildTrackedPosts(
        posts: List<PostEntity>,
        excerpts: Map<String, String?>,
        latestEntities: List<MetricsSnapshotEntity>,
        historyEntities: List<MetricsSnapshotEntity>,
    ): List<TrackedPostSnapshot> {
        if (posts.isEmpty()) return emptyList()

        // Gom theo khóa (channel, remotePostId) lấy bài mới nhất phòng trùng remotePostId.
        val uniquePosts = posts
            .groupBy { it.channel to requireNotNull(it.remotePostId) }
            .values
            .map { group -> group.maxBy { it.updatedAtMillis } }

        val latestByKey = latestEntities.associateBy { it.channel to it.remotePostId }
        val historyByKey = historyEntities.groupBy { it.channel to it.remotePostId }

        return uniquePosts.mapNotNull { post ->
            val remoteId = requireNotNull(post.remotePostId)
            val key = post.channel to remoteId
            val latest = latestByKey[key]
                ?.toModel()
                ?.takeIf { it.isValidFor(post.channel, remoteId) }
                ?: return@mapNotNull null

            val validHistory = historyByKey[key]
                .orEmpty()
                .map { it.toModel() }
                .filter { it.isValidFor(post.channel, remoteId) }
                .sortedBy { it.capturedAtMillis }
                .ifEmpty { listOf(latest) }

            TrackedPostSnapshot(
                channel = post.channel,
                remotePostId = remoteId,
                excerpt = post.draftId?.let { excerpts[it] },
                url = post.url,
                publishedAtMillis = post.updatedAtMillis,
                latestMetrics = latest,
                history = validHistory,
            )
        }
    }

    private fun PostEntity.isRealPublishedPost(): Boolean =
        status == PostStatus.PUBLISHED &&
            !remotePostId.isNullOrBlank() &&
            !idempotencyKey.startsWith(DEMO_PUBLISH_KEY_PREFIX)

    private fun PostMetrics.isValidFor(expectedChannel: ChannelType, expectedPostId: String): Boolean =
        channel == expectedChannel &&
            remotePostId == expectedPostId &&
            likes >= 0 &&
            comments >= 0 &&
            shares >= 0 &&
            (impressions == null || impressions >= 0) &&
            capturedAtMillis >= 0L

    private fun buildExcerpt(raw: String): String? {
        val collapsed = raw.trim().replace(Regex("\\s+"), " ")
        if (collapsed.isEmpty()) return null
        return if (collapsed.length <= MAX_EXCERPT_CHARS) {
            collapsed
        } else {
            collapsed.take(MAX_EXCERPT_CHARS - 1).trimEnd() + "…"
        }
    }

    private companion object {
        const val MAX_EXCERPT_CHARS = 90
    }
}
