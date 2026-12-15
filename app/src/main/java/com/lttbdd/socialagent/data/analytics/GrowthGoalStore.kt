package com.lttbdd.socialagent.data.analytics

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Kho lưu trữ cục bộ danh sách mục tiêu tăng trưởng (F7, #70). */
interface GrowthGoalStore {
    fun observeGoals(): Flow<List<GrowthGoal>>
    suspend fun upsert(goal: GrowthGoal)
    suspend fun delete(goalId: String)
}

internal fun growthGoalsCorruptionHandler() = ReplaceFileCorruptionHandler<Preferences> {
    emptyPreferences()
}

private val Context.growthGoalsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "social_agent_growth_goals",
    corruptionHandler = growthGoalsCorruptionHandler(),
)

/**
 * Lưu mục tiêu tăng trưởng dưới dạng JSON trong DataStore Preferences
 * để không cần thay đổi schema Room `AppDatabase`.
 */
class DataStoreGrowthGoalStore internal constructor(
    private val dataStore: DataStore<Preferences>,
) : GrowthGoalStore {
    constructor(context: Context) : this(context.growthGoalsDataStore)

    override fun observeGoals(): Flow<List<GrowthGoal>> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { prefs -> decodeGoals(prefs[GOALS_KEY]) }

    override suspend fun upsert(goal: GrowthGoal) {
        dataStore.edit { prefs ->
            val current = decodeGoals(prefs[GOALS_KEY]).toMutableList()
            val index = current.indexOfFirst { it.id == goal.id }
            if (index >= 0) {
                current[index] = goal
            } else {
                current.add(goal)
            }
            prefs[GOALS_KEY] = json.encodeToString(goalsSerializer, current)
        }
    }

    override suspend fun delete(goalId: String) {
        dataStore.edit { prefs ->
            val updated = decodeGoals(prefs[GOALS_KEY]).filterNot { it.id == goalId }
            if (updated.isEmpty()) {
                prefs.remove(GOALS_KEY)
            } else {
                prefs[GOALS_KEY] = json.encodeToString(goalsSerializer, updated)
            }
        }
    }

    private fun decodeGoals(raw: String?): List<GrowthGoal> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(goalsSerializer, raw) }.getOrDefault(emptyList())
    }

    private companion object {
        val GOALS_KEY = stringPreferencesKey("growth_goals_json")
        val json = Json { ignoreUnknownKeys = true }
        val goalsSerializer = ListSerializer(GrowthGoal.serializer())
    }
}
