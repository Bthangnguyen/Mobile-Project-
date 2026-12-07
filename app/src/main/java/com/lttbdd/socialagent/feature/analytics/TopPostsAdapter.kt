package com.lttbdd.socialagent.feature.analytics

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.analytics.TopPostItem
import com.lttbdd.socialagent.databinding.ItemDashboardTopPostBinding
import java.text.NumberFormat
import java.util.Locale

/** Adapter hiển thị danh sách Top bài viết theo tương tác hoặc tỉ lệ tương tác (F7, Issue #48). */
internal class TopPostsAdapter : ListAdapter<TopPostItem, TopPostsAdapter.TopPostViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TopPostViewHolder {
        val binding = ItemDashboardTopPostBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return TopPostViewHolder(binding)
    }

    override fun onBindViewHolder(holder: TopPostViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class TopPostViewHolder(
        private val binding: ItemDashboardTopPostBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val context = binding.root.context
        private val numberFormat = NumberFormat.getIntegerInstance(Locale.getDefault())

        fun bind(item: TopPostItem) {
            binding.tvRank.text = context.getString(R.string.dashboard_top_post_rank_format, item.rank)
            val channelRes = if (item.channel == ChannelType.FACEBOOK) {
                R.string.compose_channel_facebook
            } else {
                R.string.compose_channel_linkedin
            }
            binding.tvChannel.setText(channelRes)
            val channelColorRes = if (item.channel == ChannelType.FACEBOOK) {
                R.color.brand_primary
            } else {
                R.color.brand_success
            }
            binding.tvChannel.setTextColor(ContextCompat.getColor(context, channelColorRes))

            binding.tvExcerpt.text = item.excerpt
                ?: context.getString(R.string.dashboard_top_post_fallback_title, item.remotePostId)

            binding.tvMetricsBreakdown.text = context.getString(
                R.string.dashboard_top_post_breakdown_format,
                numberFormat.format(item.likes),
                numberFormat.format(item.comments),
                numberFormat.format(item.shares),
            )

            val impressionsLabel = item.impressions?.let { numberFormat.format(it) }
                ?: context.getString(R.string.dashboard_value_unavailable)
            val rateLabel = item.engagementRatePercent?.let {
                context.getString(R.string.dashboard_rate_percent_format, it)
            } ?: context.getString(R.string.dashboard_value_unavailable)

            binding.tvEngagementMeta.text = context.getString(
                R.string.dashboard_top_post_meta_format,
                numberFormat.format(item.totalEngagement),
                impressionsLabel,
                rateLabel,
            )
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<TopPostItem>() {
        override fun areItemsTheSame(oldItem: TopPostItem, newItem: TopPostItem): Boolean =
            oldItem.channel == newItem.channel && oldItem.remotePostId == newItem.remotePostId

        override fun areContentsTheSame(oldItem: TopPostItem, newItem: TopPostItem): Boolean =
            oldItem == newItem
    }
}
