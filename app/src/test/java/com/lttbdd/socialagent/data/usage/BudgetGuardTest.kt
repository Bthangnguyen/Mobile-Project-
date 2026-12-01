package com.lttbdd.socialagent.data.usage

import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Dùng [RoomUsageRepository] với DAO giả để ranh giới ngày/tháng giống hệt màn thống kê (#74). */
class BudgetGuardTest {
    private val dao = FakeLlmUsageDao()
    private val time = FixedTimeSource(now = millisAt("2026-11-30T23:30:00"))
    private val store = FakeBudgetStore()
    private val repository = RoomUsageRepository(dao, time, onBeforeClear = store::recordClearedEntries)
    private val guard = BudgetGuard(repository, store, time)

    @Test
    fun `no caps never blocks`() = runTest {
        record("2026-11-30T10:00:00", costMicros = 999_000_000)

        assertEquals(BudgetCheck.Allowed, guard.check())
    }

    @Test
    fun `under the daily cap is allowed`() = runTest {
        store.limits.value = BudgetLimits(dailyMicros = 1_000_000)
        record("2026-11-30T10:00:00", costMicros = 999_999)

        assertEquals(BudgetCheck.Allowed, guard.check())
    }

    @Test
    fun `reaching the daily cap blocks`() = runTest {
        store.limits.value = BudgetLimits(dailyMicros = 1_000_000)
        record("2026-11-30T10:00:00", costMicros = 600_000)
        record("2026-11-30T11:00:00", costMicros = 400_000)

        assertEquals(BudgetCheck.Exceeded(UsagePeriod.TODAY), guard.check())
    }

    @Test
    fun `reaching the monthly cap blocks even when today is under`() = runTest {
        store.limits.value = BudgetLimits(dailyMicros = 5_000_000, monthlyMicros = 2_000_000)
        record("2026-11-02T10:00:00", costMicros = 1_500_000)
        record("2026-11-30T10:00:00", costMicros = 600_000)

        assertEquals(BudgetCheck.Exceeded(UsagePeriod.THIS_MONTH), guard.check())
    }

    @Test
    fun `daily cap is checked before monthly cap`() = runTest {
        store.limits.value = BudgetLimits(dailyMicros = 100, monthlyMicros = 100)
        record("2026-11-30T10:00:00", costMicros = 200)

        assertEquals(BudgetCheck.Exceeded(UsagePeriod.TODAY), guard.check())
    }

    @Test
    fun `calls with unknown price are not counted as spending`() = runTest {
        store.limits.value = BudgetLimits(dailyMicros = 100)
        repeat(5) { record("2026-11-30T10:0$it:00", costMicros = null) }
        record("2026-11-30T11:00:00", costMicros = 99)

        assertEquals(BudgetCheck.Allowed, guard.check())
    }

    @Test
    fun `a new day unlocks the daily cap`() = runTest {
        store.limits.value = BudgetLimits(dailyMicros = 100)
        record("2026-11-30T10:00:00", costMicros = 100)
        assertEquals(BudgetCheck.Exceeded(UsagePeriod.TODAY), guard.check())

        // 00:30 ngày 1/12 giờ Việt Nam: kỳ ngày và kỳ tháng đều mới.
        time.now = millisAt("2026-12-01T00:30:00")

        assertEquals(BudgetCheck.Allowed, guard.check())
    }

    @Test
    fun `a new month unlocks the monthly cap`() = runTest {
        store.limits.value = BudgetLimits(monthlyMicros = 100)
        record("2026-11-15T10:00:00", costMicros = 100)
        assertEquals(BudgetCheck.Exceeded(UsagePeriod.THIS_MONTH), guard.check())

        time.now = millisAt("2026-12-01T00:30:00")

        assertEquals(BudgetCheck.Allowed, guard.check())
    }

    @Test
    fun `changing the cap takes effect on the next check`() = runTest {
        store.limits.value = BudgetLimits(dailyMicros = 100)
        record("2026-11-30T10:00:00", costMicros = 100)
        assertEquals(BudgetCheck.Exceeded(UsagePeriod.TODAY), guard.check())

        store.limits.value = BudgetLimits(dailyMicros = 200)

        assertEquals(BudgetCheck.Allowed, guard.check())
    }

    @Test
    fun `parses valid limits`() {
        assertEquals(BudgetInput.Limit(1_500_000), BudgetGuard.parseLimitUsd("1.5"))
        assertEquals(BudgetInput.Limit(500_000), BudgetGuard.parseLimitUsd(" 0,50 "))
        assertEquals(BudgetInput.Limit(1), BudgetGuard.parseLimitUsd("0.000001"))
        assertEquals(BudgetInput.Limit(100_000_000_000), BudgetGuard.parseLimitUsd("100000"))
    }

    @Test
    fun `empty input means no cap`() {
        assertEquals(BudgetInput.Unlimited, BudgetGuard.parseLimitUsd(""))
        assertEquals(BudgetInput.Unlimited, BudgetGuard.parseLimitUsd("   "))
    }

    @Test
    fun `rejects invalid limits`() {
        listOf("0", "-1", "abc", "1.2.3", "1,000.5", "100000.01", "0.0000001", "1e3", "NaN").forEach {
            assertEquals("input $it", BudgetInput.Invalid, BudgetGuard.parseLimitUsd(it))
        }
    }

    @Test
    fun `formats stored limit back for the input field`() {
        assertEquals("1.5", BudgetGuard.formatLimitUsd(1_500_000))
        assertEquals("2", BudgetGuard.formatLimitUsd(2_000_000))
        assertEquals("0.000001", BudgetGuard.formatLimitUsd(1))
    }

    @Test
    fun `clearing usage statistics still blocks within the same day and unlocks next day`() = runTest {
        store.limits.value = BudgetLimits(dailyMicros = 1_000_000)
        record("2026-11-30T10:00:00", costMicros = 1_000_000)
        assertEquals(BudgetCheck.Exceeded(UsagePeriod.TODAY), guard.check())

        repository.clear()

        assertEquals(
            "Xóa thống kê không được mở lại lượt gọi tốn phí trong cùng ngày",
            BudgetCheck.Exceeded(UsagePeriod.TODAY),
            guard.check(),
        )

        // Sang ngày mới thì tự mở khóa.
        time.now = millisAt("2026-12-01T00:05:00")
        assertEquals(BudgetCheck.Allowed, guard.check())
    }

    @Test
    fun `clearing usage statistics still blocks monthly cap across days and unlocks next month`() = runTest {
        time.now = millisAt("2026-11-15T12:00:00")
        store.limits.value = BudgetLimits(monthlyMicros = 1_000_000)
        record("2026-11-15T10:00:00", costMicros = 1_000_000)
        assertEquals(BudgetCheck.Exceeded(UsagePeriod.THIS_MONTH), guard.check())

        repository.clear()

        // Sang ngày hôm sau vẫn cùng tháng 11 nên vẫn phải chặn theo trần tháng.
        time.now = millisAt("2026-11-16T08:00:00")
        assertEquals(BudgetCheck.Exceeded(UsagePeriod.THIS_MONTH), guard.check())

        // Sang tháng 12 mới mở khóa.
        time.now = millisAt("2026-12-01T00:05:00")
        assertEquals(BudgetCheck.Allowed, guard.check())
    }

    @Test
    fun `read error from budget store pauses paid calls instead of disabling caps`() = runTest {
        store.readFailed.value = true

        assertEquals(BudgetCheck.Unavailable, guard.check())
    }

    @Test
    fun `LLM usage inserted during clear is not deleted or lost`() = runTest {
        store.limits.value = BudgetLimits(dailyMicros = 1_000_000)
        record("2026-11-30T10:00:00", costMicros = 600_000)
        // Giả lập một lượt LLM hoàn tất và ghi vào Room ngay giữa lúc đang lưu khoản chi vào DataStore trước khi xóa.
        store.onRecordCleared = {
            record("2026-11-30T10:05:00", costMicros = 400_000)
        }

        repository.clear()
        store.onRecordCleared = null

        assertEquals("Lượt ghi xen vào giữa vẫn còn trong Room", 1, dao.rows.value.size)
        assertEquals(
            "Tổng 600k (đã xóa) + 400k (mới ghi) phải chạm trần 1M",
            BudgetCheck.Exceeded(UsagePeriod.TODAY),
            guard.check(),
        )
    }

    @Test
    fun `failed Room delete after DataStore write does not double-count and retry succeeds cleanly`() = runTest {
        store.limits.value = BudgetLimits(dailyMicros = 1_000_000)
        record("2026-11-30T10:00:00", costMicros = 600_000)
        dao.failOnDelete = IOException("room disk error")

        runCatching { repository.clear() }

        // Bản ghi vẫn còn trong Room và cũng đã lưu trong DataStore, nhưng khử trùng theo id nên tổng chỉ là 600k (< 1M).
        assertEquals(1, dao.rows.value.size)
        assertEquals("Không được đếm đôi thành 1.2M", BudgetCheck.Allowed, guard.check())

        // Thử xóa lại thành công: Room sạch, DataStore giữ đúng 600k.
        dao.failOnDelete = null
        repository.clear()
        assertEquals(0, dao.rows.value.size)
        assertEquals(BudgetCheck.Allowed, guard.check())

        // Thêm 400k nữa thì chạm đúng 1M.
        record("2026-11-30T11:00:00", costMicros = 400_000)
        assertEquals(BudgetCheck.Exceeded(UsagePeriod.TODAY), guard.check())
    }

    @Test
    fun `cleared spend stays accurate across timezone changes`() = runTest {
        // 23:30 ngày 30/11 theo UTC.
        val utcInstant = Instant.parse("2026-11-30T23:30:00Z").toEpochMilli()
        time.zone = ZoneOffset.UTC
        time.now = utcInstant
        store.limits.value = BudgetLimits(dailyMicros = 1_000_000, monthlyMicros = 1_000_000)
        dao.insert(usageRecord(at = utcInstant, costMicros = 1_000_000))

        repository.clear()
        assertEquals(BudgetCheck.Exceeded(UsagePeriod.TODAY), guard.check())

        // Đổi sang UTC+1: cùng mốc thời gian đó là 00:30 ngày 01/12 — vẫn phải tính vào ngày 01/12 và tháng 12.
        time.zone = ZoneOffset.ofHours(1)
        assertEquals(BudgetCheck.Exceeded(UsagePeriod.TODAY), guard.check())

        store.limits.value = BudgetLimits(dailyMicros = 5_000_000, monthlyMicros = 1_000_000)
        assertEquals(BudgetCheck.Exceeded(UsagePeriod.THIS_MONTH), guard.check())
    }

    private suspend fun record(at: String, costMicros: Long?) {
        dao.insert(usageRecord(at = millisAt(at), costMicros = costMicros))
    }
}

/** Store giả trong bộ nhớ, dùng chung cho test #71. */
internal class FakeBudgetStore(initial: BudgetLimits = BudgetLimits()) : BudgetStore {
    val limits = MutableStateFlow(initial)
    val clearedSpend = MutableStateFlow(ClearedBudgetSpend())
    val readFailed = MutableStateFlow(false)
    var failSave: Exception? = null
    var saveCount = 0
    var onRecordCleared: (suspend () -> Unit)? = null

    override fun observeState(): Flow<BudgetState> =
        combine(limits, clearedSpend, readFailed) { lim, cleared, failed ->
            if (failed) BudgetState.ReadError else BudgetState.Loaded(lim, cleared)
        }

    override suspend fun save(limits: BudgetLimits) {
        saveCount++
        failSave?.let { throw it }
        this.limits.value = limits
        readFailed.value = false
    }

    override suspend fun recordClearedEntries(entries: List<ClearedSpendEntry>, pruneBeforeMillis: Long) {
        val merged = LinkedHashMap<String, ClearedSpendEntry>()
        for (entry in clearedSpend.value.entries) {
            if (entry.occurredAtMillis >= pruneBeforeMillis) merged[entry.id] = entry
        }
        for (entry in entries) {
            if (entry.occurredAtMillis >= pruneBeforeMillis && entry.costMicros > 0L) {
                merged[entry.id] = entry
            }
        }
        clearedSpend.value = ClearedBudgetSpend(merged.values.toList())
        onRecordCleared?.invoke()
    }
}
