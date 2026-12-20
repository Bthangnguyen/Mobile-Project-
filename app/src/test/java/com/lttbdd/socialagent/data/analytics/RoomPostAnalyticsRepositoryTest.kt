package com.lttbdd.socialagent.data.analytics

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.database.entity.PostTopicEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Issue #67: đọc bài có số liệu từ Room cho khu vực Phân tích. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RoomPostAnalyticsRepositoryTest {

    private lateinit var db: AppDatabase
    private var scheduled = 0

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun repository(schedule: () -> Unit = { scheduled++ }) = RoomPostAnalyticsRepository(
        postDao = db.postDao(),
        draftDao = db.draftDao(),
        metricsDao = db.metricsDao(),
        topicDao = db.postTopicDao(),
        scheduleTopicLabeling = schedule,
    )

    @Test
    fun `joins real published posts with latest metrics, draft format and topic`() = runTest {
        db.draftDao().upsert(
            DraftEntity("d1", "t1", ChannelType.FACEBOOK, "  Xin chào 👋  ", "content://img", null, true, 1),
        )
        db.postDao().insertIfAbsent(post("p1", "d1", "r1", updatedAt = 5_000))
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "r1", 1, 1, 1, 10, 6_000))
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "r1", 9, 2, 1, 100, 7_000))
        db.postTopicDao().insertIfAbsent(PostTopicEntity(ChannelType.FACEBOOK, "r1", "Chào hỏi", 8_000))

        val posts = repository().observePosts().first()

        val only = posts.single()
        assertEquals("r1", only.remotePostId)
        assertEquals(5_000L, only.publishedAtMillis)
        // "Xin chào 👋" = 10 ký tự người đọc thấy (emoji tính là 1).
        assertEquals(10, only.textLength)
        assertEquals(true, only.hasImage)
        assertEquals("Chào hỏi", only.topic)
        assertEquals(9, only.metrics.likes)
        assertEquals(100, only.metrics.impressions)
    }

    @Test
    fun `demo posts, unpublished posts and posts without metrics are excluded`() = runTest {
        db.draftDao().upsert(DraftEntity("d1", "t1", ChannelType.FACEBOOK, "Bài", null, null, true, 1))
        db.postDao().insertIfAbsent(post("demo", "d1", "r-demo", key = "${DEMO_PUBLISH_KEY_PREFIX}1"))
        db.postDao().insertIfAbsent(post("queued", "d1", null, status = PostStatus.QUEUED, key = "v1:q"))
        db.postDao().insertIfAbsent(post("no-metrics", "d1", "r-nm", key = "v1:nm"))
        db.postDao().insertIfAbsent(post("real", "d1", "r-real", key = "v1:real"))
        listOf("r-demo", "r-real").forEach {
            db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, it, 1, 0, 0, 10, 2_000))
        }

        val posts = repository().observePosts().first()

        assertEquals(listOf("r-real"), posts.map { it.remotePostId })
    }

    @Test
    fun `post whose draft was deleted keeps metrics but has unknown format`() = runTest {
        db.postDao().insertIfAbsent(post("p1", null, "r1"))
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.LINKEDIN, "r1", 1, 0, 0, null, 2_000))
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "r1", 3, 0, 0, null, 2_000))

        val only = repository().observePosts().first().single()

        assertNull(only.textLength)
        assertNull(only.hasImage)
        assertNull(only.topic)
        assertEquals(3, only.metrics.likes)
    }

    @Test
    fun `invalid negative metrics are ignored`() = runTest {
        db.postDao().insertIfAbsent(post("p1", null, "r1"))
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "r1", -1, 0, 0, 10, 2_000))

        assertTrue(repository().observePosts().first().isEmpty())
    }

    @Test
    fun `duplicate records of the same remote post are counted once`() = runTest {
        db.postDao().insertIfAbsent(post("p1", null, "r1", key = "v1:a", updatedAt = 3_000))
        db.postDao().insertIfAbsent(post("p2", null, "r1", key = "v1:b", updatedAt = 4_000))
        db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, "r1", 1, 0, 0, 10, 5_000))

        val posts = repository().observePosts().first()

        assertEquals(1, posts.size)
        assertEquals(4_000L, posts.single().publishedAtMillis)
    }

    @Test
    fun `requesting topic labeling schedules work and swallows scheduling errors`() {
        repository().requestTopicLabeling()
        assertEquals(1, scheduled)

        repository { throw IllegalStateException("WorkManager chưa sẵn sàng") }.requestTopicLabeling()
    }

    @Test
    fun `visible length counts emoji as one character and ignores surrounding spaces`() {
        assertEquals(3, RoomPostAnalyticsRepository.visibleLength("  a😀b \n"))
    }

    private fun post(
        id: String,
        draftId: String?,
        remoteId: String?,
        key: String = "v1:$id",
        status: PostStatus = PostStatus.PUBLISHED,
        updatedAt: Long = 1_000,
    ) = PostEntity(id, draftId, ChannelType.FACEBOOK, status, key, remoteId, null, null, 1, 500, updatedAt)
}
