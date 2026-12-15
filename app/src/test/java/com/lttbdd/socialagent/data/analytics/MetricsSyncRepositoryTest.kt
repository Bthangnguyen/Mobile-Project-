package com.lttbdd.socialagent.data.analytics

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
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
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Chạy trên Room in-memory (Robolectric) để kiểm cả các câu SQL mới của [com.lttbdd.socialagent.core.database.dao.MetricsDao]. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MetricsSyncRepositoryTest {
    private lateinit var db: AppDatabase
    private var now = DAY * 400
    private val facebook = ScriptedClient(ChannelType.FACEBOOK)
    private val linkedIn = ScriptedClient(ChannelType.LINKEDIN)
    private var connected = setOf(ChannelType.FACEBOOK, ChannelType.LINKEDIN)
    private lateinit var repository: MetricsSyncRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repository = MetricsSyncRepository(
            posts = db.postDao(),
            metrics = db.metricsDao(),
            clients = setOf(facebook, linkedIn),
            connectedChannels = { connected },
            now = { now },
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `stores a snapshot for every published post and the follower count of each connected channel`() = runTest {
        publish("p1", ChannelType.FACEBOOK, "fb_1")
        publish("p2", ChannelType.LINKEDIN, "urn:li:share:2")

        val result = repository.sync()

        assertEquals(2, result.postSnapshotsStored)
        assertEquals(2, result.followerSnapshotsStored)
        assertEquals(listOf(10), history(ChannelType.FACEBOOK, "fb_1").map { it.likes })
        assertEquals(now, history(ChannelType.FACEBOOK, "fb_1").single().capturedAtMillis)
        assertEquals(listOf(500), db.metricsDao().observeFollowerHistory(ChannelType.LINKEDIN).first().map { it.followers })
    }

    @Test
    fun `skips demo posts, unpublished posts, posts without remote id and posts older than the window`() = runTest {
        publish("demo", ChannelType.FACEBOOK, "fb_demo", key = "${DEMO_PUBLISH_KEY_PREFIX}abc")
        publish("queued", ChannelType.FACEBOOK, "fb_q", status = PostStatus.QUEUED)
        publish("noid", ChannelType.FACEBOOK, null)
        publish("old", ChannelType.FACEBOOK, "fb_old", createdAt = now - MetricsSyncRepository.POST_WINDOW_MILLIS - 1)

        val result = repository.sync()

        assertEquals(0, result.postSnapshotsStored)
        assertTrue("Không gọi API cho bài bị bỏ qua", facebook.metricCalls.isEmpty())
    }

    @Test
    fun `unchanged numbers are not stored again within a day but are refreshed after a day`() = runTest {
        publish("p1", ChannelType.FACEBOOK, "fb_1")
        repository.sync()

        now += TimeUnit.HOURS.toMillis(6)
        assertEquals(0, repository.sync().postSnapshotsStored)

        now += MetricsSyncRepository.MIN_INTERVAL_MILLIS
        assertEquals(1, repository.sync().postSnapshotsStored)
        assertEquals(2, history(ChannelType.FACEBOOK, "fb_1").size)
    }

    @Test
    fun `changed numbers are stored right away`() = runTest {
        publish("p1", ChannelType.FACEBOOK, "fb_1")
        repository.sync()

        facebook.likes = 25
        now += TimeUnit.HOURS.toMillis(6)
        repository.sync()

        assertEquals(listOf(10, 25), history(ChannelType.FACEBOOK, "fb_1").map { it.likes })
    }

    @Test
    fun `a channel that does not support metrics yet stores nothing and never fake numbers`() = runTest {
        publish("p1", ChannelType.FACEBOOK, "fb_1")
        publish("p2", ChannelType.FACEBOOK, "fb_2")
        publish("p3", ChannelType.LINKEDIN, "urn:li:share:3")
        facebook.unsupported = true

        val result = repository.sync()

        assertEquals(setOf(ChannelType.FACEBOOK), result.unsupportedChannels)
        assertEquals("Dừng cả kênh sau lần báo chưa hỗ trợ đầu tiên", 1, facebook.metricCalls.size)
        assertTrue(history(ChannelType.FACEBOOK, "fb_1").isEmpty())
        assertTrue(db.metricsDao().observeFollowerHistory(ChannelType.FACEBOOK).first().isEmpty())
        assertEquals("Kênh khác vẫn được lưu", 1, history(ChannelType.LINKEDIN, "urn:li:share:3").size)
    }

    @Test
    fun `a failing post does not block the others and a channel stops after repeated failures`() = runTest {
        (1..6).forEach { publish("p$it", ChannelType.FACEBOOK, "fb_$it", createdAt = now - 100 + it) }
        publish("li", ChannelType.LINKEDIN, "urn:li:share:9")
        facebook.failing = setOf("fb_1", "fb_2", "fb_3", "fb_4")

        val result = repository.sync()

        assertEquals(
            "Dừng sau ${MetricsSyncRepository.MAX_CONSECUTIVE_FAILURES} lỗi liên tiếp",
            MetricsSyncRepository.MAX_CONSECUTIVE_FAILURES,
            facebook.metricCalls.size,
        )
        assertEquals(1, history(ChannelType.LINKEDIN, "urn:li:share:9").size)
        assertFalse("Có lưu được dữ liệu nên không cần thử lại", result.shouldRetry)
    }

    @Test
    fun `a failure followed by a success resets the failure count`() = runTest {
        (1..5).forEach { publish("p$it", ChannelType.FACEBOOK, "fb_$it", createdAt = now - 100 + it) }
        facebook.failing = setOf("fb_1", "fb_2", "fb_4", "fb_5")

        repository.sync()

        assertEquals(5, facebook.metricCalls.size)
        assertEquals(1, history(ChannelType.FACEBOOK, "fb_3").size)
    }

    @Test
    fun `retries only when every failure was a network error and nothing was stored`() = runTest {
        publish("p1", ChannelType.FACEBOOK, "fb_1")
        connected = emptySet()
        facebook.networkDown = true

        assertTrue(repository.sync().shouldRetry)

        facebook.networkDown = false
        facebook.failing = setOf("fb_1")
        assertFalse("Lỗi không phải mạng thì thử lại cũng vô ích", repository.sync().shouldRetry)
    }

    @Test
    fun `invalid numbers or a reply for another post are rejected`() = runTest {
        publish("p1", ChannelType.FACEBOOK, "fb_1")
        publish("p2", ChannelType.FACEBOOK, "fb_2")
        facebook.override = mapOf(
            "fb_1" to metrics(ChannelType.FACEBOOK, "fb_1", likes = -1),
            "fb_2" to metrics(ChannelType.FACEBOOK, "fb_other", likes = 3),
        )

        assertEquals(0, repository.sync().postSnapshotsStored)
    }

    @Test
    fun `old snapshots are pruned but the latest of each post and channel is kept`() = runTest {
        val dao = db.metricsDao()
        val old = now - MetricsSyncRepository.RETENTION_MILLIS - DAY
        dao.insert(snapshot("fb_old", likes = 1, at = old - DAY))
        dao.insert(snapshot("fb_old", likes = 2, at = old))
        dao.insert(snapshot("fb_mix", likes = 1, at = old))
        dao.insert(snapshot("fb_mix", likes = 5, at = now - DAY))
        dao.insertFollowers(FollowerSnapshotEntity(channel = ChannelType.LINKEDIN, followers = 7, capturedAtMillis = old - DAY))
        dao.insertFollowers(FollowerSnapshotEntity(channel = ChannelType.LINKEDIN, followers = 8, capturedAtMillis = old))
        connected = emptySet()

        repository.sync()

        assertEquals("Bài cũ vẫn giữ bản mới nhất", listOf(2), history(ChannelType.FACEBOOK, "fb_old").map { it.likes })
        assertEquals(listOf(5), history(ChannelType.FACEBOOK, "fb_mix").map { it.likes })
        assertEquals(listOf(8), dao.observeFollowerHistory(ChannelType.LINKEDIN).first().map { it.followers })
    }

    @Test
    fun `latest per post returns one row for each post`() = runTest {
        val dao = db.metricsDao()
        dao.insert(snapshot("fb_1", likes = 1, at = 10))
        dao.insert(snapshot("fb_1", likes = 4, at = 20))
        dao.insert(snapshot("fb_2", likes = 9, at = 15))

        val latest = dao.observeLatestPerPost().first()

        assertEquals(mapOf("fb_1" to 4, "fb_2" to 9), latest.associate { it.remotePostId to it.likes })
        assertEquals(listOf(10L, 15L), dao.observeBetween(0, 20).first().map { it.capturedAtMillis })
    }

    @Test
    fun `disconnected channels get no follower snapshot`() = runTest {
        connected = setOf(ChannelType.LINKEDIN)

        repository.sync()

        assertTrue(facebook.followerCalls == 0)
        assertEquals(1, linkedIn.followerCalls)
    }

    private suspend fun history(channel: ChannelType, remotePostId: String) =
        db.metricsDao().observeHistory(channel, remotePostId).first()

    private suspend fun publish(
        id: String,
        channel: ChannelType,
        remotePostId: String?,
        status: PostStatus = PostStatus.PUBLISHED,
        key: String = "v1:$id",
        createdAt: Long = now - DAY,
    ) {
        db.postDao().insertIfAbsent(
            PostEntity(
                id = id,
                draftId = null,
                channel = channel,
                status = status,
                idempotencyKey = key,
                remotePostId = remotePostId,
                url = null,
                errorMessage = null,
                attemptCount = 1,
                createdAtMillis = createdAt,
                updatedAtMillis = createdAt,
            ),
        )
    }

    private fun snapshot(remotePostId: String, likes: Int, at: Long) = MetricsSnapshotEntity(
        channel = ChannelType.FACEBOOK,
        remotePostId = remotePostId,
        likes = likes,
        comments = 0,
        shares = 0,
        impressions = null,
        capturedAtMillis = at,
    )

    private class ScriptedClient(override val type: ChannelType) : SocialChannelClient {
        val metricCalls = mutableListOf<String>()
        var followerCalls = 0
        var likes = 10
        var unsupported = false
        var networkDown = false
        var failing: Set<String> = emptySet()
        var override: Map<String, PostMetrics> = emptyMap()

        override suspend fun fetchMetrics(remotePostId: String): PostMetrics {
            metricCalls += remotePostId
            if (unsupported) throw UnsupportedOperationException("not yet")
            if (networkDown) throw IOException("offline")
            if (remotePostId in failing) throw IllegalStateException("api error")
            return override[remotePostId] ?: metrics(type, remotePostId, likes)
        }

        override suspend fun fetchFollowerCount(): Int {
            followerCalls++
            if (unsupported) throw UnsupportedOperationException("not yet")
            if (networkDown) throw IOException("offline")
            return if (type == ChannelType.LINKEDIN) 500 else 1_000
        }

        override suspend fun publish(draft: Draft, idempotencyKey: String): PublishResult = error("not used")

        override suspend fun fetchComments(remotePostId: String): List<Comment> = error("not used")

        override suspend fun reply(commentId: String, text: String) = error("not used")
    }

    private companion object {
        val DAY = TimeUnit.DAYS.toMillis(1)

        fun metrics(channel: ChannelType, remotePostId: String, likes: Int) = PostMetrics(
            channel = channel,
            remotePostId = remotePostId,
            likes = likes,
            comments = 2,
            shares = 1,
            impressions = 100,
            capturedAtMillis = 0,
        )
    }
}
