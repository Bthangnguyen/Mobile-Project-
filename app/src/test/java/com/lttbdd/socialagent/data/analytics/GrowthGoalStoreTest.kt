package com.lttbdd.socialagent.data.analytics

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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Kiểm thử lưu bền vững mục tiêu tăng trưởng trên DataStore Preferences qua Robolectric (#70). */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class GrowthGoalStoreTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun newStore(name: String = "growth_goals_${UUID.randomUUID()}") = DataStoreGrowthGoalStore(
        PreferenceDataStoreFactory.create(
            corruptionHandler = growthGoalsCorruptionHandler(),
            scope = scope,
            produceFile = { context.preferencesDataStoreFile(name) },
        ),
    )

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `empty list by default`() = runBlocking {
        assertEquals(emptyList<GrowthGoal>(), newStore().observeGoals().first())
    }

    @Test
    fun `upsert creates and updates goal by id`() = runBlocking {
        val store = newStore()
        val initial = GrowthGoal(
            id = "goal-1",
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetValue = 500L,
            startMillis = 1_000L,
            deadlineMillis = 5_000L,
        )
        val updated = initial.copy(targetValue = 1_000L, channelFilter = GoalChannelFilter.ALL)

        store.upsert(initial)
        assertEquals(listOf(initial), store.observeGoals().first())

        store.upsert(updated)
        assertEquals(listOf(updated), store.observeGoals().first())
    }

    @Test
    fun `delete removes only matching goal`() = runBlocking {
        val store = newStore()
        val firstGoal = GrowthGoal("g1", GoalMetricType.FOLLOWER, GoalChannelFilter.ALL, 200L, 1_000L, 9_000L)
        val secondGoal = GrowthGoal("g2", GoalMetricType.POST_COUNT, GoalChannelFilter.LINKEDIN, 10L, 1_000L, 9_000L)

        store.upsert(firstGoal)
        store.upsert(secondGoal)
        store.delete("g1")

        assertEquals(listOf(secondGoal), store.observeGoals().first())

        store.delete("g2")
        assertEquals(emptyList<GrowthGoal>(), store.observeGoals().first())
    }

    @Test
    fun `corrupted datastore file recovers to empty list and accepts new goals`() = runBlocking {
        val name = "growth_goals_corrupt_${UUID.randomUUID()}"
        val file = context.preferencesDataStoreFile(name)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x7f, 0x00, 0x55))

        val store = newStore(name)
        assertEquals(emptyList<GrowthGoal>(), store.observeGoals().first())

        val recoveredGoal = GrowthGoal("g3", GoalMetricType.ENGAGEMENT, GoalChannelFilter.ALL, 300L, 1_000L, 9_000L)
        store.upsert(recoveredGoal)
        assertEquals(listOf(recoveredGoal), store.observeGoals().first())
    }

    @Test
    fun `persists follower target mode including period gain`() = runBlocking {
        val store = newStore()
        val gainGoal = GrowthGoal(
            id = "gain-1",
            metricType = GoalMetricType.FOLLOWER,
            channelFilter = GoalChannelFilter.FACEBOOK,
            targetValue = 200L,
            startMillis = 1_000L,
            deadlineMillis = 9_000L,
            followerTargetMode = FollowerTargetMode.PERIOD_GAIN,
        )

        store.upsert(gainGoal)
        assertEquals(listOf(gainGoal), store.observeGoals().first())
    }
}
