package com.lttbdd.socialagent.feature.analytics

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.ColorRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.analytics.FollowerTargetMode
import com.lttbdd.socialagent.data.analytics.GoalChannelFilter
import com.lttbdd.socialagent.data.analytics.GoalMetricType
import com.lttbdd.socialagent.data.analytics.GoalProgress
import com.lttbdd.socialagent.data.analytics.GoalStatus
import com.lttbdd.socialagent.data.analytics.GrowthGoal
import com.lttbdd.socialagent.databinding.ItemGrowthGoalBinding
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Adapter hiển thị từng thẻ mục tiêu tăng trưởng kèm thanh tiến độ và trạng thái (F7, #70). */
class GrowthGoalsAdapter(
    private val locale: Locale,
    private val onEdit: (GrowthGoal) -> Unit,
    private val onDelete: (GrowthGoal) -> Unit,
) : ListAdapter<GoalProgress, GrowthGoalsAdapter.ViewHolder>(DiffCallback) {

    private val numberFormat: NumberFormat = NumberFormat.getIntegerInstance(locale)
    private val dateFormatter: DateTimeFormatter =
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemGrowthGoalBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(
        private val binding: ItemGrowthGoalBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: GoalProgress) {
            val context = binding.root.context
            val metricLabel = context.getString(metricLabelRes(item.goal))
            val channelLabel = context.getString(channelLabelRes(item.goal.channelFilter))

            binding.goalTitle.text = context.getString(
                R.string.growth_goals_item_title,
                metricLabel,
                channelLabel,
            )
            val progressSummaryRes = if (
                item.goal.metricType == GoalMetricType.FOLLOWER &&
                item.goal.followerTargetMode == FollowerTargetMode.PERIOD_GAIN
            ) {
                R.string.growth_goals_progress_gain_summary
            } else {
                R.string.growth_goals_progress_summary
            }
            binding.goalProgressText.text = context.getString(
                progressSummaryRes,
                numberFormat.format(item.currentValue),
                numberFormat.format(item.targetValue),
                item.progressPercent,
            )
            binding.goalProgressBar.progress = item.progressPercent

            val statusColor = ContextCompat.getColor(context, statusColorRes(item.status))
            binding.goalStatusChip.setText(statusLabelRes(item.status))
            binding.goalStatusChip.setTextColor(statusColor)
            binding.goalStatusChip.chipStrokeColor = ColorStateList.valueOf(statusColor)
            binding.goalProgressBar.setIndicatorColor(statusColor)

            val deadlineDate = Instant.ofEpochMilli(item.goal.deadlineMillis)
                .atZone(ZoneId.systemDefault())
                .toLocalDate()
            binding.goalDeadlineText.text = context.getString(
                R.string.growth_goals_deadline_label,
                dateFormatter.format(deadlineDate),
            )

            binding.editGoalButton.setOnClickListener { onEdit(item.goal) }
            binding.deleteGoalButton.setOnClickListener { onDelete(item.goal) }
        }
    }

    @StringRes
    private fun metricLabelRes(goal: GrowthGoal): Int = when (goal.metricType) {
        GoalMetricType.FOLLOWER -> when (goal.followerTargetMode) {
            FollowerTargetMode.TOTAL_MILESTONE -> R.string.growth_goals_metric_follower
            FollowerTargetMode.PERIOD_GAIN -> R.string.growth_goals_metric_follower_gain
        }
        GoalMetricType.ENGAGEMENT -> R.string.growth_goals_metric_engagement
        GoalMetricType.POST_COUNT -> R.string.growth_goals_metric_post_count
    }

    @StringRes
    private fun channelLabelRes(filter: GoalChannelFilter): Int = when (filter) {
        GoalChannelFilter.ALL -> R.string.growth_goals_channel_all
        GoalChannelFilter.FACEBOOK -> R.string.growth_goals_channel_facebook
        GoalChannelFilter.LINKEDIN -> R.string.growth_goals_channel_linkedin
    }

    @StringRes
    private fun statusLabelRes(status: GoalStatus): Int = when (status) {
        GoalStatus.IN_PROGRESS -> R.string.growth_goals_status_in_progress
        GoalStatus.ACHIEVED -> R.string.growth_goals_status_achieved
        GoalStatus.OVERDUE -> R.string.growth_goals_status_overdue
    }

    @ColorRes
    private fun statusColorRes(status: GoalStatus): Int = when (status) {
        GoalStatus.IN_PROGRESS -> R.color.brand_info
        GoalStatus.ACHIEVED -> R.color.brand_success
        GoalStatus.OVERDUE -> R.color.brand_error
    }

    private object DiffCallback : DiffUtil.ItemCallback<GoalProgress>() {
        override fun areItemsTheSame(oldItem: GoalProgress, newItem: GoalProgress): Boolean =
            oldItem.goal.id == newItem.goal.id

        override fun areContentsTheSame(oldItem: GoalProgress, newItem: GoalProgress): Boolean =
            oldItem == newItem
    }
}
