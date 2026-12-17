package com.lttbdd.socialagent.data.suggestion

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Chọn bài hiệu quả nhất từ Room cho gợi ý topic (#61). */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RoomTopPostsSourceTest {

    private lateinit var db: AppDatabase
    private lateinit var source: RoomTopPostsSource
    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        source = RoomTopPostsSource(db.postDao(), db.draftDao(), db.metricsDao(), now = { now })
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `posts with impressions rank by engagement rate before posts without impressions`() = runBlocking {
        // Tổng tương tác lớn nhất nhưng không có lượt hiển thị: xếp sau mọi bài có tỉ lệ.
        insertPost("no-impressions", likes = 500, impressions = null)
        insertPost("rate-5", likes = 50, impressions = 1_000)
        insertPost("rate-10", likes = 10, impressions = 100)
        insertPost("small-no-impressions", likes = 3, impressions = null)

        val posts = source.topPosts()

        assertEquals(
            listOf("text rate-10", "text rate-5", "text no-impressions", "text small-no-impressions"),
            posts.map { it.excerpt },
        )
        assertEquals(listOf("p1", "p2", "p3", "p4"), posts.map { it.id })
        assertEquals(10.0, posts[0].engagementRatePercent!!, 0.001)
        assertNull(posts[2].engagementRatePercent)
    }

    @Test
    fun `without impressions posts rank by total likes comments and shares`() = runBlocking {
        insertPost("a", likes = 5, comments = 5, shares = 5, impressions = null)
        insertPost("b", likes = 1, comments = 30, shares = 0, impressions = null)
        insertPost("c", likes = 0, comments = 0, shares = 2, impressions = 0)

        assertEquals(listOf("text b", "text a", "text c"), source.topPosts().map { it.excerpt })
    }

    @Test
    fun `keeps at most five posts`() = runBlocking {
        repeat(7) { insertPost("post-$it", likes = it, impressions = null) }

        assertEquals(RoomTopPostsSource.MAX_POSTS, source.topPosts().size)
    }

    @Test
    fun `skips demo posts, posts older than 90 days and unpublished posts`() = runBlocking {
        insertPost("demo", likes = 999, key = "${DEMO_PUBLISH_KEY_PREFIX}demo")
        insertPost("old", likes = 999, publishedAt = now - 91 * day)
        insertPost("queued", likes = 999, status = PostStatus.QUEUED)
        insertPost("edge", likes = 1, publishedAt = now - 90 * day)
        insertPost("recent", likes = 2)

        assertEquals(listOf("text recent", "text edge"), source.topPosts().map { it.excerpt })
    }

    @Test
    fun `skips posts without metrics, with negative metrics or without draft text`() = runBlocking {
        insertPost("no-metrics", likes = 10, withMetrics = false)
        insertPost("negative", likes = -1)
        insertPost("no-draft", likes = 10, withDraft = false)
        insertPost("blank-draft", likes = 10, text = "   ")
        insertPost("ok", likes = 1)

        assertEquals(listOf("text ok"), source.topPosts().map { it.excerpt })
    }

    @Test
    fun `uses latest metrics snapshot and keeps post url`() = runBlocking {
        insertPost("a", likes = 1, impressions = null, url = "https://facebook.com/a")
        db.metricsDao().insert(metrics("a", likes = 40, impressions = null, at = now - 1_000))
        insertPost("b", likes = 20, impressions = null, url = "intent://not-allowed")

        val posts = source.topPosts()

        assertEquals(listOf("text a", "text b"), posts.map { it.excerpt })
        assertEquals(40, posts[0].likes)
        assertEquals("https://facebook.com/a", posts[0].url)
        assertNull(posts[1].url)
    }

    @Test
    fun `no published posts gives empty list`() = runBlocking {
        assertTrue(source.topPosts().isEmpty())
    }

    private suspend fun insertPost(
        name: String,
        likes: Int,
        comments: Int = 0,
        shares: Int = 0,
        impressions: Int? = null,
        publishedAt: Long = now - day,
        status: PostStatus = PostStatus.PUBLISHED,
        key: String = "v1:$name",
        url: String? = null,
        text: String = "text $name",
        withDraft: Boolean = true,
        withMetrics: Boolean = true,
        channel: ChannelType = ChannelType.FACEBOOK,
    ) {
        if (withDraft) {
            db.draftDao().upsert(
                DraftEntity(
                    id = "d-$name",
                    topicId = "t-$name",
                    channel = channel,
                    text = text,
                    imageUri = null,
                    imageAltText = null,
                    approved = true,
                    updatedAtMillis = publishedAt - 1_000,
                ),
            )
        }
        db.postDao().insertIfAbsent(
            PostEntity(
                id = "p-$name",
                draftId = if (withDraft) "d-$name" else null,
                channel = channel,
                status = status,
                idempotencyKey = key,
                remotePostId = "r-$name",
                url = url,
                errorMessage = null,
                attemptCount = 1,
                createdAtMillis = publishedAt - 500,
                updatedAtMillis = publishedAt,
            ),
        )
        if (withMetrics) {
            db.metricsDao().insert(metrics(name, likes, comments, shares, impressions, at = now - 10_000))
        }
    }

    private fun metrics(
        name: String,
        likes: Int,
        comments: Int = 0,
        shares: Int = 0,
        impressions: Int? = null,
        at: Long,
    ) = MetricsSnapshotEntity(
        channel = ChannelType.FACEBOOK,
        remotePostId = "r-$name",
        likes = likes,
        comments = comments,
        shares = shares,
        impressions = impressions,
        capturedAtMillis = at,
    )
}
