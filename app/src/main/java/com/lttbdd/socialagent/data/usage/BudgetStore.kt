package com.lttbdd.socialagent.data.usage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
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

/**
 * Phần chi phí đã biết giá của kỳ hiện tại được giữ lại khi người dùng bấm "Xóa thống kê",
 * để xóa lịch sử hiển thị không vô tình mở khóa lại lượt gọi tốn phí trong cùng ngày/tháng.
 */
data class ClearedBudgetSpend(
    val dayKey: String? = null,
    val dailyMicros: Long = 0L,
    val monthKey: String? = null,
    val monthlyMicros: Long = 0L,
) {
    fun microsFor(period: UsagePeriod, nowMillis: Long, zone: ZoneId): Long {
        val zoned = Instant.ofEpochMilli(nowMillis).atZone(zone)
        return when (period) {
            UsagePeriod.TODAY -> if (dayKey == zoned.toLocalDate().toString()) dailyMicros else 0L
            UsagePeriod.THIS_MONTH -> if (monthKey == YearMonth.from(zoned).toString()) monthlyMicros else 0L
        }
    }

    companion object {
        fun dayKeyOf(nowMillis: Long, zone: ZoneId): String =
            Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate().toString()

        fun monthKeyOf(nowMillis: Long, zone: ZoneId): String =
            YearMonth.from(Instant.ofEpochMilli(nowMillis).atZone(zone)).toString()
    }
}

/** Phân biệt trạng thái đọc được cấu hình (kể cả chưa đặt trần) với lỗi đọc/tệp hỏng. */
sealed interface BudgetState {
    data class Loaded(
        val limits: BudgetLimits,
        val clearedSpend: ClearedBudgetSpend = ClearedBudgetSpend(),
    ) : BudgetState

    /** Đọc DataStore thất bại hoặc tệp hỏng: tạm dừng lượt gọi tốn phí thay vì coi là không giới hạn. */
    data object ReadError : BudgetState
}

/** Nơi lưu trần ngân sách; mặc định không giới hạn. */
interface BudgetStore {
    /** Phát trạng thái đọc cấu hình (kèm mức đã chi giữ lại khi xóa thống kê). */
    fun observeState(): Flow<BudgetState>

    /** Đọc trạng thái ngay lúc gọi; được đọc lại trước mỗi lệnh gọi LLM. */
    suspend fun currentState(): BudgetState = observeState().first()

    /** Phát trần hiện tại rồi mỗi lần người dùng đổi. */
    fun observe(): Flow<BudgetLimits> = observeState().map { (it as? BudgetState.Loaded)?.limits ?: BudgetLimits() }

    /** Đọc trần ngay lúc gọi. */
    suspend fun current(): BudgetLimits = observe().first()

    suspend fun save(limits: BudgetLimits)

    /** Cộng dồn chi phí đã biết giá của ngày/tháng hiện tại trước khi xóa lịch sử hiển thị. */
    suspend fun recordClearedSpend(
        dayKey: String,
        addedDailyMicros: Long,
        monthKey: String,
        addedMonthlyMicros: Long,
    ) = Unit
}

// Không tự thay tệp hỏng bằng emptyPreferences(): nếu tệp hỏng, DataStore ném CorruptionException (lớp con IOException)
// để observeState() phát BudgetState.ReadError và chặn lượt gọi tốn phí (fail-closed) thay vì vô hiệu hóa trần.
private val Context.budgetDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "social_agent_llm_budget",
)

/** Lưu trong DataStore Preferences: chỉ là trần và mức chi giữ lại theo kỳ, không chứa key hay dữ liệu cá nhân. */
class DataStoreBudgetStore internal constructor(
    private val dataStore: DataStore<Preferences>,
) : BudgetStore {
    constructor(context: Context) : this(context.budgetDataStore)

    override fun observeState(): Flow<BudgetState> = dataStore.data
        .map<Preferences, BudgetState> { prefs ->
            BudgetState.Loaded(
                limits = BudgetLimits(dailyMicros = prefs[DAILY_KEY], monthlyMicros = prefs[MONTHLY_KEY]),
                clearedSpend = ClearedBudgetSpend(
                    dayKey = prefs[CLEARED_DAY_KEY],
                    dailyMicros = prefs[CLEARED_DAILY_MICROS_KEY] ?: 0L,
                    monthKey = prefs[CLEARED_MONTH_KEY],
                    monthlyMicros = prefs[CLEARED_MONTHLY_MICROS_KEY] ?: 0L,
                ),
            )
        }
        .catch { error -> if (error is IOException) emit(BudgetState.ReadError) else throw error }

    override suspend fun save(limits: BudgetLimits) {
        dataStore.edit { prefs ->
            limits.dailyMicros?.let { prefs[DAILY_KEY] = it } ?: prefs.remove(DAILY_KEY)
            limits.monthlyMicros?.let { prefs[MONTHLY_KEY] = it } ?: prefs.remove(MONTHLY_KEY)
        }
    }

    override suspend fun recordClearedSpend(
        dayKey: String,
        addedDailyMicros: Long,
        monthKey: String,
        addedMonthlyMicros: Long,
    ) {
        if (addedDailyMicros <= 0L && addedMonthlyMicros <= 0L) return
        dataStore.edit { prefs ->
            if (addedDailyMicros > 0L) {
                val base = if (prefs[CLEARED_DAY_KEY] == dayKey) prefs[CLEARED_DAILY_MICROS_KEY] ?: 0L else 0L
                prefs[CLEARED_DAY_KEY] = dayKey
                prefs[CLEARED_DAILY_MICROS_KEY] = base + addedDailyMicros
            }
            if (addedMonthlyMicros > 0L) {
                val base = if (prefs[CLEARED_MONTH_KEY] == monthKey) prefs[CLEARED_MONTHLY_MICROS_KEY] ?: 0L else 0L
                prefs[CLEARED_MONTH_KEY] = monthKey
                prefs[CLEARED_MONTHLY_MICROS_KEY] = base + addedMonthlyMicros
            }
        }
    }

    private companion object {
        val DAILY_KEY = longPreferencesKey("daily_limit_micros")
        val MONTHLY_KEY = longPreferencesKey("monthly_limit_micros")
        val CLEARED_DAY_KEY = stringPreferencesKey("cleared_spend_day")
        val CLEARED_DAILY_MICROS_KEY = longPreferencesKey("cleared_spend_daily_micros")
        val CLEARED_MONTH_KEY = stringPreferencesKey("cleared_spend_month")
        val CLEARED_MONTHLY_MICROS_KEY = longPreferencesKey("cleared_spend_monthly_micros")
    }
}
