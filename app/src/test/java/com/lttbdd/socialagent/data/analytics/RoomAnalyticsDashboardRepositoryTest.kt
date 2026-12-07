package com.lttbdd.socialagent.data.analytics

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.PostMetrics
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.core.model.PublishResult
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RoomAnalyticsDashboardRepositoryTest {

    private lateinit var db: AppDatabase
    private lateinit var followerStore: InMemoryFollowerHistoryStore
    private val connectedFlow = MutableStateFlow(setOf(ChannelType.FACEBOOK, ChannelType.LINKEDIN))

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        followerStore = InMemoryFollowerHistoryStore()
    }

    @After
    fun tearDown() {
        if (db.isOpen) db.close()
    }

    @Test
    fun `observeDashboard reads real published posts with draft excerpts and excludes demo posts`() = runTest {
        db.draftDao().upsert(DraftEntity("d-fb", "t1", ChannelType.FACEBOOK, "  Bài Facebook   thật  ", null, null, true, 1_000L))
        db.draftDao().upsert(DraftEntity("d-demo", "t2", ChannelType.FACEBOOK, "Bài Demo", null, null, true, 1_000L))
        db.postDao().insertIfAbsent(
            PostEntity("p-fb", "d-fb", ChannelType.FACEBOOK, PostStatus.PUBLISHED, "v1:key-fb", "123_1", null, null, 0, 1_000L, 2_000L),
        )
        db.postDao().insertIfAbsent(
            PostEntity("p-demo", "d-demo", ChannelType.FACEBOOK, PostStatus.PUBLISHED, "${DEMO_PUBLISH_KEY_PREFIX}1", "demo-1", null, null, 0, 1_000L, 2_000L),
        )
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "123_1", 20, 4, 2, 500, 3_000L))
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "demo-1", 999, 99, 99, 1_000, 3_000L))
        followerStore.record(ChannelType.FACEBOOK, 1_500, 3_000L)

        val repo = RoomAnalyticsDashboardRepository(
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            metricsDao = db.metricsDao(),
            followerHistoryStore = followerStore,
            clients = emptySet(),
            connectedChannels = { connectedFlow },
        )

        val snapshot = repo.observeDashboard().first()
        assertEquals(1, snapshot.trackedPosts.size)
        val tracked = snapshot.trackedPosts.single()
        assertEquals("123_1", tracked.remotePostId)
        assertEquals("Bài Facebook thật", tracked.excerpt)
        assertEquals(20, tracked.latestMetrics.likes)
        assertEquals(1, snapshot.publishedPostCountByChannel[ChannelType.FACEBOOK])
        assertEquals(1_500, snapshot.followerHistory[ChannelType.FACEBOOK]?.single()?.followers)
    }

    @Test
    fun `refresh stores valid snapshots, deduplicates unchanged metrics, skips unsupported channels, and isolates errors`() = runTest {
        val now = 100_000_000L
        db.postDao().insertIfAbsent(
            PostEntity("p-fb-ok", null, ChannelType.FACEBOOK, PostStatus.PUBLISHED, "v1:fb1", "fb-ok", null, null, 0, now - 10_000L, now - 5_000L),
        )
        db.postDao().insertIfAbsent(
            PostEntity("p-fb-err", null, ChannelType.FACEBOOK, PostStatus.PUBLISHED, "v1:fb2", "fb-err", null, null, 0, now - 10_000L, now - 5_000L),
        )
        db.postDao().insertIfAbsent(
            PostEntity("p-li", null, ChannelType.LINKEDIN, PostStatus.PUBLISHED, "v1:li1", "urn:li:share:1", null, null, 0, now - 10_000L, now - 5_000L),
        )

        val fbClient = StubClient(
            type = ChannelType.FACEBOOK,
            onMetrics = { postId ->
                if (postId == "fb-err") throw IOException("Network timeout")
                PostMetrics(ChannelType.FACEBOOK, postId, likes = 12, comments = 3, shares = 1, impressions = 300, capturedAtMillis = now)
            },
            onFollowers = { 2_400 },
        )
        val liClient = StubClient(
            type = ChannelType.LINKEDIN,
            onMetrics = { throw UnsupportedOperationException("Not yet implemented") },
            onFollowers = { throw UnsupportedOperationException("Not yet implemented") },
        )

        val repo = RoomAnalyticsDashboardRepository(
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            metricsDao = db.metricsDao(),
            followerHistoryStore = followerStore,
            clients = setOf(fbClient, liClient),
            connectedChannels = { connectedFlow },
            now = { now },
        )

        val firstOutcome = repo.refresh()
        assertEquals(1, firstOutcome.syncedPosts)
        assertEquals(1, firstOutcome.syncedFollowers)
        assertEquals(1, firstOutcome.failedCount)
        assertEquals(setOf(ChannelType.LINKEDIN), firstOutcome.unsupportedChannels)

        // Gọi lại ngay với cùng số liệu -> không lưu snapshot trùng
        val secondOutcome = repo.refresh()
        assertEquals(0, secondOutcome.syncedPosts)
        assertEquals(0, secondOutcome.syncedFollowers)
        assertEquals(1, db.metricsDao().observeHistory(ChannelType.FACEBOOK, "fb-ok").first().size)
    }

    @Test
    fun `refresh does not call clients or store data when demo mode is enabled`() = runTest {
        var clientCalled = false
        val fbClient = StubClient(
            type = ChannelType.FACEBOOK,
            onMetrics = {
                clientCalled = true
                PostMetrics(ChannelType.FACEBOOK, it, 10, 1, 1, 100, 1_000L)
            },
            onFollowers = {
                clientCalled = true
                500
            },
        )
        val repo = RoomAnalyticsDashboardRepository(
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            metricsDao = db.metricsDao(),
            followerHistoryStore = followerStore,
            clients = setOf(fbClient),
            connectedChannels = { connectedFlow },
            isDemoModeEnabled = { true },
        )

        val outcome = repo.refresh()
        assertEquals(DashboardRefreshOutcome(), outcome)
        assertTrue(!clientCalled)
    }

    private class InMemoryFollowerHistoryStore : FollowerHistoryStore {
        private val state = MutableStateFlow<Map<ChannelType, List<FollowerPoint>>>(emptyMap())

        override fun observeAll(): Flow<Map<ChannelType, List<FollowerPoint>>> = state

        override suspend fun record(channel: ChannelType, followers: Int, capturedAtMillis: Long): Boolean {
            if (followers < 0) return false
            val existing = state.value[channel].orEmpty()
            val latest = existing.maxByOrNull { it.capturedAtMillis }
            if (latest != null && latest.followers == followers && capturedAtMillis - latest.capturedAtMillis < 86_400_000L) {
                return false
            }
            state.value = state.value + (channel to (existing + FollowerPoint(channel, followers, capturedAtMillis)))
            return true
        }

        override suspend fun clearChannel(channel: ChannelType) {
            state.value = state.value - channel
        }
    }

    private class StubClient(
        override val type: ChannelType,
        private val onMetrics: suspend (String) -> PostMetrics,
        private val onFollowers: suspend () -> Int,
    ) : SocialChannelClient {
        override suspend fun publish(draft: Draft, idempotencyKey: String): PublishResult = error("unused")
        override suspend fun fetchComments(remotePostId: String): List<Comment> = emptyList()
        override suspend fun reply(commentId: String, text: String) = Unit
        override suspend fun fetchMetrics(remotePostId: String): PostMetrics = onMetrics(remotePostId)
        override suspend fun fetchFollowerCount(): Int = onFollowers()
    }
}
