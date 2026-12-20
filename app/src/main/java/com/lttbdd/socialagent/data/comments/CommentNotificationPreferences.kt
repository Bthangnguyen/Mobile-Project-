package com.lttbdd.socialagent.data.comments

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.first
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.lttbdd.socialagent.core.model.ChannelType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.commentNotificationDataStore by preferencesDataStore(name = "comment_notifications")

data class CommentNotificationSettings(
    val facebook: Boolean = false,
    val linkedin: Boolean = false,
) {
    fun enabled(channel: ChannelType): Boolean = when (channel) {
        ChannelType.FACEBOOK -> facebook
        ChannelType.LINKEDIN -> linkedin
    }
}

class CommentNotificationPreferences internal constructor(private val store: DataStore<Preferences>) {
    constructor(context: Context) : this(context.commentNotificationDataStore)

    val settings: Flow<CommentNotificationSettings> = store.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { preferences ->
            CommentNotificationSettings(
                facebook = preferences[FACEBOOK_KEY] ?: false,
                linkedin = preferences[LINKEDIN_KEY] ?: false,
            )
        }

    suspend fun setEnabled(channel: ChannelType, enabled: Boolean) {
        store.edit { preferences -> preferences[key(channel)] = enabled }
    }

    // Khóa theo tài khoản và bài viết. Tập rỗng đánh dấu lần đồng bộ đầu đã hoàn tất.
    internal suspend fun pending(scope: String): Set<String>? =
        store.data.first()[stringSetPreferencesKey(scope)]

    internal suspend fun updatePending(scope: String, add: Set<String>, remove: Set<String> = emptySet()) {
        val key = stringSetPreferencesKey(scope)
        store.edit {
            it[key] = (it[key].orEmpty() + add) - remove
        }
    }

    private fun key(channel: ChannelType): Preferences.Key<Boolean> = when (channel) {
        ChannelType.FACEBOOK -> FACEBOOK_KEY
        ChannelType.LINKEDIN -> LINKEDIN_KEY
    }

    private companion object {
        val FACEBOOK_KEY = booleanPreferencesKey("facebook_enabled")
        val LINKEDIN_KEY = booleanPreferencesKey("linkedin_enabled")
    }
}
