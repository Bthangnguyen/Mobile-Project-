package com.lttbdd.socialagent.data.analytics

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

/** Bản báo cáo tuần gần nhất đã lưu cục bộ để người dùng xem lại khi offline (#68). */
data class StoredWeeklyReport(
    val content: String,
    val generatedAtMillis: Long,
    val languageTag: String,
)

/** Lưu trữ bền vững bản báo cáo tuần mới nhất trên thiết bị (DataStore, không sửa schema Room). */
interface WeeklyReportStore {
    fun observeLatest(): Flow<StoredWeeklyReport?>
    suspend fun save(report: StoredWeeklyReport)
    suspend fun clear()
}

internal fun weeklyReportCorruptionHandler() =
    ReplaceFileCorruptionHandler<Preferences> { emptyPreferences() }

private val Context.weeklyReportDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "social_agent_weekly_report",
    corruptionHandler = weeklyReportCorruptionHandler(),
)

/** Lưu bản báo cáo tuần trong DataStore Preferences để xem offline. */
class DataStoreWeeklyReportStore internal constructor(
    private val dataStore: DataStore<Preferences>,
) : WeeklyReportStore {

    constructor(context: Context) : this(context.weeklyReportDataStore)

    override fun observeLatest(): Flow<StoredWeeklyReport?> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { prefs ->
            val content = prefs[CONTENT_KEY]?.takeIf { it.isNotBlank() } ?: return@map null
            val generatedAt = prefs[GENERATED_AT_KEY] ?: return@map null
            val languageTag = prefs[LANGUAGE_KEY] ?: ReportLanguage.EN.tag
            StoredWeeklyReport(
                content = content,
                generatedAtMillis = generatedAt,
                languageTag = languageTag,
            )
        }

    override suspend fun save(report: StoredWeeklyReport) {
        dataStore.edit { prefs ->
            prefs[CONTENT_KEY] = report.content
            prefs[GENERATED_AT_KEY] = report.generatedAtMillis
            prefs[LANGUAGE_KEY] = report.languageTag
        }
    }

    override suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(CONTENT_KEY)
            prefs.remove(GENERATED_AT_KEY)
            prefs.remove(LANGUAGE_KEY)
        }
    }

    private companion object {
        val CONTENT_KEY = stringPreferencesKey("weekly_report_content")
        val GENERATED_AT_KEY = longPreferencesKey("weekly_report_generated_at_millis")
        val LANGUAGE_KEY = stringPreferencesKey("weekly_report_language")
    }
}
