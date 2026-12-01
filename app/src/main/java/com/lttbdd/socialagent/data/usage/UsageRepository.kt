package com.lttbdd.socialagent.data.usage

import com.lttbdd.socialagent.core.database.dao.LlmUsageDao
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** Tổng chi phí đã biết giá trong một kỳ kèm danh sách `id` các bản ghi còn trong Room (để khử trùng khi đối soát trần). */
data class PeriodSpendSnapshot(
    val knownCostMicros: Long,
    val recordIds: Set<String> = emptySet(),
)

/**
 * Đọc thống kê token/chi phí LLM (F8, #74). Trần ngân sách (#71) dùng [summary] / [periodSpend], không tự truy vấn Room.
 *
 * Ranh giới "hôm nay"/"tháng này" được tính khi bắt đầu collect; qua nửa đêm thì collect lại để lấy kỳ mới.
 */
interface UsageRepository {
    fun summary(period: UsagePeriod): Flow<UsageTotals>

    fun dashboard(): Flow<UsageDashboard>

    /** Xóa toàn bộ thống kê trên máy. */
    suspend fun clear()

    /**
     * Đọc tổng chi phí đã biết giá và tập `id` bản ghi còn trong Room của kỳ [period] (#71),
     * giúp [BudgetGuard] hợp nhất với khoản chi đã xóa mà không bao giờ đếm đôi.
     */
    suspend fun periodSpend(period: UsagePeriod): PeriodSpendSnapshot =
        PeriodSpendSnapshot(summary(period).first().knownCostMicros)
}

class RoomUsageRepository(
    private val dao: LlmUsageDao,
    private val time: UsageTimeSource,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val onBeforeClear: (suspend (entries: List<ClearedSpendEntry>, pruneBeforeMillis: Long) -> Unit)? = null,
) : UsageRepository {

    override fun summary(period: UsagePeriod): Flow<UsageTotals> = flow {
        val range = UsageAggregator.rangeOf(period, time.nowMillis(), time.zone())
        emitAll(dao.observeBetween(range.startMillis, range.endMillis).map(UsageAggregator::totals))
    }.flowOn(dispatcher)

    override fun dashboard(): Flow<UsageDashboard> = flow {
        val now = time.nowMillis()
        val zone = time.zone()
        val range = UsageAggregator.dashboardRange(now, zone)
        emitAll(
            dao.observeBetween(range.startMillis, range.endMillis).map { UsageAggregator.dashboard(it, now, zone) },
        )
    }.flowOn(dispatcher)

    override suspend fun periodSpend(period: UsagePeriod): PeriodSpendSnapshot {
        val range = UsageAggregator.rangeOf(period, time.nowMillis(), time.zone())
        val records = dao.observeBetween(range.startMillis, range.endMillis).first()
        return PeriodSpendSnapshot(
            knownCostMicros = UsageAggregator.totals(records).knownCostMicros,
            recordIds = records.mapTo(HashSet(records.size)) { it.id },
        )
    }

    override suspend fun clear() {
        val record = onBeforeClear
        if (record == null) {
            dao.deleteAll()
            return
        }
        // Chụp đúng danh sách bản ghi hiện có trước khi lưu khoản chi giữ lại, rồi chỉ xóa đúng các id đó:
        // 1) Lượt LLM hoàn tất xen vào giữa không bị xóa mất.
        // 2) Nếu xóa thất bại sau khi DataStore đã ghi, `periodSpend` khử trùng theo `id` nên không đếm đôi.
        // 3) Lưu mốc UTC (`occurredAtMillis`) để đổi múi giờ sau khi xóa vẫn tính đúng kỳ ngày/tháng.
        val now = time.nowMillis()
        val pruneBefore = now - CLEARED_SPEND_RETENTION_MILLIS
        val snapshot = dao.observeBetween(Long.MIN_VALUE, Long.MAX_VALUE).first()
        if (snapshot.isEmpty()) return
        val priced = snapshot.mapNotNull { row ->
            val cost = row.costMicros?.takeIf { it > 0L } ?: return@mapNotNull null
            if (row.occurredAtMillis < pruneBefore) return@mapNotNull null
            ClearedSpendEntry(row.id, row.occurredAtMillis, cost)
        }
        record(priced, pruneBefore)
        snapshot.map { it.id }.chunked(DELETE_CHUNK_SIZE).forEach { ids ->
            dao.deleteByIds(ids)
        }
    }

    private companion object {
        /** Giữ khoản chi đã xóa đủ qua mọi kỳ tháng ở mọi múi giờ (40 ngày). */
        const val CLEARED_SPEND_RETENTION_MILLIS = 40L * 24 * 60 * 60 * 1000
        const val DELETE_CHUNK_SIZE = 500
    }
}
