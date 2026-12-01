package com.lttbdd.socialagent.feature.usage

import com.lttbdd.socialagent.data.usage.BudgetLimits
import com.lttbdd.socialagent.data.usage.ClearedBudgetSpend
import com.lttbdd.socialagent.data.usage.ClearedSpendEntry
import com.lttbdd.socialagent.data.usage.FakeBudgetStore
import com.lttbdd.socialagent.data.usage.FixedTimeSource
import com.lttbdd.socialagent.data.usage.MonthlyUsage
import com.lttbdd.socialagent.data.usage.UsageDashboard
import com.lttbdd.socialagent.data.usage.UsagePeriod
import com.lttbdd.socialagent.data.usage.UsageRepository
import com.lttbdd.socialagent.data.usage.UsageTotals
import com.lttbdd.socialagent.data.usage.millisAt
import java.io.IOException
import java.time.YearMonth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UsageViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository = FakeUsageRepository()
    private val budgetStore = FakeBudgetStore()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `starts loading then shows dashboard`() = runTest(dispatcher) {
        val viewModel = UsageViewModel(repository, budgetStore)
        assertTrue(viewModel.uiState.value.loading)

        viewModel.refresh()
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.loading)
        assertFalse(state.loadFailed)
        assertEquals(dashboard(calls = 2), state.dashboard)
    }

    @Test
    fun `new usage updates the screen while it is open`() = runTest(dispatcher) {
        val viewModel = UsageViewModel(repository, budgetStore)
        viewModel.refresh()
        advanceUntilIdle()

        repository.dashboards.value = dashboard(calls = 5)
        advanceUntilIdle()

        assertEquals(5, viewModel.uiState.value.dashboard?.today?.calls)
    }

    @Test
    fun `load failure shows error and refresh recovers`() = runTest(dispatcher) {
        repository.failLoad = true
        val viewModel = UsageViewModel(repository, budgetStore)
        viewModel.refresh()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.loadFailed)
        assertFalse(viewModel.uiState.value.loading)
        assertNull(viewModel.uiState.value.dashboard)

        repository.failLoad = false
        viewModel.refresh()
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.loadFailed)
        assertEquals(2, viewModel.uiState.value.dashboard?.today?.calls)
    }

    @Test
    fun `refresh restarts collection so day boundaries are recomputed`() = runTest(dispatcher) {
        val viewModel = UsageViewModel(repository, budgetStore)
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.refresh()
        advanceUntilIdle()

        assertEquals(2, repository.dashboardCollections)
        assertEquals(1, repository.activeCollections)
        // Đang có dữ liệu thì không hiện lại trạng thái tải toàn màn.
        assertFalse(viewModel.uiState.value.loading)
    }

    @Test
    fun `mode selection switches between days and months`() = runTest(dispatcher) {
        val viewModel = UsageViewModel(repository, budgetStore)
        assertEquals(UsageHistoryMode.DAY, viewModel.uiState.value.mode)

        viewModel.onModeSelected(UsageHistoryMode.MONTH)

        assertEquals(UsageHistoryMode.MONTH, viewModel.uiState.value.mode)
    }

    @Test
    fun `clear removes statistics and reports success`() = runTest(dispatcher) {
        val viewModel = UsageViewModel(repository, budgetStore)
        viewModel.refresh()
        advanceUntilIdle()

        viewModel.clear()
        assertTrue(viewModel.uiState.value.clearing)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.clearing)
        assertEquals(UsageMessage.CLEARED, state.message)
        assertEquals(1, repository.clearCount)
        assertTrue(state.dashboard?.isEmpty == true)
    }

    @Test
    fun `clear failure is reported and keeps data`() = runTest(dispatcher) {
        repository.failClear = true
        val viewModel = UsageViewModel(repository, budgetStore)
        viewModel.refresh()
        advanceUntilIdle()

        viewModel.clear()
        advanceUntilIdle()

        assertEquals(UsageMessage.CLEAR_FAILED, viewModel.uiState.value.message)
        assertFalse(viewModel.uiState.value.clearing)
        assertEquals(2, viewModel.uiState.value.dashboard?.today?.calls)
    }

    @Test
    fun `message is shown only once`() = runTest(dispatcher) {
        val viewModel = UsageViewModel(repository, budgetStore)
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.clear()
        advanceUntilIdle()
        assertEquals(UsageMessage.CLEARED, viewModel.uiState.value.message)

        viewModel.onMessageShown()

        // Fragment dựng lại sau khi xoay màn hình nhận state này: không còn thông báo để hiện lại.
        val state = viewModel.uiState.value
        assertNull(state.message)
        assertTrue(state.dashboard?.isEmpty == true)
        assertFalse(state.clearing)
    }

    @Test
    fun `second clear while clearing is ignored`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        repository.clearGate = gate
        val viewModel = UsageViewModel(repository, budgetStore)

        viewModel.clear()
        advanceUntilIdle()
        viewModel.clear()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, repository.clearCount)
    }

    @Test
    fun `shows saved caps and no budget status when caps are not set`() = runTest(dispatcher) {
        val viewModel = UsageViewModel(repository, budgetStore)
        viewModel.refresh()
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(BudgetLimits(), state.budget)
        assertNull(state.todayBudget)
        assertNull(state.monthBudget)
    }

    @Test
    fun `budget status follows usage and caps`() = runTest(dispatcher) {
        budgetStore.limits.value = BudgetLimits(dailyMicros = 1_000, monthlyMicros = 10_000)
        repository.dashboards.value = dashboard(calls = 1, costMicros = 800)
        val viewModel = UsageViewModel(repository, budgetStore)
        viewModel.refresh()
        advanceUntilIdle()

        assertEquals(BudgetLevel.WARNING, viewModel.uiState.value.todayBudget?.level)
        assertEquals(BudgetLevel.UNDER, viewModel.uiState.value.monthBudget?.level)

        repository.dashboards.value = dashboard(calls = 2, costMicros = 1_000)
        advanceUntilIdle()

        assertEquals(BudgetLevel.REACHED, viewModel.uiState.value.todayBudget?.level)
        assertEquals(1_000L, viewModel.uiState.value.todayBudget?.usedMicros)
    }

    @Test
    fun `unknown price calls are reported on the budget status`() = runTest(dispatcher) {
        budgetStore.limits.value = BudgetLimits(dailyMicros = 1_000)
        repository.dashboards.value = dashboard(calls = 3, costMicros = 100, unknownCostCalls = 2)
        val viewModel = UsageViewModel(repository, budgetStore)
        viewModel.refresh()
        advanceUntilIdle()

        val status = viewModel.uiState.value.todayBudget
        assertEquals(BudgetLevel.UNDER, status?.level)
        assertEquals(2, status?.unknownCostCalls)
    }

    @Test
    fun `saving valid caps stores them and reports success`() = runTest(dispatcher) {
        val viewModel = UsageViewModel(repository, budgetStore)
        advanceUntilIdle()

        viewModel.saveBudget("0,5", "")
        assertTrue(viewModel.uiState.value.savingBudget)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(BudgetLimits(dailyMicros = 500_000, monthlyMicros = null), budgetStore.limits.value)
        assertEquals(BudgetLimits(dailyMicros = 500_000), state.budget)
        assertEquals(UsageMessage.BUDGET_SAVED, state.message)
        assertFalse(state.savingBudget)
    }

    @Test
    fun `invalid cap marks the field and saves nothing`() = runTest(dispatcher) {
        budgetStore.limits.value = BudgetLimits(dailyMicros = 1_000)
        val viewModel = UsageViewModel(repository, budgetStore)
        advanceUntilIdle()

        viewModel.saveBudget("2", "-1")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.dailyInputInvalid)
        assertTrue(state.monthlyInputInvalid)
        assertEquals(0, budgetStore.saveCount)
        assertEquals(BudgetLimits(dailyMicros = 1_000), budgetStore.limits.value)
        assertNull(state.message)

        viewModel.saveBudget("2", "")
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.monthlyInputInvalid)
        assertEquals(BudgetLimits(dailyMicros = 2_000_000), budgetStore.limits.value)
    }

    @Test
    fun `save failure is reported and keeps old caps`() = runTest(dispatcher) {
        budgetStore.limits.value = BudgetLimits(dailyMicros = 1_000)
        budgetStore.failSave = IOException("disk")
        val viewModel = UsageViewModel(repository, budgetStore)
        advanceUntilIdle()

        viewModel.saveBudget("5", "")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(UsageMessage.BUDGET_SAVE_FAILED, state.message)
        assertFalse(state.savingBudget)
        assertEquals(BudgetLimits(dailyMicros = 1_000), state.budget)
    }

    @Test
    fun `read error from budget store sets budgetReadFailed and clears budget`() = runTest(dispatcher) {
        budgetStore.readFailed.value = true
        val viewModel = UsageViewModel(repository, budgetStore)
        runCurrent()

        val state = viewModel.uiState.value
        assertTrue(state.budgetReadFailed)
        assertNull(state.budget)
    }

    @Test
    fun `cleared spend keeps today budget status reached after clearing statistics`() = runTest(dispatcher) {
        val time = FixedTimeSource(now = millisAt("2026-11-30T14:00:00"))
        budgetStore.limits.value = BudgetLimits(dailyMicros = 1_000)
        budgetStore.clearedSpend.value = ClearedBudgetSpend(
            listOf(ClearedSpendEntry("u1", millisAt("2026-11-30T10:00:00"), 1_000)),
        )
        repository.dashboards.value = dashboard(calls = 0, costMicros = 0)
        val viewModel = UsageViewModel(repository, budgetStore, time)
        viewModel.refresh()
        runCurrent()

        val status = viewModel.uiState.value.todayBudget
        assertEquals(BudgetLevel.REACHED, status?.level)
        assertEquals(1_000L, status?.usedMicros)
    }

    @Test
    fun `midnight boundary automatically refreshes dashboard and budget status while screen stays open`() = runTest(dispatcher) {
        // 23:59:59 ngày 30/11 — còn đúng 1 giây là sang 00:00:00 ngày 01/12.
        val time = FixedTimeSource(now = millisAt("2026-11-30T23:59:59"))
        budgetStore.limits.value = BudgetLimits(dailyMicros = 1_000)
        budgetStore.clearedSpend.value = ClearedBudgetSpend(
            listOf(ClearedSpendEntry("u1", millisAt("2026-11-30T10:00:00"), 1_000)),
        )
        repository.dashboards.value = dashboard(calls = 0, costMicros = 0)
        val viewModel = UsageViewModel(repository, budgetStore, time)
        viewModel.refresh()
        runCurrent()

        assertEquals(1, repository.dashboardCollections)
        assertEquals(BudgetLevel.REACHED, viewModel.uiState.value.todayBudget?.level)

        // Qua nửa đêm mà màn hình vẫn mở: ViewModel phải tự gọi refresh() và cập nhật trạng thái ngày mới.
        time.now = millisAt("2026-12-01T00:00:00")
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(2, repository.dashboardCollections)
        assertEquals(BudgetLevel.UNDER, viewModel.uiState.value.todayBudget?.level)
        assertEquals(0L, viewModel.uiState.value.todayBudget?.usedMicros)
    }

    private class FakeUsageRepository : UsageRepository {
        val dashboards = MutableStateFlow<UsageDashboard?>(dashboard(calls = 2))
        var failLoad = false
        var failClear = false
        var clearGate: CompletableDeferred<Unit>? = null
        var clearCount = 0
        var dashboardCollections = 0
        var activeCollections = 0

        override fun summary(period: UsagePeriod): Flow<UsageTotals> =
            dashboards.filterNotNull().map { if (period == UsagePeriod.TODAY) it.today else it.thisMonth }

        override fun dashboard(): Flow<UsageDashboard> = flow {
            dashboardCollections++
            activeCollections++
            try {
                if (failLoad) throw IOException("db")
                dashboards.filterNotNull().collect { emit(it) }
            } finally {
                activeCollections--
            }
        }

        override suspend fun clear() {
            clearCount++
            clearGate?.await()
            if (failClear) throw IOException("db")
            dashboards.value = dashboard(calls = 0)
        }
    }

    private companion object {
        fun dashboard(calls: Int, costMicros: Long = 0, unknownCostCalls: Int = 0): UsageDashboard {
            val totals = UsageTotals(
                calls = calls,
                inputTokens = calls * 10L,
                outputTokens = calls * 5L,
                knownCostMicros = costMicros,
                unknownCostCalls = unknownCostCalls,
            )
            return UsageDashboard(
                today = totals,
                thisMonth = totals,
                days = emptyList(),
                months = if (calls == 0) emptyList() else listOf(MonthlyUsage(YearMonth.of(2026, 11), totals)),
                breakdown = emptyList(),
            )
        }
    }
}
