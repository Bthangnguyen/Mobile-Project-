package com.lttbdd.socialagent.feature.analytics

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.analytics.AnalyticsGroupKey
import com.lttbdd.socialagent.data.analytics.AnalyticsGroupStats
import com.lttbdd.socialagent.data.analytics.AnalyticsSection
import com.lttbdd.socialagent.data.analytics.AnalyticsSectionType
import com.lttbdd.socialagent.databinding.ItemPostAnalyticsGroupBinding
import com.lttbdd.socialagent.databinding.ItemPostAnalyticsSectionBinding
import java.text.NumberFormat

/** Một dòng của danh sách: tiêu đề khối hoặc một nhóm bài. */
sealed interface PostAnalyticsRow {
    data class Header(val type: AnalyticsSectionType) : PostAnalyticsRow

    data class Group(
        val section: AnalyticsSectionType,
        val stats: AnalyticsGroupStats,
        /** Tương tác trung bình cao nhất trong khối, làm mốc cho thanh so sánh. */
        val maxInSection: Double,
    ) : PostAnalyticsRow

    companion object {
        fun from(sections: List<AnalyticsSection>): List<PostAnalyticsRow> = sections.flatMap { section ->
            val max = section.groups.maxOfOrNull { it.avgEngagementPerPost } ?: 0.0
            listOf(Header(section.type)) + section.groups.map { Group(section.type, it, max) }
        }
    }
}

/** Danh sách nhóm của tab đang chọn (#67). */
class PostAnalyticsAdapter : ListAdapter<PostAnalyticsRow, RecyclerView.ViewHolder>(Diff) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is PostAnalyticsRow.Header -> TYPE_HEADER
        is PostAnalyticsRow.Group -> TYPE_GROUP
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderHolder(ItemPostAnalyticsSectionBinding.inflate(inflater, parent, false))
        } else {
            GroupHolder(ItemPostAnalyticsGroupBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is PostAnalyticsRow.Header -> (holder as HeaderHolder).bind(row)
            is PostAnalyticsRow.Group -> (holder as GroupHolder).bind(row)
        }
    }

    private class HeaderHolder(private val binding: ItemPostAnalyticsSectionBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(row: PostAnalyticsRow.Header) {
            binding.tvSectionTitle.setText(PostAnalyticsLabels.sectionRes(row.type))
            ViewCompat.setAccessibilityHeading(binding.tvSectionTitle, true)
        }
    }

    private class GroupHolder(private val binding: ItemPostAnalyticsGroupBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: PostAnalyticsRow.Group) {
            val context = binding.root.context
            val res = context.resources
            val stats = row.stats
            val label = (stats.key as? AnalyticsGroupKey.Topic)?.label
                ?: context.getString(PostAnalyticsLabels.groupRes(stats.key)!!)
            binding.tvGroupLabel.text = label

            val number = NumberFormat.getNumberInstance(res.configuration.locales[0]).apply {
                maximumFractionDigits = 1
            }
            val rate = stats.avgEngagementRatePercent
                ?.let { context.getString(R.string.post_analytics_rate_value, number.format(it)) }
                ?: context.getString(R.string.post_analytics_rate_unavailable)
            binding.tvGroupStats.text = context.getString(
                R.string.post_analytics_group_stats,
                res.getQuantityString(R.plurals.post_analytics_group_posts, stats.postCount, stats.postCount),
                number.format(stats.avgEngagementPerPost),
                rate,
            )
            binding.progressGroup.progress = PostAnalyticsLabels.barProgress(
                value = stats.avgEngagementPerPost,
                maxInSection = row.maxInSection,
                max = binding.progressGroup.max,
            )
            binding.tvGroupNotEnoughData.isVisible = !stats.hasEnoughData
            binding.tvGroupBest.isVisible = stats.isBest

            val card = binding.cardAnalyticsGroup
            card.strokeWidth = if (stats.isBest) (BEST_STROKE_DP * res.displayMetrics.density).toInt() else 0
            card.strokeColor = ContextCompat.getColor(context, R.color.brand_success)
            card.contentDescription = if (stats.isBest) {
                "${context.getString(R.string.post_analytics_best_description)}: $label. ${binding.tvGroupStats.text}"
            } else {
                null
            }
        }
    }

    private object Diff : DiffUtil.ItemCallback<PostAnalyticsRow>() {
        override fun areItemsTheSame(oldItem: PostAnalyticsRow, newItem: PostAnalyticsRow): Boolean = when {
            oldItem is PostAnalyticsRow.Header && newItem is PostAnalyticsRow.Header -> oldItem.type == newItem.type
            oldItem is PostAnalyticsRow.Group && newItem is PostAnalyticsRow.Group ->
                oldItem.section == newItem.section && oldItem.stats.key == newItem.stats.key
            else -> false
        }

        override fun areContentsTheSame(oldItem: PostAnalyticsRow, newItem: PostAnalyticsRow): Boolean =
            oldItem == newItem
    }

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_GROUP = 1
        const val BEST_STROKE_DP = 2f
    }
}
