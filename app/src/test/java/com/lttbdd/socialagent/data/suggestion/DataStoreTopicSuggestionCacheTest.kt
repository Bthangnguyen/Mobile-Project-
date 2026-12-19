package com.lttbdd.socialagent.data.suggestion

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ContentLanguage
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Cache lượt gợi ý gần nhất trong DataStore (#61); mỗi test một tệp riêng. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DataStoreTopicSuggestionCacheTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dataStore = PreferenceDataStoreFactory.create(
        scope = scope,
        produceFile = { context.preferencesDataStoreFile("topic_suggestions_${UUID.randomUUID()}") },
    )
    private val cache = DataStoreTopicSuggestionCache(dataStore)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `empty cache returns null`() = runBlocking {
        assertNull(cache.load())
    }

    @Test
    fun `saved set is read back with both source kinds`() = runBlocking {
        val set = TopicSuggestionSet(
            suggestions = listOf(
                TopicSuggestion(
                    "A",
                    "r1",
                    SuggestionSource.OwnPost(ChannelType.LINKEDIN, "urn:li:share:1", "Bài", "https://in.com/1"),
                ),
                TopicSuggestion(
                    "B",
                    "r2",
                    SuggestionSource.Trend("Xu hướng", "Google Trends (VN)", "https://news.example.com/1"),
                ),
            ),
            createdAtMillis = 123L,
            language = ContentLanguage.VI,
            missingSources = setOf(MissingSource.TRENDS),
        )

        cache.save(set)

        assertEquals(set, cache.load())
    }

    @Test
    fun `newer save replaces the previous set`() = runBlocking {
        cache.save(TopicSuggestionSet(emptyList(), 1L, ContentLanguage.VI))
        val newer = TopicSuggestionSet(emptyList(), 2L, ContentLanguage.EN)

        cache.save(newer)

        assertEquals(newer, cache.load())
    }

    @Test
    fun `clear removes the saved set`() = runBlocking {
        cache.save(TopicSuggestionSet(emptyList(), 1L, ContentLanguage.VI))

        cache.clear()

        assertNull(cache.load())
    }

    @Test
    fun `unreadable stored json returns null`() = runBlocking {
        dataStore.edit { it[stringPreferencesKey("last_topic_suggestions")] = "{not json" }

        assertNull(cache.load())
    }
}
