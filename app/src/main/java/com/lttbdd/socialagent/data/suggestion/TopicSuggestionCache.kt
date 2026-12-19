package com.lttbdd.socialagent.data.suggestion

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Lưu lượt gợi ý topic gần nhất để xem lại khi offline (#61). */
interface TopicSuggestionCache {
    /** Trả null khi chưa có, hoặc dữ liệu đã lưu không đọc được. */
    suspend fun load(): TopicSuggestionSet?

    suspend fun save(set: TopicSuggestionSet)

    /** Xoá lượt đã lưu (ví dụ khi mọi gợi ý trong đó dựa trên bài đã bị xoá khỏi máy). */
    suspend fun clear()
}

private val lastSetKey = stringPreferencesKey("last_topic_suggestions")

private val Context.topicSuggestionDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "social_agent_topic_suggestions",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Lưu JSON của [TopicSuggestionSet] trong DataStore Preferences (không cần bảng Room mới).
 * Chỉ chứa topic, lý do, trích đoạn bài đã đăng công khai, id bài và link nguồn: không có key, token hay prompt.
 * Gợi ý dựa trên bài đã bị xoá khỏi Room (ngắt kết nối kênh…) được [DefaultTopicSuggestionRepository.cached]
 * lọc bỏ và ghi đè khỏi cache.
 */
class DataStoreTopicSuggestionCache internal constructor(
    private val dataStore: DataStore<Preferences>,
) : TopicSuggestionCache {
    constructor(context: Context) : this(context.topicSuggestionDataStore)

    override suspend fun load(): TopicSuggestionSet? {
        val stored = dataStore.data
            .catch { error -> if (error is IOException) emit(emptyPreferences()) else throw error }
            .first()[lastSetKey]
            ?: return null
        return try {
            json.decodeFromString(TopicSuggestionSet.serializer(), stored)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override suspend fun save(set: TopicSuggestionSet) {
        val encoded = json.encodeToString(TopicSuggestionSet.serializer(), set)
        dataStore.edit { it[lastSetKey] = encoded }
    }

    override suspend fun clear() {
        dataStore.edit { it.remove(lastSetKey) }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
