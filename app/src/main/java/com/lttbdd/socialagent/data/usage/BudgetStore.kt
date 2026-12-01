package com.lttbdd.socialagent.data.usage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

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
 * Một khoản chi đã biết giá được giữ lại khi người dùng bấm "Xóa thống kê".
 * Lưu [id] để khử trùng nếu lệnh xóa Room thất bại giữa chừng, và lưu [occurredAtMillis] (UTC)
 * để tính lại đúng kỳ ngày/tháng khi thiết bị đổi múi giờ.
 */
@Serializable
data class ClearedSpendEntry(
    val id: String,
    val occurredAtMillis: Long,
    val costMicros: Long,
)

/** Tập các khoản chi đã bị xóa khỏi lịch sử hiển thị nhưng vẫn tính vào trần cùng kỳ. */
data class ClearedBudgetSpend(
    val entries: List<ClearedSpendEntry> = emptyList(),
) {
    /**
     * Tổng chi phí đã xóa rơi vào kỳ [period] tính theo múi giờ [zone] hiện tại,
     * bỏ qua mọi [id] trong [excludingIds] (còn nằm trong Room) để không bao giờ đếm đôi.
     */
    fun microsFor(
        period: UsagePeriod,
        nowMillis: Long,
        zone: ZoneId,
        excludingIds: Set<String> = emptySet(),
    ): Long {
        if (entries.isEmpty()) return 0L
        val range = UsageAggregator.rangeOf(period, nowMillis, zone)
        return entries.sumOf { entry ->
            if (entry.occurredAtMillis in range.startMillis until range.endMillis && entry.id !in excludingIds) {
                entry.costMicros
            } else {
                0L
            }
        }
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
    /** Phát trạng thái đọc cấu hình (kèm các khoản chi giữ lại khi xóa thống kê). */
    fun observeState(): Flow<BudgetState>

    /** Đọc trạng thái ngay lúc gọi; được đọc lại trước mỗi lệnh gọi LLM. */
    suspend fun currentState(): BudgetState = observeState().first()

    /** Phát trần hiện tại rồi mỗi lần người dùng đổi. */
    fun observe(): Flow<BudgetLimits> = observeState().map { (it as? BudgetState.Loaded)?.limits ?: BudgetLimits() }

    /** Đọc trần ngay lúc gọi. */
    suspend fun current(): BudgetLimits = observe().first()

    suspend fun save(limits: BudgetLimits)

    /**
     * Lưu các khoản chi đã biết giá trước khi xóa khỏi Room; hợp nhất theo [ClearedSpendEntry.id]
     * và dọn các mục đã quá cũ ([pruneBeforeMillis]) để tệp DataStore luôn gọn.
     */
    suspend fun recordClearedEntries(entries: List<ClearedSpendEntry>, pruneBeforeMillis: Long) = Unit
}

private val CORRUPTED_KEY = booleanPreferencesKey("budget_file_corrupted")

/**
 * Khi tệp DataStore hỏng, thay bằng tệp hợp lệ mang dấu [CORRUPTED_KEY] = true:
 * - [BudgetStore.observeState] vẫn phát [BudgetState.ReadError] (fail-closed, tạm dừng lượt gọi tốn phí).
 * - Khi người dùng chủ động bấm Lưu trần mới trên màn hình, `dataStore.edit` có thể ghi đè và xóa dấu hỏng
 *   để khôi phục mà không bị kẹt mãi ở `CorruptionException`.
 */
internal fun budgetCorruptionHandler() = ReplaceFileCorruptionHandler<Preferences> {
    preferencesOf(CORRUPTED_KEY to true)
}

private val Context.budgetDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "social_agent_llm_budget",
    corruptionHandler = budgetCorruptionHandler(),
)

/** Lưu trong DataStore Preferences: chỉ là trần và khoản chi giữ lại theo mốc UTC, không chứa key/prompt. */
class DataStoreBudgetStore internal constructor(
    private val dataStore: DataStore<Preferences>,
) : BudgetStore {
    constructor(context: Context) : this(context.budgetDataStore)

    override fun observeState(): Flow<BudgetState> = dataStore.data
        .map<Preferences, BudgetState> { prefs ->
            if (prefs[CORRUPTED_KEY] == true) return@map BudgetState.ReadError
            val entries = decodeEntries(prefs[CLEARED_ENTRIES_KEY]) ?: return@map BudgetState.ReadError
            BudgetState.Loaded(
                limits = BudgetLimits(dailyMicros = prefs[DAILY_KEY], monthlyMicros = prefs[MONTHLY_KEY]),
                clearedSpend = ClearedBudgetSpend(entries),
            )
        }
        .catch { error -> if (error is IOException) emit(BudgetState.ReadError) else throw error }

    override suspend fun save(limits: BudgetLimits) {
        dataStore.edit { prefs ->
            limits.dailyMicros?.let { prefs[DAILY_KEY] = it } ?: prefs.remove(DAILY_KEY)
            limits.monthlyMicros?.let { prefs[MONTHLY_KEY] = it } ?: prefs.remove(MONTHLY_KEY)
            // Người dùng đã xác nhận và lưu trần mới: xóa dấu tệp hỏng để khôi phục trạng thái đọc.
            prefs.remove(CORRUPTED_KEY)
            if (decodeEntries(prefs[CLEARED_ENTRIES_KEY]) == null) {
                prefs.remove(CLEARED_ENTRIES_KEY)
            }
        }
    }

    override suspend fun recordClearedEntries(entries: List<ClearedSpendEntry>, pruneBeforeMillis: Long) {
        if (entries.isEmpty()) return
        dataStore.edit { prefs ->
            val existing = decodeEntries(prefs[CLEARED_ENTRIES_KEY]).orEmpty()
            val merged = LinkedHashMap<String, ClearedSpendEntry>(existing.size + entries.size)
            for (entry in existing) {
                if (entry.occurredAtMillis >= pruneBeforeMillis) merged[entry.id] = entry
            }
            for (entry in entries) {
                if (entry.occurredAtMillis >= pruneBeforeMillis && entry.costMicros > 0L) {
                    merged[entry.id] = entry
                }
            }
            if (merged.isEmpty()) {
                prefs.remove(CLEARED_ENTRIES_KEY)
            } else {
                prefs[CLEARED_ENTRIES_KEY] = json.encodeToString(entriesSerializer, merged.values.toList())
            }
        }
    }

    private fun decodeEntries(raw: String?): List<ClearedSpendEntry>? {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(entriesSerializer, raw) }.getOrNull()
    }

    private companion object {
        val DAILY_KEY = longPreferencesKey("daily_limit_micros")
        val MONTHLY_KEY = longPreferencesKey("monthly_limit_micros")
        val CLEARED_ENTRIES_KEY = stringPreferencesKey("cleared_spend_entries")
        val json = Json { ignoreUnknownKeys = true }
        val entriesSerializer = ListSerializer(ClearedSpendEntry.serializer())
    }
}
