package com.lttbdd.socialagent.feature.analytics

import com.lttbdd.socialagent.data.analytics.GoalProgress

/** Lỗi kiểm tra đầu vào biểu mẫu tạo/sửa mục tiêu tăng trưởng (F7, #70). */
enum class GoalFormError {
    INVALID_TARGET,
    TARGET_TOO_LARGE,
    PAST_DEADLINE,
}

/** Mốc hạn hoàn thành gợi ý nhanh trong hộp thoại tạo mục tiêu. */
enum class GoalDeadlinePreset {
    THIS_WEEK,
    THIS_MONTH,
    CUSTOM,
}

/** Thông báo một lần hiển thị qua Snackbar trên màn Mục tiêu tăng trưởng. */
enum class GrowthGoalsMessage {
    CREATED,
    UPDATED,
    DELETED,
    SAVE_FAILED,
    DELETE_FAILED,
}

/** Trạng thái UI của màn hình Mục tiêu tăng trưởng. */
data class GrowthGoalsUiState(
    val goals: List<GoalProgress> = emptyList(),
    val isLoading: Boolean = true,
    val message: GrowthGoalsMessage? = null,
)
