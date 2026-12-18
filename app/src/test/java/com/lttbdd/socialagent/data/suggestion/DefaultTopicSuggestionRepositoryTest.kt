package com.lttbdd.socialagent.data.suggestion

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Điều phối nguồn, AI và cache của gợi ý topic (#61). Mọi phụ thuộc đều giả. */
class DefaultTopicSuggestionRepositoryTest {

    private val post = TopPost("p1", ChannelType.FACEBOOK, "fb_1", "Bài hay", "https://fb.com/1", 1, 0, 0, null)
    private val trend = TrendItem("t1", "Xu hướng", null, "https://news.example.com/1", "Src")
    private val suggestion = TopicSuggestion(
        "Topic",
        "Lý do",
        SuggestionSource.Trend("Xu hướng", "Src", "https://news.example.com/1"),
    )

    private val facebookPost = ownPost("Từ Facebook", ChannelType.FACEBOOK, "fb_1")
    private val linkedInPost = ownPost("Từ LinkedIn", ChannelType.LINKEDIN, "urn:li:share:2")

    private val posts = FakeTopPosts(listOf(post))
    private val trends = FakeTrends(listOf(trend))
    private val suggester = FakeSuggester(listOf(suggestion))
    private val cache = FakeCache()
    private var online = true

    private val repository = DefaultTopicSuggestionRepository(
        topPosts = posts,
        trends = trends,
        suggester = suggester,
        cache = cache,
        isOnline = { online },
        now = { 42L },
    )

    @Test
    fun `uses both sources, calls the ai once and saves the result`() = runBlocking {
        val set = repository.generate(ContentLanguage.EN)

        assertEquals(1, suggester.calls.size)
        assertEquals(listOf(post), suggester.calls.single().posts)
        assertEquals(listOf(trend), suggester.calls.single().trends)
        assertEquals(listOf(ContentLanguage.EN), trends.languages)
        assertEquals(TopicSuggestionSet(listOf(suggestion), 42L, ContentLanguage.EN, emptySet()), set)
        assertSame(set, cache.saved)
    }

    @Test
    fun `trend failure still suggests from own posts and marks trends missing`() = runBlocking {
        trends.error = TrendFetchException(TrendFetchFailure.HTTP)

        val set = repository.generate(ContentLanguage.VI)

        assertEquals(setOf(MissingSource.TRENDS), set.missingSources)
        assertTrue(suggester.calls.single().trends.isEmpty())
    }

    @Test
    fun `no post metrics still suggests from trends and marks own posts missing`() = runBlocking {
        posts.result = emptyList()

        val set = repository.generate(ContentLanguage.VI)

        assertEquals(setOf(MissingSource.OWN_POSTS), set.missingSources)
        assertEquals(1, suggester.calls.size)
    }

    @Test
    fun `no sources at all does not call the ai`() = runBlocking {
        posts.error = IllegalStateException("db")
        trends.result = emptyList()

        assertFailure(SuggestionFailure.NO_SOURCES)
        assertTrue(suggester.calls.isEmpty())
        assertNull(cache.saved)
    }

    @Test
    fun `offline fails fast and keeps the cached set`() = runBlocking {
        val old = TopicSuggestionSet(listOf(suggestion), 1L, ContentLanguage.VI)
        cache.saved = old
        online = false

        assertFailure(SuggestionFailure.NO_NETWORK)
        assertTrue(suggester.calls.isEmpty())
        assertTrue(trends.languages.isEmpty())
        assertSame(old, cache.saved)
        assertSame(old, repository.cached())
    }

    @Test
    fun `llm errors are mapped and do not touch the cache`() = runBlocking {
        val expected = mapOf(
            LlmFailure.MISSING_CONFIGURATION to SuggestionFailure.AI_NOT_CONFIGURED,
            LlmFailure.MISSING_API_KEY to SuggestionFailure.AI_MISSING_KEY,
            LlmFailure.AUTHENTICATION to SuggestionFailure.AI_AUTH,
            LlmFailure.BUDGET_DAILY_EXCEEDED to SuggestionFailure.AI_BUDGET,
            LlmFailure.BUDGET_UNAVAILABLE to SuggestionFailure.AI_BUDGET,
            LlmFailure.RATE_LIMIT to SuggestionFailure.AI_RATE_LIMIT,
            LlmFailure.NETWORK to SuggestionFailure.AI_NETWORK,
            LlmFailure.TIMEOUT to SuggestionFailure.AI_NETWORK,
            LlmFailure.CONTENT_BLOCKED to SuggestionFailure.AI_BLOCKED,
            LlmFailure.SERVER to SuggestionFailure.AI_PROVIDER,
            LlmFailure.EMPTY_RESPONSE to SuggestionFailure.INVALID_RESPONSE,
            LlmFailure.UNCLASSIFIED to SuggestionFailure.UNKNOWN,
        )
        for ((llmFailure, suggestionFailure) in expected) {
            suggester.error = LlmException(llmFailure)
            assertFailure(suggestionFailure)
        }
        assertNull(cache.saved)
    }

    @Test
    fun `invalid ai json is reported as invalid response`() = runBlocking {
        suggester.error = SuggestionException(SuggestionFailure.INVALID_RESPONSE)

        assertFailure(SuggestionFailure.INVALID_RESPONSE)
    }

    @Test
    fun `cache failures never break suggestions`() = runBlocking {
        cache.failing = true

        assertEquals(listOf(suggestion), repository.generate(ContentLanguage.VI).suggestions)
        assertNull(repository.cached())
    }

    @Test
    fun `cached set keeps own posts that are still on the device`() = runBlocking {
        val stored = TopicSuggestionSet(listOf(facebookPost, linkedInPost, suggestion), 1L, ContentLanguage.VI)
        cache.saved = stored
        posts.keys = setOf(
            OwnPostKey(ChannelType.FACEBOOK, "fb_1"),
            OwnPostKey(ChannelType.LINKEDIN, "urn:li:share:2"),
        )

        assertSame(stored, repository.cached())
        assertEquals(0, cache.writes)
    }

    @Test
    fun `cached set drops posts removed from the device and rewrites the cache`() = runBlocking {
        // Ngắt kết nối Facebook: ChannelDataCleanup đã xoá bài Facebook khỏi Room.
        cache.saved = TopicSuggestionSet(
            listOf(facebookPost, linkedInPost, suggestion),
            1L,
            ContentLanguage.VI,
            setOf(MissingSource.TRENDS),
        )
        posts.keys = setOf(OwnPostKey(ChannelType.LINKEDIN, "urn:li:share:2"))

        val expected = TopicSuggestionSet(
            listOf(linkedInPost, suggestion),
            1L,
            ContentLanguage.VI,
            setOf(MissingSource.TRENDS),
        )
        assertEquals(expected, repository.cached())
        assertEquals("Cache không còn bài của kênh đã ngắt kết nối", expected, cache.saved)
    }

    @Test
    fun `cached set with only removed posts is cleared`() = runBlocking {
        cache.saved = TopicSuggestionSet(listOf(facebookPost), 1L, ContentLanguage.VI)
        posts.keys = emptySet()

        assertNull(repository.cached())
        assertNull(cache.saved)
        assertEquals(1, cache.clears)
    }

    @Test
    fun `posts with the same id on another channel are not mixed up`() = runBlocking {
        cache.saved = TopicSuggestionSet(listOf(facebookPost), 1L, ContentLanguage.VI)
        posts.keys = setOf(OwnPostKey(ChannelType.LINKEDIN, "fb_1"))

        assertNull(repository.cached())
    }

    @Test
    fun `when posts cannot be read own post suggestions are hidden but the cache is kept`() = runBlocking {
        val stored = TopicSuggestionSet(listOf(facebookPost, suggestion), 1L, ContentLanguage.VI)
        cache.saved = stored
        posts.keysError = IllegalStateException("db")

        assertEquals(listOf(suggestion), repository.cached()?.suggestions)
        assertSame(stored, cache.saved)
        assertEquals(0, cache.writes)
    }

    @Test
    fun `trend only cache does not read posts`() = runBlocking {
        val stored = TopicSuggestionSet(listOf(suggestion), 1L, ContentLanguage.VI)
        cache.saved = stored
        posts.keysError = IllegalStateException("không được đọc")

        assertSame(stored, repository.cached())
    }

    private fun ownPost(topic: String, channel: ChannelType, remoteId: String) = TopicSuggestion(
        topic,
        "Lý do",
        SuggestionSource.OwnPost(channel, remoteId, "Bài $topic", "https://example.com/$remoteId"),
    )

    private suspend fun assertFailure(expected: SuggestionFailure) {
        try {
            repository.generate(ContentLanguage.VI)
            fail("Expected $expected")
        } catch (error: SuggestionException) {
            assertEquals(expected, error.failure)
        }
    }

    private class FakeTopPosts(var result: List<TopPost>) : TopPostsSource {
        var error: Exception? = null
        var keys: Set<OwnPostKey> = emptySet()
        var keysError: Exception? = null
        override suspend fun topPosts(): List<TopPost> = error?.let { throw it } ?: result
        override suspend fun publishedPostKeys(): Set<OwnPostKey> = keysError?.let { throw it } ?: keys
    }

    private class FakeTrends(var result: List<TrendItem>) : TrendSource {
        var error: Exception? = null
        val languages = mutableListOf<ContentLanguage>()
        override suspend fun fetch(language: ContentLanguage): List<TrendItem> {
            languages += language
            error?.let { throw it }
            return result
        }
    }

    private class Call(val posts: List<TopPost>, val trends: List<TrendItem>)

    private class FakeSuggester(private val result: List<TopicSuggestion>) : TopicSuggester {
        var error: Exception? = null
        val calls = mutableListOf<Call>()
        override suspend fun suggest(
            language: ContentLanguage,
            posts: List<TopPost>,
            trends: List<TrendItem>,
        ): List<TopicSuggestion> {
            calls += Call(posts, trends)
            error?.let { throw it }
            return result
        }
    }

    private class FakeCache : TopicSuggestionCache {
        var saved: TopicSuggestionSet? = null
        var failing = false
        var writes = 0
        var clears = 0
        override suspend fun load(): TopicSuggestionSet? = if (failing) error("disk") else saved
        override suspend fun save(set: TopicSuggestionSet) {
            if (failing) error("disk")
            writes++
            saved = set
        }

        override suspend fun clear() {
            if (failing) error("disk")
            clears++
            saved = null
        }
    }
}
