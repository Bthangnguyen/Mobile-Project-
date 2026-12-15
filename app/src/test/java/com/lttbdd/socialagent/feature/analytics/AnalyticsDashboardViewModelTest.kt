package com.lttbdd.socialagent.feature.analytics

import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import com.lttbdd.socialagent.data.analytics.AnalyticsDashboardRepository
import com.lttbdd.socialagent.data.analytics.DashboardPeriod
import com.lttbdd.socialagent.data.analytics.DashboardRefreshOutcome
import com.lttbdd.socialagent.data.analytics.DashboardSnapshot
import com.lttbdd.socialagent.data.analytics.FollowerPoint
import com.lttbdd.socialagent.data.analytics.TopPostSort
import com.lttbdd.socialagent.data.analytics.TrackedPostSnapshot
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AnalyticsDashboardViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val utc = ZoneOffset.UTC
    private val nowMillis = LocalDate.of(2026, 12, 7).atStartOfDay(utc).toInstant().toEpochMilli()
    private lateinit var fakeRepository: FakeDashboardRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeRepository = FakeDashboardRepository()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel() = AnalyticsDashboardViewModel(
        repository = fakeRepository,
        now = { nowMillis },
        zoneId = utc,
    )

    @Test
    fun `observes snapshot and updates charts, top posts, and comparison when filters change`() = runTest {
        val fbMetrics = PostMetrics(ChannelType.FACEBOOK, "fb-1", 50, 10, 5, 1_000, nowMillis) // 65, 6.5%
        val liMetrics = PostMetrics(ChannelType.LINKEDIN, "li-1", 20, 5, 5, 200, nowMillis) // 30, 15%
        fakeRepository.snapshotFlow.value = DashboardSnapshot(
            followerHistory = mapOf(
                ChannelType.FACEBOOK to listOf(FollowerPoint(ChannelType.FACEBOOK, 1_200, nowMillis)),
                ChannelType.LINKEDIN to listOf(FollowerPoint(ChannelType.LINKEDIN, 800, nowMillis)),
            ),
            trackedPosts = listOf(
                TrackedPostSnapshot(ChannelType.FACEBOOK, "fb-1", "FB Post", null, nowMillis, fbMetrics, listOf(fbMetrics)),
                TrackedPostSnapshot(ChannelType.LINKEDIN, "li-1", "LI Post", null, nowMillis, liMetrics, listOf(liMetrics)),
            ),
            publishedPostCountByChannel = mapOf(ChannelType.FACEBOOK to 1, ChannelType.LINKEDIN to 1),
            connectedChannels = setOf(ChannelType.FACEBOOK, ChannelType.LINKEDIN),
        )

        val viewModel = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect() }
        advanceUntilIdle()

        val initial = viewModel.uiState.value
        assertFalse(initial.isLoading)
        assertFalse(initial.isEmpty)
        assertEquals(2_000L, initial.summary.totalFollowers)
        assertEquals(8, initial.weeklyEngagement.size)
        assertEquals(listOf("fb-1", "li-1"), initial.topPosts.map { it.remotePostId })
        assertEquals(2, initial.channelComparisons.size)

        // Đổi tiêu chí sắp xếp sang tỉ lệ tương tác -> LI (15%) lên trước FB (6.5%)
        viewModel.onTopPostSortSelected(TopPostSort.BY_ENGAGEMENT_RATE)
        advanceUntilIdle()
        assertEquals(listOf("li-1", "fb-1"), viewModel.uiState.value.topPosts.map { it.remotePostId })

        // Đổi khoảng thời gian sang 12 tuần và lọc riêng LinkedIn
        viewModel.onPeriodSelected(DashboardPeriod.LAST_12_WEEKS)
        viewModel.onChannelFilterSelected(ChannelType.LINKEDIN)
        advanceUntilIdle()

        val filtered = viewModel.uiState.value
        assertEquals(12, filtered.weeklyEngagement.size)
        assertEquals(800L, filtered.summary.totalFollowers)
        assertEquals(listOf("li-1"), filtered.topPosts.map { it.remotePostId })
    }

    @Test
    fun `refresh blocks duplicate taps while running and emits appropriate message without clearing data`() = runTest {
        val gate = CompletableDeferred<DashboardRefreshOutcome>()
        var calls = 0
        fakeRepository.onRefresh = {
            calls++
            gate.await()
        }
        fakeRepository.snapshotFlow.value = DashboardSnapshot(
            followerHistory = mapOf(
                ChannelType.FACEBOOK to listOf(FollowerPoint(ChannelType.FACEBOOK, 900, nowMillis)),
            ),
        )

        val viewModel = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect() }
        advanceUntilIdle()

        viewModel.onRefresh()
        runCurrent()
        assertTrue(viewModel.uiState.value.isRefreshing)

        // Bấm lặp trong khi đang làm mới phải bị bỏ qua
        viewModel.onRefresh()
        runCurrent()
        assertEquals(1, calls)

        gate.complete(DashboardRefreshOutcome.SYNC_QUEUED)
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.isRefreshing)
        assertEquals(900L, viewModel.uiState.value.summary.totalFollowers)
        assertEquals(
            AnalyticsDashboardEvent.ShowMessage(R.string.dashboard_refresh_queued),
            viewModel.events.first(),
        )
    }

    @Test
    fun `refresh maps NO_CONNECTED_CHANNELS and DEMO_MODE to specific snackbar messages`() = runTest {
        fakeRepository.snapshotFlow.value = DashboardSnapshot(
            followerHistory = mapOf(
                ChannelType.FACEBOOK to listOf(FollowerPoint(ChannelType.FACEBOOK, 500, nowMillis)),
            ),
        )
        val viewModel = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect() }
        advanceUntilIdle()

        fakeRepository.onRefresh = { DashboardRefreshOutcome.NO_CONNECTED_CHANNELS }
        viewModel.onRefresh()
        advanceUntilIdle()
        assertEquals(
            AnalyticsDashboardEvent.ShowMessage(R.string.dashboard_refresh_no_channels),
            viewModel.events.first(),
        )

        fakeRepository.onRefresh = { DashboardRefreshOutcome.DEMO_MODE }
        viewModel.onRefresh()
        advanceUntilIdle()
        assertEquals(
            AnalyticsDashboardEvent.ShowMessage(R.string.dashboard_refresh_demo_mode),
            viewModel.events.first(),
        )
        assertEquals(500L, viewModel.uiState.value.summary.totalFollowers)
    }

    @Test
    fun `refresh failure emits friendly error message and keeps previously saved dashboard data`() = runTest {
        fakeRepository.snapshotFlow.value = DashboardSnapshot(
            followerHistory = mapOf(
                ChannelType.LINKEDIN to listOf(FollowerPoint(ChannelType.LINKEDIN, 350, nowMillis)),
            ),
        )
        fakeRepository.onRefresh = { throw IllegalStateException("Token secret xyz") }

        val viewModel = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect() }
        advanceUntilIdle()

        viewModel.onRefresh()
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.isRefreshing)
        assertEquals(350L, viewModel.uiState.value.summary.totalFollowers)
        assertEquals(
            AnalyticsDashboardEvent.ShowMessage(R.string.dashboard_refresh_failed),
            viewModel.events.first(),
        )
    }

    private class FakeDashboardRepository : AnalyticsDashboardRepository {
        val snapshotFlow = MutableStateFlow(DashboardSnapshot())
        var onRefresh: suspend () -> DashboardRefreshOutcome = { DashboardRefreshOutcome.SYNC_QUEUED }

        override fun observeDashboard(): Flow<DashboardSnapshot> = snapshotFlow
        override suspend fun refresh(): DashboardRefreshOutcome = onRefresh()
    }
}
