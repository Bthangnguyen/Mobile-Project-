package com.lttbdd.socialagent.data.usage

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Mỗi test một tệp DataStore riêng; chạy bằng Robolectric như các test DataStore khác của nhóm. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DataStoreBudgetStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun newStore(name: String = "budget_${UUID.randomUUID()}") = DataStoreBudgetStore(
        PreferenceDataStoreFactory.create(
            corruptionHandler = budgetCorruptionHandler(),
            scope = scope,
            produceFile = { context.preferencesDataStoreFile(name) },
        ),
    )

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `no caps by default`() = runBlocking {
        assertEquals(BudgetState.Loaded(BudgetLimits()), newStore().currentState())
    }

    @Test
    fun `saves both caps`() = runBlocking {
        val store = newStore()

        store.save(BudgetLimits(dailyMicros = 500_000, monthlyMicros = 10_000_000))

        assertEquals(BudgetLimits(dailyMicros = 500_000, monthlyMicros = 10_000_000), store.current())
    }

    @Test
    fun `clearing one cap keeps the other`() = runBlocking {
        val store = newStore()
        store.save(BudgetLimits(dailyMicros = 500_000, monthlyMicros = 10_000_000))

        store.save(BudgetLimits(monthlyMicros = 10_000_000))

        assertEquals(BudgetLimits(dailyMicros = null, monthlyMicros = 10_000_000), store.current())
    }

    @Test
    fun `corrupted budget file reports ReadError and recovers when user saves new caps`() = runBlocking {
        val name = "budget_corrupt_${UUID.randomUUID()}"
        val file = context.preferencesDataStoreFile(name)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x7f, 0x00, 0x55))

        val store = newStore(name)
        val dao = FakeLlmUsageDao()
        val time = FixedTimeSource(now = millisAt("2026-11-30T10:00:00"))
        val guard = BudgetGuard(RoomUsageRepository(dao, time), store, time)

        // Khi tệp hỏng: fail-closed (ReadError -> Unavailable).
        assertEquals(BudgetState.ReadError, store.currentState())
        assertEquals(BudgetCheck.Unavailable, guard.check())

        // Người dùng xác nhận và lưu trần mới: tệp được khôi phục và BudgetGuard áp dụng ngay trần mới.
        store.save(BudgetLimits(dailyMicros = 500_000))
        assertEquals(BudgetState.Loaded(BudgetLimits(dailyMicros = 500_000)), store.currentState())
        assertEquals(BudgetCheck.Allowed, guard.check())

        dao.insert(usageRecord(at = millisAt("2026-11-30T10:05:00"), costMicros = 500_000))
        assertEquals(BudgetCheck.Exceeded(UsagePeriod.TODAY), guard.check())
    }

    @Test
    fun `recordClearedEntries merges by id and prunes expired entries`() = runBlocking {
        val store = newStore()
        val t1 = millisAt("2026-11-30T10:00:00")
        val t2 = millisAt("2026-11-30T11:00:00")
        val old = millisAt("2026-09-01T10:00:00")

        store.recordClearedEntries(
            entries = listOf(
                ClearedSpendEntry("old", old, 100_000),
                ClearedSpendEntry("u1", t1, 400_000),
            ),
            pruneBeforeMillis = millisAt("2026-10-01T00:00:00"),
        )
        // Ghi lại cùng id "u1" và thêm "u2": không bị trùng "u1".
        store.recordClearedEntries(
            entries = listOf(
                ClearedSpendEntry("u1", t1, 400_000),
                ClearedSpendEntry("u2", t2, 600_000),
            ),
            pruneBeforeMillis = millisAt("2026-10-01T00:00:00"),
        )

        val loaded = store.currentState() as BudgetState.Loaded
        assertEquals(2, loaded.clearedSpend.entries.size)
        assertEquals(1_000_000L, loaded.clearedSpend.microsFor(UsagePeriod.TODAY, t2, VIETNAM))
    }
}
