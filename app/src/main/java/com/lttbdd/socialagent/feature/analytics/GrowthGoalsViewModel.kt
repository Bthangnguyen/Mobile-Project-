package com.lttbdd.socialagent.feature.analytics

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.data.analytics.FollowerTargetMode
import com.lttbdd.socialagent.data.analytics.GoalChannelFilter
import com.lttbdd.socialagent.data.analytics.GoalMetricType
import com.lttbdd.socialagent.data.analytics.GrowthGoal
import com.lttbdd.socialagent.data.analytics.GrowthGoalRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * ViewModel quản lý danh sách mục tiêu tăng trưởng, kiểm tra đầu vào và cập nhật tiến độ reactive
 * từ dữ liệu offline trong Room (F7, #70).
 */
@HiltViewModel
class GrowthGoalsViewModel internal constructor(
    private val repository: GrowthGoalRepository,
    private val now: () -> Long,
    private val zoneProvider: () -> ZoneId,
    private val idGenerator: () -> String,
) : ViewModel() {

    @Inject
    constructor(repository: GrowthGoalRepository) : this(
        repository = repository,
        now = System::currentTimeMillis,
        zoneProvider = ZoneId::systemDefault,
        idGenerator = { UUID.randomUUID().toString() },
    )

    private val message = MutableStateFlow<GrowthGoalsMessage?>(null)

    val uiState: StateFlow<GrowthGoalsUiState> = combine(
        repository.observeGoalProgress(),
        message,
    ) { goals, currentMessage ->
        GrowthGoalsUiState(
            goals = goals,
            isLoading = false,
            message = currentMessage,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = GrowthGoalsUiState(isLoading = true),
    )

    /**
     * Kiểm tra đầu vào và lưu mục tiêu mới hoặc cập nhật mục tiêu hiện có.
     * Trả về `null` nếu hợp lệ (đã gửi lệnh lưu), hoặc [GoalFormError] nếu cần người dùng sửa lại.
     */
    fun saveGoal(
        editingGoal: GrowthGoal?,
        metricType: GoalMetricType,
        channelFilter: GoalChannelFilter,
        targetInput: String,
        startMillis: Long,
        deadlineMillis: Long,
        followerTargetMode: FollowerTargetMode = FollowerTargetMode.TOTAL_MILESTONE,
    ): GoalFormError? {
        val error = validateInput(targetInput = targetInput, deadlineMillis = deadlineMillis)
        if (error != null) return error

        val targetValue = targetInput.trim().toLong()
        val effectiveStart = minOf(startMillis, deadlineMillis)
        val effectiveFollowerMode = if (metricType == GoalMetricType.FOLLOWER) {
            followerTargetMode
        } else {
            FollowerTargetMode.TOTAL_MILESTONE
        }
        val goal = GrowthGoal(
            id = editingGoal?.id ?: idGenerator(),
            metricType = metricType,
            channelFilter = channelFilter,
            targetValue = targetValue,
            startMillis = effectiveStart,
            deadlineMillis = deadlineMillis,
            followerTargetMode = effectiveFollowerMode,
        )
        viewModelScope.launch {
            try {
                repository.saveGoal(goal)
                message.value = if (editingGoal == null) {
                    GrowthGoalsMessage.CREATED
                } else {
                    GrowthGoalsMessage.UPDATED
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message.value = GrowthGoalsMessage.SAVE_FAILED
            }
        }
        return null
    }

    fun deleteGoal(goalId: String) {
        viewModelScope.launch {
            try {
                repository.deleteGoal(goalId)
                message.value = GrowthGoalsMessage.DELETED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message.value = GrowthGoalsMessage.DELETE_FAILED
            }
        }
    }

    fun onMessageShown() {
        message.value = null
    }

    /** Làm mới trạng thái quá hạn theo thời điểm hiện tại khi màn hình quay lại foreground. */
    fun refreshTimeState() {
        repository.refreshTimeState()
    }

    /** Kiểm tra tính hợp lệ của giá trị mục tiêu và hạn hoàn thành. */
    fun validateInput(targetInput: String, deadlineMillis: Long): GoalFormError? {
        val parsed = targetInput.trim().toLongOrNull() ?: return GoalFormError.INVALID_TARGET
        if (parsed <= 0L) return GoalFormError.INVALID_TARGET
        if (parsed > MAX_TARGET_VALUE) return GoalFormError.TARGET_TOO_LARGE
        if (deadlineMillis <= now()) return GoalFormError.PAST_DEADLINE
        return null
    }

    /** Tính khoảng `[startMillis, deadlineMillis]` mặc định cho mốc gợi ý nhanh. */
    fun periodForPreset(preset: GoalDeadlinePreset): Pair<Long, Long> {
        val zone = zoneProvider()
        val today = Instant.ofEpochMilli(now()).atZone(zone).toLocalDate()
        return when (preset) {
            GoalDeadlinePreset.THIS_WEEK -> {
                val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                val weekEnd = weekStart.plusDays(6)
                startOfDayMillis(weekStart, zone) to endOfDayMillis(weekEnd, zone)
            }
            GoalDeadlinePreset.THIS_MONTH -> {
                val monthStart = today.withDayOfMonth(1)
                val monthEnd = today.with(TemporalAdjusters.lastDayOfMonth())
                startOfDayMillis(monthStart, zone) to endOfDayMillis(monthEnd, zone)
            }
            GoalDeadlinePreset.CUSTOM -> {
                startOfDayMillis(today, zone) to endOfDayMillis(today.plusDays(7), zone)
            }
        }
    }

    /** Chuyển ngày đích (UTC midnight từ MaterialDatePicker) sang cuối ngày theo múi giờ hiện tại. */
    fun endOfUtcSelectedDateMillis(utcDateMillis: Long): Long {
        val selectedDate = Instant.ofEpochMilli(utcDateMillis).atZone(ZoneId.of("UTC")).toLocalDate()
        return endOfDayMillis(selectedDate, zoneProvider())
    }

    fun startOfTodayMillis(): Long {
        val zone = zoneProvider()
        val today = Instant.ofEpochMilli(now()).atZone(zone).toLocalDate()
        return startOfDayMillis(today, zone)
    }

    private fun startOfDayMillis(date: LocalDate, zone: ZoneId): Long =
        date.atStartOfDay(zone).toInstant().toEpochMilli()

    private fun endOfDayMillis(date: LocalDate, zone: ZoneId): Long =
        date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L

    companion object {
        /** Giới hạn trên hợp lý để tránh tràn số khi tính phần trăm tiến độ. */
        const val MAX_TARGET_VALUE: Long = 100_000_000L
    }
}
