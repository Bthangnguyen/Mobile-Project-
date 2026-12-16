package com.lttbdd.socialagent.data.comments

import android.content.Context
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
    val facebook: Boolean = true,
    val linkedin: Boolean = true,
) {
    fun enabled(channel: ChannelType): Boolean = when (channel) {
        ChannelType.FACEBOOK -> facebook
        ChannelType.LINKEDIN -> linkedin
    }
}

class CommentNotificationPreferences(private val context: Context) {
    val settings: Flow<CommentNotificationSettings> = context.commentNotificationDataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { preferences ->
            CommentNotificationSettings(
                facebook = preferences[FACEBOOK_KEY] ?: true,
                linkedin = preferences[LINKEDIN_KEY] ?: true,
            )
        }

    suspend fun setEnabled(channel: ChannelType, enabled: Boolean) {
        context.commentNotificationDataStore.edit { preferences -> preferences[key(channel)] = enabled }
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
