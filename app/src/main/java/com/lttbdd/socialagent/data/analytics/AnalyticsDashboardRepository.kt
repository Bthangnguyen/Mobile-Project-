package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.database.toEntity
import com.lttbdd.socialagent.core.database.toModel
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Nguồn danh sách kênh đang kết nối; DI nối với kho kênh F1 để tách phụ thuộc. */
fun interface DashboardConnectedChannels {
    fun observe(): Flow<Set<ChannelType>>
}

/** Kho dữ liệu Dashboard tăng trưởng (F7, #48): đọc offline-first từ Room và làm mới qua [SocialChannelClient]. */
interface AnalyticsDashboardRepository {
    fun observeDashboard(): Flow<DashboardSnapshot>
    suspend fun refresh(): DashboardRefreshOutcome
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class RoomAnalyticsDashboardRepository(
    private val postDao: PostDao,
    private val draftDao: DraftDao,
    private val metricsDao: MetricsDao,
    private val followerHistoryStore: FollowerHistoryStore,
    private val clients: Set<SocialChannelClient>,
    private val connectedChannels: DashboardConnectedChannels,
    private val isDemoModeEnabled: suspend () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
) : AnalyticsDashboardRepository {

    private val refreshMutex = Mutex()
    private val clientsByChannel = clients.associateBy { it.type }

    override fun observeDashboard(): Flow<DashboardSnapshot> {
        val realPublishedPosts = postDao.observeAll().map { posts ->
            posts.filter { it.isRealPublishedPost() }
        }.distinctUntilChanged()

        val draftExcerpts = draftDao.observeAll().map { drafts ->
            drafts.associate { it.id to buildExcerpt(it.text) }
        }.distinctUntilChanged()

        val trackedPostsFlow = combine(realPublishedPosts, draftExcerpts) { posts, excerpts ->
            posts to excerpts
        }.flatMapLatest { (posts, excerpts) ->
            // Gom theo khóa (channel, remotePostId) lấy bài mới nhất phòng trùng remotePostId.
            val uniquePosts = posts
                .groupBy { it.channel to requireNotNull(it.remotePostId) }
                .values
                .map { group -> group.maxBy { it.updatedAtMillis } }

            if (uniquePosts.isEmpty()) {
                flowOf(emptyList())
            } else {
                val perPostFlows = uniquePosts.map { post ->
                    val remoteId = requireNotNull(post.remotePostId)
                    metricsDao.observeHistory(post.channel, remoteId).map { entities ->
                        val validHistory = entities.map { it.toModel() }.filter { it.isValidFor(post.channel, remoteId) }
                        val latest = validHistory.maxByOrNull { it.capturedAtMillis } ?: return@map null
                        TrackedPostSnapshot(
                            channel = post.channel,
                            remotePostId = remoteId,
                            excerpt = post.draftId?.let { excerpts[it] },
                            url = post.url,
                            publishedAtMillis = post.updatedAtMillis,
                            latestMetrics = latest,
                            history = validHistory.sortedBy { it.capturedAtMillis },
                        )
                    }
                }
                combine(perPostFlows) { items -> items.filterNotNull() }
            }
        }

        val postCountsFlow = realPublishedPosts.map { posts ->
            posts.groupBy { it.channel }
                .mapValues { (_, items) -> items.mapNotNull { it.remotePostId }.distinct().size }
        }

        return combine(
            followerHistoryStore.observeAll(),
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

    override suspend fun refresh(): DashboardRefreshOutcome = refreshMutex.withLock {
        if (isDemoModeEnabled()) {
            // Chế độ Demo (#73): không gọi mạng và không ghi số giả vào bảng số liệu thật.
            return@withLock DashboardRefreshOutcome()
        }

        val startedAt = now()
        val windowStart = startedAt - POST_SYNC_WINDOW_MILLIS
        val publishedPosts = postDao.getByStatus(listOf(PostStatus.PUBLISHED))
            .filter { it.isRealPublishedPost() && it.updatedAtMillis >= windowStart }

        var syncedPosts = 0
        var syncedFollowers = 0
        var failedCount = 0
        val unsupported = mutableSetOf<ChannelType>()

        for ((channel, channelPosts) in publishedPosts.groupBy { it.channel }) {
            val client = clientsByChannel[channel] ?: continue
            val remoteIds = channelPosts.mapNotNull { it.remotePostId }.distinct()
            for (remotePostId in remoteIds) {
                try {
                    val metrics = client.fetchMetrics(remotePostId)
                    if (!metrics.isValidFor(channel, remotePostId)) {
                        failedCount++
                        continue
                    }
                    val latest = metricsDao.getLatest(channel, remotePostId)?.toModel()
                    val shouldStore = latest == null ||
                        latest.hasMetricChangeComparedTo(metrics) ||
                        metrics.capturedAtMillis - latest.capturedAtMillis >= MIN_SNAPSHOT_INTERVAL_MILLIS
                    if (shouldStore) {
                        metricsDao.insert(metrics.toEntity())
                        syncedPosts++
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: UnsupportedOperationException) {
                    unsupported += channel
                    break
                } catch (_: NotImplementedError) {
                    unsupported += channel
                    break
                } catch (_: Exception) {
                    // Lỗi một bài không chặn các bài khác; giữ nguyên snapshot cũ trong Room.
                    failedCount++
                }
            }
        }

        val connected = try {
            connectedChannels.observe().first()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            failedCount++
            emptySet()
        }

        val channelsToSyncFollowers = connected.ifEmpty {
            publishedPosts.map { it.channel }.toSet()
        }
        for (channel in channelsToSyncFollowers) {
            if (channel in unsupported) continue
            val client = clientsByChannel[channel] ?: continue
            try {
                val followers = client.fetchFollowerCount()
                if (followers < 0) {
                    failedCount++
                    continue
                }
                if (followerHistoryStore.record(channel, followers, startedAt)) {
                    syncedFollowers++
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: UnsupportedOperationException) {
                unsupported += channel
            } catch (_: NotImplementedError) {
                unsupported += channel
            } catch (_: Exception) {
                failedCount++
            }
        }

        DashboardRefreshOutcome(
            syncedPosts = syncedPosts,
            syncedFollowers = syncedFollowers,
            unsupportedChannels = unsupported,
            failedCount = failedCount,
        )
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

    private fun PostMetrics.hasMetricChangeComparedTo(other: PostMetrics): Boolean =
        likes != other.likes ||
            comments != other.comments ||
            shares != other.shares ||
            impressions != other.impressions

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
        val POST_SYNC_WINDOW_MILLIS: Long = TimeUnit.DAYS.toMillis(90)
        val MIN_SNAPSHOT_INTERVAL_MILLIS: Long = TimeUnit.HOURS.toMillis(24)
    }
}
