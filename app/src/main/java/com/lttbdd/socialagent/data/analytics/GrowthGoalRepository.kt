package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ChannelType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn

/**
 * Kho dữ liệu kết hợp danh sách mục tiêu từ [GrowthGoalStore] với số liệu đồng bộ trong Room
 * ([MetricsDao], [PostDao]) để phát tiến độ tăng trưởng reactive (F7, #70).
 *
 * Tự động phát lại khi đồng hồ đi qua [GrowthGoal.deadlineMillis] và hỗ trợ kích hoạt làm mới
 * khi màn hình quay lại foreground thông qua [refreshTimeState].
 */
class GrowthGoalRepository(
    private val store: GrowthGoalStore,
    private val metricsDao: MetricsDao,
    private val postDao: PostDao,
    private val now: () -> Long = System::currentTimeMillis,
    private val computationDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val refreshTick = MutableStateFlow(0L)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeGoalProgress(): Flow<List<GoalProgress>> = store.observeGoals().flatMapLatest { goals ->
        if (goals.isEmpty()) {
            flowOf(emptyList())
        } else {
            val maxDeadline = goals.maxOf { it.deadlineMillis }
            val endExclusive = if (maxDeadline < Long.MAX_VALUE) maxDeadline + 1L else Long.MAX_VALUE
            combine(
                metricsDao.observeFollowerHistory(ChannelType.FACEBOOK),
                metricsDao.observeFollowerHistory(ChannelType.LINKEDIN),
                // Đọc toàn bộ snapshot từ mốc 0 tới hết hạn lớn nhất để có đủ snapshot baseline trước startMillis.
                metricsDao.observeBetween(0L, endExclusive),
                postDao.observeAll(),
                observeTimeTicks(goals),
            ) { fbFollowers, liFollowers, snapshotsUpToDeadline, posts, _ ->
                val followerMap = mapOf(
                    ChannelType.FACEBOOK to fbFollowers,
                    ChannelType.LINKEDIN to liFollowers,
                )
                GoalProgressCalculator.calculateAll(
                    goals = goals,
                    followerHistory = followerMap,
                    postMetricsSnapshots = snapshotsUpToDeadline,
                    posts = posts,
                    nowMillis = now(),
                )
            }
        }
    }.flowOn(computationDispatcher)

    /** Kích hoạt tính toán lại trạng thái quá hạn theo thời điểm hiện tại (ví dụ khi quay lại foreground). */
    fun refreshTimeState() {
        refreshTick.value += 1L
    }

    suspend fun saveGoal(goal: GrowthGoal) {
        store.upsert(goal)
    }

    suspend fun deleteGoal(goalId: String) {
        store.delete(goalId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeTimeTicks(goals: List<GrowthGoal>): Flow<Unit> =
        refreshTick.flatMapLatest {
            flow {
                emit(Unit)
                val deadlines = goals.asSequence()
                    .map { it.deadlineMillis }
                    .distinct()
                    .sorted()
                    .toList()
                for (deadline in deadlines) {
                    val remaining = deadline - now()
                    if (remaining >= 0L) {
                        val waitMillis = if (remaining == Long.MAX_VALUE) Long.MAX_VALUE else remaining + 1L
                        delay(waitMillis)
                        emit(Unit)
                    }
                }
            }
        }
}
