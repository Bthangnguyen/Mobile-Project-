package com.lttbdd.socialagent.data.analytics

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.lttbdd.socialagent.core.model.ChannelType
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Kho đọc/ghi lịch sử follower cục bộ cho Dashboard (F7, #48).
 * Được tách qua interface để khi #47 (bảng `follower_snapshots` trong Room) merge vào `main`,
 * DI có thể đổi sang đọc trực tiếp từ `MetricsDao.observeFollowerHistory` mà không sửa ViewModel/UI.
 */
interface FollowerHistoryStore {
    fun observeAll(): Flow<Map<ChannelType, List<FollowerPoint>>>

    /** Ghi nhận điểm follower mới; bỏ qua nếu giá trị âm hoặc trùng trong cửa sổ chống trùng. */
    suspend fun record(channel: ChannelType, followers: Int, capturedAtMillis: Long): Boolean

    suspend fun clearChannel(channel: ChannelType)
}

private val Context.followerHistoryDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "analytics_follower_history",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

internal class DataStoreFollowerHistoryStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val minIntervalMillis: Long = DEFAULT_MIN_INTERVAL_MILLIS,
    private val retentionMillis: Long = DEFAULT_RETENTION_MILLIS,
) : FollowerHistoryStore {

    constructor(context: Context) : this(context.followerHistoryDataStore)

    private val json = Json { ignoreUnknownKeys = true }

    override fun observeAll(): Flow<Map<ChannelType, List<FollowerPoint>>> = dataStore.data
        .catch { error -> if (error is IOException) emit(emptyPreferences()) else throw error }
        .map { prefs -> decodeAll(prefs) }

    override suspend fun record(channel: ChannelType, followers: Int, capturedAtMillis: Long): Boolean {
        if (followers < 0 || capturedAtMillis < 0L) return false
        var stored = false
        dataStore.edit { prefs ->
            val key = channelKey(channel)
            val existing = decodeList(prefs[key])
            val latest = existing.maxByOrNull { it.capturedAtMillis }
            val shouldInsert = latest == null ||
                latest.followers != followers ||
                capturedAtMillis - latest.capturedAtMillis >= minIntervalMillis
            if (!shouldInsert) return@edit

            val updated = (existing + FollowerPoint(channel, followers, capturedAtMillis))
                .sortedBy { it.capturedAtMillis }
            val cutoff = capturedAtMillis - retentionMillis
            val trimmed = updated.filterIndexed { index, point ->
                point.capturedAtMillis >= cutoff || index == updated.lastIndex
            }
            prefs[key] = json.encodeToString(trimmed)
            stored = true
        }
        return stored
    }

    override suspend fun clearChannel(channel: ChannelType) {
        dataStore.edit { prefs -> prefs.remove(channelKey(channel)) }
    }

    private fun decodeAll(prefs: Preferences): Map<ChannelType, List<FollowerPoint>> =
        ChannelType.entries.associateWith { channel ->
            decodeList(prefs[channelKey(channel)]).sortedBy { it.capturedAtMillis }
        }.filterValues { it.isNotEmpty() }

    private fun decodeList(raw: String?): List<FollowerPoint> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString<List<FollowerPoint>>(raw)
                .filter { it.followers >= 0 && it.capturedAtMillis >= 0L }
        }.getOrDefault(emptyList())
    }

    private fun channelKey(channel: ChannelType) = stringPreferencesKey("followers_${channel.name}")

    companion object {
        val DEFAULT_MIN_INTERVAL_MILLIS: Long = TimeUnit.HOURS.toMillis(24)
        val DEFAULT_RETENTION_MILLIS: Long = TimeUnit.DAYS.toMillis(365)
    }
}
