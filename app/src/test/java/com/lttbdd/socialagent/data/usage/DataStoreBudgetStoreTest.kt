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
        assertEquals(BudgetLimits(), newStore().current())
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
}
