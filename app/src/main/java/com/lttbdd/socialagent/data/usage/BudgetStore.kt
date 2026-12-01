package com.lttbdd.socialagent.data.usage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * Trần chi phí LLM theo ngày và theo tháng (F8 [N], #71), tính bằng micro-USD như thống kê của #74.
 * `null` là không giới hạn.
 */
data class BudgetLimits(
    val dailyMicros: Long? = null,
    val monthlyMicros: Long? = null,
) {
    fun limitFor(period: UsagePeriod): Long? = when (period) {
        UsagePeriod.TODAY -> dailyMicros
        UsagePeriod.THIS_MONTH -> monthlyMicros
    }
}

/** Nơi lưu trần ngân sách; mặc định không giới hạn. */
interface BudgetStore {
    /** Phát trần hiện tại rồi mỗi lần người dùng đổi. */
    fun observe(): Flow<BudgetLimits>

    /** Đọc trần ngay lúc gọi; được đọc lại trước mỗi lệnh gọi LLM. */
    suspend fun current(): BudgetLimits = observe().first()

    suspend fun save(limits: BudgetLimits)
}

/** Tệp hỏng được thay bằng cấu hình rỗng (không giới hạn) thay vì làm app lỗi. */
internal fun budgetCorruptionHandler() = ReplaceFileCorruptionHandler<Preferences> { emptyPreferences() }

private val Context.budgetDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "social_agent_llm_budget",
    corruptionHandler = budgetCorruptionHandler(),
)

/** Lưu trong DataStore Preferences: chỉ là hai con số, không chứa key hay dữ liệu cá nhân. */
class DataStoreBudgetStore internal constructor(
    private val dataStore: DataStore<Preferences>,
) : BudgetStore {
    constructor(context: Context) : this(context.budgetDataStore)

    override fun observe(): Flow<BudgetLimits> = dataStore.data
        // Đọc tệp lỗi thì coi như không giới hạn, giống các store DataStore khác của nhóm.
        .catch { error -> if (error is IOException) emit(emptyPreferences()) else throw error }
        .map { BudgetLimits(dailyMicros = it[DAILY_KEY], monthlyMicros = it[MONTHLY_KEY]) }

    override suspend fun save(limits: BudgetLimits) {
        dataStore.edit { prefs ->
            limits.dailyMicros?.let { prefs[DAILY_KEY] = it } ?: prefs.remove(DAILY_KEY)
            limits.monthlyMicros?.let { prefs[MONTHLY_KEY] = it } ?: prefs.remove(MONTHLY_KEY)
        }
    }

    private companion object {
        val DAILY_KEY = longPreferencesKey("daily_limit_micros")
        val MONTHLY_KEY = longPreferencesKey("monthly_limit_micros")
    }
}
