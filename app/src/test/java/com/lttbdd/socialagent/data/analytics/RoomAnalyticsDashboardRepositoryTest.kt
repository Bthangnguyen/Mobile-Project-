package com.lttbdd.socialagent.data.analytics

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
    private val connectedFlow = MutableStateFlow(setOf(ChannelType.FACEBOOK, ChannelType.LINKEDIN))

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (db.isOpen) db.close()
    }

    @Test
    fun `observeDashboard reads real published posts and Room follower snapshots while excluding demo posts`() = runTest {
        db.draftDao().upsert(DraftEntity("d-fb", "t1", ChannelType.FACEBOOK, "  Bài Facebook   thật  ", null, null, true, 1_000L))
        db.draftDao().upsert(DraftEntity("d-demo", "t2", ChannelType.FACEBOOK, "Bài Demo", null, null, true, 1_000L))
        db.postDao().insertIfAbsent(
            PostEntity("p-fb", "d-fb", ChannelType.FACEBOOK, PostStatus.PUBLISHED, "v1:key-fb", "123_1", null, null, 0, 1_000L, 2_000L),
        )
        db.postDao().insertIfAbsent(
            PostEntity("p-demo", "d-demo", ChannelType.FACEBOOK, PostStatus.PUBLISHED, "${DEMO_PUBLISH_KEY_PREFIX}1", "demo-1", null, null, 0, 1_000L, 2_000L),
        )
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "123_1", 10, 2, 1, 300, 2_500L))
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "123_1", 20, 4, 2, 500, 3_000L))
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "demo-1", 999, 99, 99, 1_000, 3_000L))
        db.metricsDao().insertFollowers(FollowerSnapshotEntity(channel = ChannelType.FACEBOOK, followers = 1_400, capturedAtMillis = 2_000L))
        db.metricsDao().insertFollowers(FollowerSnapshotEntity(channel = ChannelType.FACEBOOK, followers = 1_500, capturedAtMillis = 3_000L))

        val repo = RoomAnalyticsDashboardRepository(
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            metricsDao = db.metricsDao(),
            connectedChannels = { connectedFlow },
            syncTrigger = {},
        )

        val snapshot = repo.observeDashboard().first()
        assertEquals(1, snapshot.trackedPosts.size)
        val tracked = snapshot.trackedPosts.single()
        assertEquals("123_1", tracked.remotePostId)
        assertEquals("Bài Facebook thật", tracked.excerpt)
        assertEquals(20, tracked.latestMetrics.likes)
        assertEquals(listOf(10, 20), tracked.history.map { it.likes })
        assertEquals(1, snapshot.publishedPostCountByChannel[ChannelType.FACEBOOK])
        assertEquals(listOf(1_400, 1_500), snapshot.followerHistory[ChannelType.FACEBOOK]?.map { it.followers })
    }

    @Test
    fun `observeDashboard reflects channel disconnect cleanup when Room follower and post snapshots are deleted`() = runTest {
        db.postDao().insertIfAbsent(
            PostEntity("p-fb", null, ChannelType.FACEBOOK, PostStatus.PUBLISHED, "v1:key-fb", "123_1", null, null, 0, 1_000L, 2_000L),
        )
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "123_1", 20, 4, 2, 500, 3_000L))
        db.metricsDao().insertFollowers(FollowerSnapshotEntity(channel = ChannelType.FACEBOOK, followers = 1_500, capturedAtMillis = 3_000L))
        db.metricsDao().insertFollowers(FollowerSnapshotEntity(channel = ChannelType.LINKEDIN, followers = 800, capturedAtMillis = 3_000L))

        val repo = RoomAnalyticsDashboardRepository(
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            metricsDao = db.metricsDao(),
            connectedChannels = { connectedFlow },
            syncTrigger = {},
        )

        assertEquals(1_500, repo.observeDashboard().first().followerHistory[ChannelType.FACEBOOK]?.single()?.followers)

        // Mô phỏng LocalChannelDataCleanup dọn Room khi ngắt kết nối Facebook.
        db.metricsDao().deleteFollowersByChannel(ChannelType.FACEBOOK)
        db.metricsDao().deleteByChannel(ChannelType.FACEBOOK)

        val afterCleanup = repo.observeDashboard().first()
        assertTrue(afterCleanup.followerHistory[ChannelType.FACEBOOK].isNullOrEmpty())
        assertEquals(800, afterCleanup.followerHistory[ChannelType.LINKEDIN]?.single()?.followers)
        assertTrue(afterCleanup.trackedPosts.isEmpty())
    }

    @Test
    fun `refresh delegates to sync trigger when at least one channel is connected`() = runTest {
        var syncCalls = 0
        val repo = RoomAnalyticsDashboardRepository(
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            metricsDao = db.metricsDao(),
            connectedChannels = { connectedFlow },
            syncTrigger = { syncCalls++ },
        )

        val outcome = repo.refresh()
        assertEquals(DashboardRefreshOutcome.SYNC_QUEUED, outcome)
        assertEquals(1, syncCalls)
    }

    @Test
    fun `refresh does not trigger sync when no channels are connected even if published posts exist`() = runTest {
        db.postDao().insertIfAbsent(
            PostEntity("p-fb", null, ChannelType.FACEBOOK, PostStatus.PUBLISHED, "v1:key-fb", "123_1", null, null, 0, 1_000L, 2_000L),
        )
        connectedFlow.value = emptySet()
        var syncCalls = 0
        val repo = RoomAnalyticsDashboardRepository(
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            metricsDao = db.metricsDao(),
            connectedChannels = { connectedFlow },
            syncTrigger = { syncCalls++ },
        )

        val outcome = repo.refresh()
        assertEquals(DashboardRefreshOutcome.NO_CONNECTED_CHANNELS, outcome)
        assertEquals(0, syncCalls)
    }

    @Test
    fun `refresh returns FAILED and does not trigger sync when reading connected channels fails`() = runTest {
        db.postDao().insertIfAbsent(
            PostEntity("p-fb", null, ChannelType.FACEBOOK, PostStatus.PUBLISHED, "v1:key-fb", "123_1", null, null, 0, 1_000L, 2_000L),
        )
        var syncCalls = 0
        val repo = RoomAnalyticsDashboardRepository(
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            metricsDao = db.metricsDao(),
            connectedChannels = DashboardConnectedChannels {
                flow { throw IOException("Keystore unavailable") }
            },
            syncTrigger = { syncCalls++ },
        )

        val outcome = repo.refresh()
        assertEquals(DashboardRefreshOutcome.FAILED, outcome)
        assertEquals(0, syncCalls)
    }

    @Test
    fun `refresh does not trigger sync when demo mode is enabled`() = runTest {
        var syncCalls = 0
        val repo = RoomAnalyticsDashboardRepository(
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            metricsDao = db.metricsDao(),
            connectedChannels = { connectedFlow },
            syncTrigger = { syncCalls++ },
            isDemoModeEnabled = { true },
        )

        val outcome = repo.refresh()
        assertEquals(DashboardRefreshOutcome.DEMO_MODE, outcome)
        assertEquals(0, syncCalls)
    }

    @Test
    fun `refresh returns FAILED when sync trigger throws`() = runTest {
        val repo = RoomAnalyticsDashboardRepository(
            postDao = db.postDao(),
            draftDao = db.draftDao(),
            metricsDao = db.metricsDao(),
            connectedChannels = { connectedFlow },
            syncTrigger = { throw IllegalStateException("WorkManager unavailable") },
        )

        val outcome = repo.refresh()
        assertEquals(DashboardRefreshOutcome.FAILED, outcome)
    }
}
