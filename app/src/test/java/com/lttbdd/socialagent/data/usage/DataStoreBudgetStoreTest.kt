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
    fun `corrupted budget file reports ReadError instead of unlimited`() = runBlocking {
        val name = "budget_corrupt_${UUID.randomUUID()}"
        val file = context.preferencesDataStoreFile(name)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x7f, 0x00, 0x55))

        val store = newStore(name)

        assertEquals(BudgetState.ReadError, store.currentState())
    }

    @Test
    fun `recordClearedSpend accumulates within the same period and resets on a new day`() = runBlocking {
        val store = newStore()

        store.recordClearedSpend("2026-11-30", 400_000, "2026-11", 400_000)
        store.recordClearedSpend("2026-11-30", 600_000, "2026-11", 600_000)

        val sameDay = store.currentState() as BudgetState.Loaded
        assertEquals(1_000_000L, sameDay.clearedSpend.dailyMicros)
        assertEquals(1_000_000L, sameDay.clearedSpend.monthlyMicros)

        store.recordClearedSpend("2026-12-01", 250_000, "2026-12", 250_000)

        val nextMonth = store.currentState() as BudgetState.Loaded
        assertEquals(250_000L, nextMonth.clearedSpend.dailyMicros)
        assertEquals(250_000L, nextMonth.clearedSpend.monthlyMicros)
    }
}
