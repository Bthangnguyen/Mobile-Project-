package com.lttbdd.socialagent.data.suggestion

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.repository.LocalChannelDataCleanup
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

/**
 * Ngắt kết nối kênh rồi mở lại hộp Gợi ý topic (#61): Room, `LocalChannelDataCleanup` và cache DataStore đều thật.
 * Cache trên đĩa không còn gợi ý dựa trên bài của kênh vừa ngắt kết nối.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TopicSuggestionChannelCleanupTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var db: AppDatabase
    private lateinit var cache: DataStoreTopicSuggestionCache
    private lateinit var repository: DefaultTopicSuggestionRepository

    private val facebook = suggestion("Facebook", SuggestionSource.OwnPost(ChannelType.FACEBOOK, "r-fb", "Bài FB", URL))
    private val linkedIn = suggestion("LinkedIn", SuggestionSource.OwnPost(ChannelType.LINKEDIN, "r-li", "Bài LI", URL))
    private val trend = suggestion("Xu hướng", SuggestionSource.Trend("Trend", "Google Trends (VN)", URL))

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        cache = DataStoreTopicSuggestionCache(
            PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { context.preferencesDataStoreFile("topic_cleanup_${UUID.randomUUID()}") },
            ),
        )
        repository = DefaultTopicSuggestionRepository(
            topPosts = RoomTopPostsSource(db.postDao(), db.draftDao(), db.metricsDao()),
            trends = object : TrendSource {
                override suspend fun fetch(language: ContentLanguage) = error("Không dùng trong test")
            },
            suggester = object : TopicSuggester {
                override suspend fun suggest(language: ContentLanguage, posts: List<TopPost>, trends: List<TrendItem>) =
                    error("Không dùng trong test")
            },
            cache = cache,
            isOnline = { false },
        )
    }

    @After
    fun tearDown() {
        db.close()
        scope.cancel()
    }

    @Test
    fun `after disconnecting a channel the cache no longer holds its posts`() = runBlocking {
        insertPublished(ChannelType.FACEBOOK, "r-fb")
        insertPublished(ChannelType.LINKEDIN, "r-li")
        cache.save(TopicSuggestionSet(listOf(facebook, linkedIn, trend), 1L, ContentLanguage.VI))

        LocalChannelDataCleanup(db).clear(ChannelType.FACEBOOK, "disconnect-facebook")
        val shown = repository.cached()

        assertEquals(listOf(linkedIn, trend), shown?.suggestions)
        val stored = cache.load()!!
        assertEquals(listOf(linkedIn, trend), stored.suggestions)
        assertTrue(stored.suggestions.none { (it.source as? SuggestionSource.OwnPost)?.channel == ChannelType.FACEBOOK })
    }

    @Test
    fun `disconnecting the only channel behind the cache clears it`() = runBlocking {
        insertPublished(ChannelType.FACEBOOK, "r-fb")
        cache.save(TopicSuggestionSet(listOf(facebook), 1L, ContentLanguage.VI))

        LocalChannelDataCleanup(db).clear(ChannelType.FACEBOOK, "disconnect-facebook")

        assertNull(repository.cached())
        assertNull(cache.load())
    }

    private suspend fun insertPublished(channel: ChannelType, remoteId: String) {
        db.draftDao().upsert(
            DraftEntity(
                id = "d-$remoteId",
                topicId = "t-$remoteId",
                channel = channel,
                text = "text $remoteId",
                imageUri = null,
                imageAltText = null,
                approved = true,
                updatedAtMillis = 1L,
            ),
        )
        db.postDao().insertIfAbsent(
            PostEntity(
                id = "p-$remoteId",
                draftId = "d-$remoteId",
                channel = channel,
                status = PostStatus.PUBLISHED,
                idempotencyKey = "v1:$remoteId",
                remotePostId = remoteId,
                url = URL,
                errorMessage = null,
                attemptCount = 1,
                createdAtMillis = 1L,
                updatedAtMillis = 3L,
                attemptStartedAtMillis = 2L,
            ),
        )
    }

    private fun suggestion(topic: String, source: SuggestionSource) = TopicSuggestion(topic, "Lý do", source)

    private companion object {
        const val URL = "https://example.com/post"
    }
}
