package com.lttbdd.socialagent.feature.analytics

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.ui.components.AppSnackbar
import com.lttbdd.socialagent.data.analytics.ChannelComparisonItem
import com.lttbdd.socialagent.data.analytics.DashboardPeriod
import com.lttbdd.socialagent.data.analytics.TopPostSort
import com.lttbdd.socialagent.databinding.FragmentAnalyticsDashboardBinding
import com.lttbdd.socialagent.databinding.ItemDashboardChannelCompareBinding
import dagger.hilt.android.AndroidEntryPoint
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * Màn hình Dashboard theo dõi tăng trưởng (F7, Issue #48):
 * follower theo thời gian, tương tác theo tuần, top bài viết và so sánh Facebook Page vs LinkedIn.
 */
@AndroidEntryPoint
class AnalyticsDashboardFragment : Fragment() {

    private var _binding: FragmentAnalyticsDashboardBinding? = null
    private val binding get() = _binding!!

    private val viewModel: AnalyticsDashboardViewModel by viewModels()
    private var topPostsAdapter: TopPostsAdapter? = null
    private var rendering = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentAnalyticsDashboardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupAccessibilityHeadings()
        setupEmptyStates()
        setupRecyclerView()
        setupListeners()
        observeViewModel()
    }

    private fun setupAccessibilityHeadings() {
        listOf(
            binding.tvDashboardTitle,
            binding.tvFollowersSectionTitle,
            binding.tvWeeklySectionTitle,
            binding.tvTopPostsTitle,
            binding.tvComparisonTitle,
        ).forEach { ViewCompat.setAccessibilityHeading(it, true) }
    }

    private fun setupEmptyStates() {
        binding.emptyStateNoData.setContent(
            title = getString(R.string.dashboard_empty_title),
            message = getString(R.string.dashboard_empty_message),
        )
        binding.emptyStateError.setContent(
            title = getString(R.string.dashboard_error_title),
            message = getString(R.string.dashboard_error_message),
        )
    }

    private fun setupRecyclerView() {
        val adapter = TopPostsAdapter()
        topPostsAdapter = adapter
        binding.rvTopPosts.layoutManager = LinearLayoutManager(requireContext())
        binding.rvTopPosts.adapter = adapter
    }

    private fun setupListeners() {
        binding.swipeRefreshDashboard.setOnRefreshListener {
            viewModel.onRefresh()
        }
        binding.btnRefresh.setOnClickListener {
            viewModel.onRefresh()
        }
        binding.btnOpenWeeklyReport.setOnClickListener {
            openWeeklyReport()
        }
        binding.cardWeeklyReport.setOnClickListener {
            openWeeklyReport()
        }
        binding.btnGrowthGoals.setOnClickListener {
            openGrowthGoals()
        }
        binding.btnRetryLoad.setOnClickListener {
            viewModel.onRetryLoad()
        }

        binding.chipGroupChannelFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            if (rendering) return@setOnCheckedStateChangeListener
            val channel = when (checkedIds.firstOrNull()) {
                R.id.chipChannelFacebook -> ChannelType.FACEBOOK
                R.id.chipChannelLinkedIn -> ChannelType.LINKEDIN
                else -> null
            }
            viewModel.onChannelFilterSelected(channel)
        }

        binding.chipGroupPeriod.setOnCheckedStateChangeListener { _, checkedIds ->
            if (rendering) return@setOnCheckedStateChangeListener
            val period = when (checkedIds.firstOrNull()) {
                R.id.chipPeriod4Weeks -> DashboardPeriod.LAST_4_WEEKS
                R.id.chipPeriod12Weeks -> DashboardPeriod.LAST_12_WEEKS
                else -> DashboardPeriod.LAST_8_WEEKS
            }
            viewModel.onPeriodSelected(period)
        }

        binding.chipGroupTopPostSort.setOnCheckedStateChangeListener { _, checkedIds ->
            if (rendering) return@setOnCheckedStateChangeListener
            val sort = when (checkedIds.firstOrNull()) {
                R.id.chipSortRate -> TopPostSort.BY_ENGAGEMENT_RATE
                else -> TopPostSort.BY_ENGAGEMENT
            }
            viewModel.onTopPostSortSelected(sort)
        }

        // Khu vực Phân tích theo chủ đề, định dạng, giờ đăng (#67).
        binding.btnOpenPostAnalytics.setOnClickListener {
            findNavController().navigate(R.id.postAnalyticsFragment)
        }
    }

    private fun openWeeklyReport() {
        val navController = findNavController()
        if (navController.currentDestination?.id == R.id.analyticsFragment) {
            navController.navigate(R.id.action_analyticsDashboard_to_weeklyReport)
        }
    }

    private fun openGrowthGoals() {
        val navController = findNavController()
        if (navController.currentDestination?.id == R.id.analyticsFragment) {
            navController.navigate(R.id.action_analyticsDashboard_to_growthGoals)
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state -> render(state) }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is AnalyticsDashboardEvent.ShowMessage -> {
                                AppSnackbar.show(binding.root, event.messageRes)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun render(state: AnalyticsDashboardUiState) {
        rendering = true
        try {
            binding.loadingIndicator.isVisible = state.isLoading
            binding.layoutLoadError.isVisible = !state.isLoading && state.hasLoadError
            binding.contentContainer.isVisible = !state.isLoading && !state.hasLoadError
            binding.swipeRefreshDashboard.isRefreshing = state.isRefreshing
            binding.btnRefresh.isEnabled = !state.isRefreshing

            if (state.isLoading || state.hasLoadError) return

            syncChips(state)

            val locale = resources.configuration.locales[0] ?: Locale.getDefault()
            val intFormat = NumberFormat.getIntegerInstance(locale)
            val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)

            binding.tvLastUpdated.text = state.summary.lastUpdatedMillis?.let { ts ->
                getString(R.string.dashboard_last_updated_format, dateFormat.format(Date(ts)))
            } ?: getString(R.string.dashboard_last_updated_never)

            binding.emptyStateNoData.isVisible = state.isEmpty
            binding.dashboardSectionsContainer.isVisible = !state.isEmpty
            if (state.isEmpty) return

            renderSummary(state, intFormat)
            renderFollowerSection(state, intFormat)
            renderWeeklySection(state)
            renderTopPostsSection(state)
            renderChannelComparisonSection(state.channelComparisons, intFormat)
        } finally {
            rendering = false
        }
    }

    private fun syncChips(state: AnalyticsDashboardUiState) {
        val targetChannelChip = when (state.selectedChannel) {
            ChannelType.FACEBOOK -> R.id.chipChannelFacebook
            ChannelType.LINKEDIN -> R.id.chipChannelLinkedIn
            null -> R.id.chipChannelAll
        }
        if (binding.chipGroupChannelFilter.checkedChipId != targetChannelChip) {
            binding.chipGroupChannelFilter.check(targetChannelChip)
        }

        val targetPeriodChip = when (state.selectedPeriod) {
            DashboardPeriod.LAST_4_WEEKS -> R.id.chipPeriod4Weeks
            DashboardPeriod.LAST_8_WEEKS -> R.id.chipPeriod8Weeks
            DashboardPeriod.LAST_12_WEEKS -> R.id.chipPeriod12Weeks
        }
        if (binding.chipGroupPeriod.checkedChipId != targetPeriodChip) {
            binding.chipGroupPeriod.check(targetPeriodChip)
        }

        val targetSortChip = when (state.topPostSort) {
            TopPostSort.BY_ENGAGEMENT -> R.id.chipSortEngagement
            TopPostSort.BY_ENGAGEMENT_RATE -> R.id.chipSortRate
        }
        if (binding.chipGroupTopPostSort.checkedChipId != targetSortChip) {
            binding.chipGroupTopPostSort.check(targetSortChip)
        }
    }

    private fun renderSummary(state: AnalyticsDashboardUiState, intFormat: NumberFormat) {
        val summary = state.summary
        val unavailable = getString(R.string.dashboard_value_unavailable)

        binding.tvKpiFollowersValue.text = summary.totalFollowers?.let { intFormat.format(it) } ?: unavailable
        binding.tvKpiFollowersDelta.text = formatDelta(summary.followerDelta, intFormat)

        val deltaColor = when {
            (summary.followerDelta ?: 0L) > 0L -> R.color.brand_success
            (summary.followerDelta ?: 0L) < 0L -> R.color.brand_error
            else -> R.color.brand_on_surface_variant
        }
        binding.tvKpiFollowersDelta.setTextColor(ContextCompat.getColor(requireContext(), deltaColor))

        binding.tvKpiEngagementValue.text = intFormat.format(summary.periodEngagement)
        val rateText = summary.avgEngagementRatePercent?.let {
            getString(R.string.dashboard_rate_percent_format, it)
        } ?: unavailable
        binding.tvKpiEngagementRate.text = getString(R.string.dashboard_kpi_avg_rate_format, rateText)
    }

    private fun renderFollowerSection(state: AnalyticsDashboardUiState, intFormat: NumberFormat) {
        val hasData = state.hasFollowerChartData
        binding.chartFollowers.isVisible = hasData
        binding.tvFollowersEmpty.isVisible = !hasData

        if (hasData) {
            binding.chartFollowers.setSeries(state.followerSeries)
            val legendParts = state.followerSeries.map { series ->
                val name = getString(series.channel.labelRes())
                val count = series.latestFollowers?.let { intFormat.format(it) }
                    ?: getString(R.string.dashboard_value_unavailable)
                getString(R.string.dashboard_follower_legend_item, name, count)
            }
            binding.tvFollowersLegend.text = legendParts.joinToString(" · ")
            binding.tvFollowersLegend.isVisible = true
            binding.chartFollowers.contentDescription = getString(
                R.string.dashboard_followers_chart_cd,
                binding.tvFollowersLegend.text,
            )
        } else {
            binding.tvFollowersLegend.isVisible = false
        }
    }

    private fun renderWeeklySection(state: AnalyticsDashboardUiState) {
        val hasData = state.hasWeeklyEngagementData
        binding.chartWeeklyEngagement.isVisible = hasData
        binding.tvWeeklyEmpty.isVisible = !hasData
        if (hasData) {
            binding.chartWeeklyEngagement.setBuckets(state.weeklyEngagement)
            binding.chartWeeklyEngagement.contentDescription = getString(
                R.string.dashboard_weekly_chart_cd,
                state.selectedPeriod.weeks,
                state.summary.periodEngagement,
            )
        }
    }

    private fun renderTopPostsSection(state: AnalyticsDashboardUiState) {
        val hasPosts = state.topPosts.isNotEmpty()
        binding.rvTopPosts.isVisible = hasPosts
        binding.tvTopPostsEmpty.isVisible = !hasPosts
        topPostsAdapter?.submitList(state.topPosts)
    }

    private fun renderChannelComparisonSection(
        items: List<ChannelComparisonItem>,
        intFormat: NumberFormat,
    ) {
        val container = binding.containerChannelComparisons
        container.removeAllViews()
        val inflater = LayoutInflater.from(requireContext())
        val unavailable = getString(R.string.dashboard_value_unavailable)

        for (item in items) {
            val rowBinding = ItemDashboardChannelCompareBinding.inflate(inflater, container, false)
            rowBinding.tvChannelName.setText(item.channel.labelRes())
            val channelColor = if (item.channel == ChannelType.FACEBOOK) {
                R.color.brand_primary
            } else {
                R.color.brand_success
            }
            rowBinding.tvChannelName.setTextColor(ContextCompat.getColor(requireContext(), channelColor))

            rowBinding.tvConnectionBadge.setText(
                if (item.isConnected) R.string.dashboard_channel_connected else R.string.dashboard_channel_disconnected,
            )
            rowBinding.tvConnectionBadge.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (item.isConnected) R.color.channel_status_connected else R.color.channel_status_disconnected,
                ),
            )

            val followersText = item.latestFollowers?.let { intFormat.format(it) } ?: unavailable
            val deltaText = formatDelta(item.followerDelta?.toLong(), intFormat)
            rowBinding.tvFollowersLine.text = getString(
                R.string.dashboard_compare_followers_format,
                followersText,
                deltaText,
            )

            rowBinding.tvPostsAndEngagementLine.text = getString(
                R.string.dashboard_compare_posts_engagement_format,
                item.publishedPostCount,
                intFormat.format(item.totalEngagement),
            )

            val avgPerPostText = item.avgEngagementPerPost?.let {
                getString(R.string.dashboard_decimal_format, it)
            } ?: unavailable
            val avgRateText = item.avgEngagementRatePercent?.let {
                getString(R.string.dashboard_rate_percent_format, it)
            } ?: unavailable
            rowBinding.tvAvgMetricsLine.text = getString(
                R.string.dashboard_compare_averages_format,
                avgPerPostText,
                avgRateText,
            )

            container.addView(rowBinding.root)
        }
    }

    private fun formatDelta(delta: Long?, intFormat: NumberFormat): String = when {
        delta == null -> getString(R.string.dashboard_delta_unavailable)
        delta > 0L -> getString(R.string.dashboard_delta_positive, intFormat.format(delta))
        delta < 0L -> intFormat.format(delta)
        else -> getString(R.string.dashboard_delta_zero)
    }

    private fun ChannelType.labelRes(): Int = when (this) {
        ChannelType.FACEBOOK -> R.string.compose_channel_facebook
        ChannelType.LINKEDIN -> R.string.compose_channel_linkedin
    }

    override fun onDestroyView() {
        binding.rvTopPosts.adapter = null
        topPostsAdapter = null
        _binding = null
        super.onDestroyView()
    }
}
