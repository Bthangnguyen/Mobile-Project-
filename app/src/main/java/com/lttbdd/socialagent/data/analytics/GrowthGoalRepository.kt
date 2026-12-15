package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ChannelType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/**
 * Kho dữ liệu kết hợp danh sách mục tiêu từ [GrowthGoalStore] với số liệu đồng bộ trong Room
 * ([MetricsDao], [PostDao]) để phát tiến độ tăng trưởng reactive (F7, #70).
 */
class GrowthGoalRepository(
    private val store: GrowthGoalStore,
    private val metricsDao: MetricsDao,
    private val postDao: PostDao,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeGoalProgress(): Flow<List<GoalProgress>> = store.observeGoals().flatMapLatest { goals ->
        if (goals.isEmpty()) {
            flowOf(emptyList())
        } else {
            val minStart = goals.minOf { it.startMillis }
            val maxDeadline = goals.maxOf { it.deadlineMillis }
            val endExclusive = if (maxDeadline < Long.MAX_VALUE) maxDeadline + 1L else Long.MAX_VALUE
            combine(
                metricsDao.observeFollowerHistory(ChannelType.FACEBOOK),
                metricsDao.observeFollowerHistory(ChannelType.LINKEDIN),
                metricsDao.observeBetween(minStart, endExclusive),
                metricsDao.observeLatestPerPost(),
                postDao.observeAll(),
            ) { fbFollowers, liFollowers, periodSnapshots, latestSnapshots, posts ->
                val followerMap = mapOf(
                    ChannelType.FACEBOOK to fbFollowers,
                    ChannelType.LINKEDIN to liFollowers,
                )
                val mergedSnapshots = if (periodSnapshots.isEmpty()) {
                    latestSnapshots
                } else if (latestSnapshots.isEmpty()) {
                    periodSnapshots
                } else {
                    periodSnapshots + latestSnapshots
                }
                GoalProgressCalculator.calculateAll(
                    goals = goals,
                    followerHistory = followerMap,
                    postMetricsSnapshots = mergedSnapshots,
                    posts = posts,
                    nowMillis = now(),
                )
            }
        }
    }

    suspend fun saveGoal(goal: GrowthGoal) {
        store.upsert(goal)
    }

    suspend fun deleteGoal(goalId: String) {
        store.delete(goalId)
    }
}
