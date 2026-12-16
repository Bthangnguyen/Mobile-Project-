package com.lttbdd.socialagent.feature.analytics

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.analytics.FollowerTargetMode
import com.lttbdd.socialagent.data.analytics.GoalChannelFilter
import com.lttbdd.socialagent.data.analytics.GoalMetricType
import com.lttbdd.socialagent.data.analytics.GoalStatus
import com.lttbdd.socialagent.data.analytics.GrowthGoal
import com.lttbdd.socialagent.data.analytics.GrowthGoalRepository
import com.lttbdd.socialagent.data.analytics.GrowthGoalStore
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class GrowthGoalsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val nowMillis = Instant.parse("2026-12-10T10:00:00Z").toEpochMilli()
    private val futureDeadline = Instant.parse("2026-12-20T23:59:59Z").toEpochMilli()
    private val pastDeadline = Instant.parse("2026-12-01T23:59:59Z").toEpochMilli()
    private val utc = ZoneId.of("UTC")

    private lateinit var db: AppDatabase
    private lateinit var store: FakeGrowthGoalStore
    private lateinit var metricsDao: MetricsDao
    private lateinit var postDao: PostDao
    private lateinit var viewModel: GrowthGoalsViewModel
    private var nextId = 1

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        store = FakeGrowthGoalStore()
        metricsDao = db.metricsDao()
        postDao = db.postDao()
        val repository = GrowthGoalRepository(
            store = store,
            metricsDao = metricsDao,
            postDao = postDao,
            now = { nowMillis },
            computationDispatcher = testDispatcher,
        )
        viewModel = GrowthGoalsViewModel(
            repository = repository,
            now = { nowMillis },
            zoneProvider = { utc },
            idGenerator = { "goal-${nextId++}" },
        )
    }

    @After
    fun tearDown() {
        if (db.isOpen) db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `form validation rejects zero negative non numeric too large and past deadline`() {
        assertEquals(GoalFormError.INVALID_TARGET, viewModel.validateInput("", futureDeadline))
        assertEquals(GoalFormError.INVALID_TARGET, viewModel.validateInput("abc", futureDeadline))
        assertEquals(GoalFormError.INVALID_TARGET, viewModel.validateInput("0", futureDeadline))
        assertEquals(GoalFormError.INVALID_TARGET, viewModel.validateInput("-15", futureDeadline))
        assertEquals(
            GoalFormError.TARGET_TOO_LARGE,
            viewModel.validateInput((GrowthGoalsViewModel.MAX_TARGET_VALUE + 1L).toString(), futureDeadline),
        )
        assertEquals(GoalFormError.PAST_DEADLINE, viewModel.validateInput("100", nowMillis))
        assertEquals(GoalFormError.PAST_DEADLINE, viewModel.validateInput("100", pastDeadline))
        assertNull(viewModel.validateInput("500", futureDeadline))
    }

    @Test
    fun `create edit and delete goal update uiState and emit messages`() = runTest(testDispatcher) {
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }

        val createError = viewModel.saveGoal(
            editingGoal = null,
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetInput = "500",
            startMillis = nowMillis,
            deadlineMillis = futureDeadline,
        )
        assertNull(createError)
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.goals.size)
        assertEquals(500L, viewModel.uiState.value.goals.first().targetValue)
        assertEquals(GrowthGoalsMessage.CREATED, viewModel.uiState.value.message)
        viewModel.onMessageShown()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.message)

        val createdGoal = viewModel.uiState.value.goals.first().goal
        val editError = viewModel.saveGoal(
            editingGoal = createdGoal,
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.ALL,
            targetInput = "800",
            startMillis = createdGoal.startMillis,
            deadlineMillis = futureDeadline,
        )
        assertNull(editError)
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.goals.size)
        assertEquals("goal-1", viewModel.uiState.value.goals.first().goal.id)
        assertEquals(800L, viewModel.uiState.value.goals.first().targetValue)
        assertEquals(GoalChannelFilter.ALL, viewModel.uiState.value.goals.first().goal.channelFilter)
        assertEquals(GrowthGoalsMessage.UPDATED, viewModel.uiState.value.message)

        viewModel.deleteGoal("goal-1")
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.goals.isEmpty())
        assertEquals(GrowthGoalsMessage.DELETED, viewModel.uiState.value.message)
        collectJob.cancel()
    }

    @Test
    fun `progress updates reactively when new metrics snapshots arrive`() = runTest(testDispatcher) {
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }

        viewModel.saveGoal(
            editingGoal = null,
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetInput = "1000",
            startMillis = nowMillis,
            deadlineMillis = futureDeadline,
        )
        advanceUntilIdle()

        assertEquals(0L, viewModel.uiState.value.goals.first().currentValue)
        assertEquals(GoalStatus.IN_PROGRESS, viewModel.uiState.value.goals.first().status)

        metricsDao.insertFollowers(
            FollowerSnapshotEntity(
                id = 0,
                channel = ChannelType.FACEBOOK,
                followers = 450,
                capturedAtMillis = nowMillis + 1_000L,
            ),
        )
        advanceUntilIdle()

        assertEquals(450L, viewModel.uiState.value.goals.first().currentValue)
        assertEquals(45, viewModel.uiState.value.goals.first().progressPercent)
        assertEquals(GoalStatus.IN_PROGRESS, viewModel.uiState.value.goals.first().status)

        metricsDao.insertFollowers(
            FollowerSnapshotEntity(
                id = 0,
                channel = ChannelType.FACEBOOK,
                followers = 1_200,
                capturedAtMillis = nowMillis + 2_000L,
            ),
        )
        advanceUntilIdle()

        assertEquals(1_200L, viewModel.uiState.value.goals.first().currentValue)
        assertEquals(100, viewModel.uiState.value.goals.first().progressPercent)
        assertEquals(GoalStatus.ACHIEVED, viewModel.uiState.value.goals.first().status)
        collectJob.cancel()
    }

    @Test
    fun `deadline presets return valid future windows`() {
        for (preset in GoalDeadlinePreset.entries) {
            val (start, end) = viewModel.periodForPreset(preset)
            assertTrue("Preset $preset should have start <= end", start <= end)
            assertTrue("Preset $preset should end in the future", end > nowMillis)
        }
    }

    @Test
    fun `engagement repository loads pre-period baseline snapshots to compute period delta`() = runTest(testDispatcher) {
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }

        // Snapshot trước kỳ: bài đã có 300 lượt tương tác.
        metricsDao.insert(
            MetricsSnapshotEntity(
                id = 0,
                channel = ChannelType.FACEBOOK,
                remotePostId = "fb_post_1",
                likes = 240,
                comments = 40,
                shares = 20,
                impressions = null,
                capturedAtMillis = nowMillis - 10_000L,
            ),
        )
        // Snapshot trong kỳ: bài tăng lên 320 lượt tương tác => chỉ tăng thêm 20.
        metricsDao.insert(
            MetricsSnapshotEntity(
                id = 0,
                channel = ChannelType.FACEBOOK,
                remotePostId = "fb_post_1",
                likes = 250,
                comments = 45,
                shares = 25,
                impressions = null,
                capturedAtMillis = nowMillis + 5_000L,
            ),
        )

        viewModel.saveGoal(
            editingGoal = null,
            metricType = GoalMetricType.ENGAGEMENT,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetInput = "100",
            startMillis = nowMillis,
            deadlineMillis = futureDeadline,
        )
        advanceUntilIdle()

        val progress = viewModel.uiState.value.goals.single()
        assertEquals(20L, progress.currentValue)
        assertEquals(20, progress.progressPercent)
        assertEquals(GoalStatus.IN_PROGRESS, progress.status)
        collectJob.cancel()
    }

    @Test
    fun `follower period gain mode is saved and tracks delta from baseline`() = runTest(testDispatcher) {
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }

        metricsDao.insertFollowers(
            FollowerSnapshotEntity(
                id = 0,
                channel = ChannelType.FACEBOOK,
                followers = 1_000,
                capturedAtMillis = nowMillis - 5_000L,
            ),
        )
        metricsDao.insertFollowers(
            FollowerSnapshotEntity(
                id = 0,
                channel = ChannelType.FACEBOOK,
                followers = 1_150,
                capturedAtMillis = nowMillis + 5_000L,
            ),
        )

        viewModel.saveGoal(
            editingGoal = null,
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetInput = "200",
            startMillis = nowMillis,
            deadlineMillis = futureDeadline,
            followerTargetMode = FollowerTargetMode.PERIOD_GAIN,
        )
        advanceUntilIdle()

        val progress = viewModel.uiState.value.goals.single()
        assertEquals(FollowerTargetMode.PERIOD_GAIN, progress.goal.followerTargetMode)
        assertEquals(150L, progress.currentValue)
        assertEquals(75, progress.progressPercent)
        assertEquals(GoalStatus.IN_PROGRESS, progress.status)
        collectJob.cancel()
    }

    @Test
    fun `status automatically transitions to overdue when clock passes deadline without new snapshots`() =
        runTest(testDispatcher) {
            val dynamicClock = { nowMillis + testScheduler.currentTime }
            val repo = GrowthGoalRepository(
                store = store,
                metricsDao = metricsDao,
                postDao = postDao,
                now = dynamicClock,
                computationDispatcher = testDispatcher,
            )
            val vm = GrowthGoalsViewModel(
                repository = repo,
                now = dynamicClock,
                zoneProvider = { utc },
                idGenerator = { "goal-time-1" },
            )
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.uiState.collect {}
            }

            vm.saveGoal(
                editingGoal = null,
                metricType = GoalMetricType.POST_COUNT,
                channelFilter = GoalChannelFilter.ALL,
                targetInput = "5",
                startMillis = nowMillis,
                deadlineMillis = nowMillis + 60_000L,
            )
            runCurrent()

            assertEquals(GoalStatus.IN_PROGRESS, vm.uiState.value.goals.single().status)

            // Không có snapshot hay chỉnh sửa mới; chỉ cần đồng hồ đi qua hạn 1 phút.
            advanceTimeBy(60_001L)
            runCurrent()

            assertEquals(GoalStatus.OVERDUE, vm.uiState.value.goals.single().status)
            collectJob.cancel()
        }

    @Test
    fun `refreshTimeState recomputes overdue status immediately when returning to foreground`() =
        runTest(testDispatcher) {
            var currentClock = nowMillis
            val repo = GrowthGoalRepository(
                store = store,
                metricsDao = metricsDao,
                postDao = postDao,
                now = { currentClock },
                computationDispatcher = testDispatcher,
            )
            val vm = GrowthGoalsViewModel(
                repository = repo,
                now = { currentClock },
                zoneProvider = { utc },
                idGenerator = { "goal-resume-1" },
            )
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.uiState.collect {}
            }

            vm.saveGoal(
                editingGoal = null,
                metricType = GoalMetricType.POST_COUNT,
                channelFilter = GoalChannelFilter.ALL,
                targetInput = "3",
                startMillis = nowMillis,
                deadlineMillis = nowMillis + 60_000L,
            )
            runCurrent()
            assertEquals(GoalStatus.IN_PROGRESS, vm.uiState.value.goals.single().status)

            // Mô phỏng đồng hồ hệ thống nhảy qua hạn trong lúc thiết bị ngủ, rồi màn hình quay lại foreground.
            currentClock = nowMillis + 120_000L
            vm.refreshTimeState()
            runCurrent()

            assertEquals(GoalStatus.OVERDUE, vm.uiState.value.goals.single().status)
            collectJob.cancel()
        }

    private class FakeGrowthGoalStore : GrowthGoalStore {
        private val state = MutableStateFlow<List<GrowthGoal>>(emptyList())

        override fun observeGoals(): Flow<List<GrowthGoal>> = state

        override suspend fun upsert(goal: GrowthGoal) {
            val updated = state.value.toMutableList()
            val idx = updated.indexOfFirst { it.id == goal.id }
            if (idx >= 0) updated[idx] = goal else updated.add(goal)
            state.value = updated
        }

        override suspend fun delete(goalId: String) {
            state.value = state.value.filterNot { it.id == goalId }
        }
    }
}
