package com.lttbdd.socialagent.feature.analytics

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.tabs.TabLayout
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.analytics.AnalyticsRange
import com.lttbdd.socialagent.databinding.FragmentPostAnalyticsBinding
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Khu vực Phân tích trong mục Số liệu (F7, #67): 3 tab Chủ đề, Định dạng, Giờ đăng; lọc theo kênh và
 * khoảng thời gian. Chỉ đọc dữ liệu đã lưu nên offline vẫn xem được.
 */
@AndroidEntryPoint
class PostAnalyticsFragment : Fragment() {

    private var _binding: FragmentPostAnalyticsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: PostAnalyticsViewModel by viewModels()
    private var adapter: PostAnalyticsAdapter? = null

    /** Đang đẩy trạng thái vào view: bỏ qua listener để không gửi ngược sự kiện về ViewModel. */
    private var rendering = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentPostAnalyticsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ViewCompat.setAccessibilityHeading(binding.tvPostAnalyticsTitle, true)
        setupStates()
        setupTabs()
        setupList()
        setupListeners()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect(::render)
            }
        }
    }

    override fun onDestroyView() {
        binding.rvPostAnalyticsGroups.adapter = null
        adapter = null
        _binding = null
        super.onDestroyView()
    }

    private fun setupStates() {
        binding.emptyStatePostAnalytics.setContent(
            title = getString(R.string.post_analytics_empty_title),
            message = getString(R.string.post_analytics_empty_message),
        )
        binding.errorStatePostAnalytics.setContent(
            title = getString(R.string.post_analytics_error_title),
            message = getString(R.string.post_analytics_error_message),
        )
        binding.errorStatePostAnalytics.setAction(getString(R.string.post_analytics_retry)) { viewModel.onRetry() }
    }

    private fun setupTabs() {
        PostAnalyticsLabels.TABS.forEach { tab ->
            binding.tabsPostAnalytics.addTab(
                binding.tabsPostAnalytics.newTab().setText(PostAnalyticsLabels.tabRes(tab)),
            )
        }
    }

    private fun setupList() {
        val listAdapter = PostAnalyticsAdapter()
        adapter = listAdapter
        binding.rvPostAnalyticsGroups.layoutManager = LinearLayoutManager(requireContext())
        binding.rvPostAnalyticsGroups.adapter = listAdapter
    }

    private fun setupListeners() {
        binding.btnPostAnalyticsBack.setOnClickListener { findNavController().navigateUp() }
        binding.tabsPostAnalytics.addOnTabSelectedListener(
            object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab) {
                    if (!rendering) viewModel.onTabSelected(PostAnalyticsLabels.TABS[tab.position])
                }

                override fun onTabUnselected(tab: TabLayout.Tab) = Unit

                override fun onTabReselected(tab: TabLayout.Tab) = Unit
            },
        )
        binding.chipGroupAnalyticsChannel.setOnCheckedStateChangeListener { _, checkedIds ->
            if (rendering) return@setOnCheckedStateChangeListener
            val channel = when (checkedIds.firstOrNull()) {
                R.id.chipAnalyticsLinkedIn -> ChannelType.LINKEDIN
                else -> ChannelType.FACEBOOK
            }
            viewModel.onChannelSelected(channel)
        }
        binding.chipGroupAnalyticsRange.setOnCheckedStateChangeListener { _, checkedIds ->
            if (rendering) return@setOnCheckedStateChangeListener
            val range = when (checkedIds.firstOrNull()) {
                R.id.chipAnalyticsRange90 -> AnalyticsRange.LAST_90_DAYS
                else -> AnalyticsRange.LAST_30_DAYS
            }
            viewModel.onRangeSelected(range)
        }
    }

    private fun render(state: PostAnalyticsUiState) {
        rendering = true
        try {
            renderFilters(state)
            binding.loadingPostAnalytics.isVisible = state.status == PostAnalyticsStatus.LOADING
            binding.errorStatePostAnalytics.isVisible = state.status == PostAnalyticsStatus.ERROR
            binding.emptyStatePostAnalytics.isVisible = state.status == PostAnalyticsStatus.EMPTY
            binding.layoutPostAnalyticsContent.isVisible = state.status == PostAnalyticsStatus.CONTENT

            val hasContent = state.status == PostAnalyticsStatus.CONTENT
            binding.tvPostAnalyticsSummary.isVisible = hasContent
            if (hasContent) {
                binding.tvPostAnalyticsSummary.text = resources.getQuantityString(
                    R.plurals.post_analytics_summary,
                    state.postCount,
                    state.postCount,
                    getString(channelNameRes(state.selectedChannel)),
                    state.selectedRange.days,
                )
            }
            binding.tvUnclassifiedNote.isVisible = state.showUnclassifiedNote
            if (state.showUnclassifiedNote) {
                binding.tvUnclassifiedNote.text = resources.getQuantityString(
                    R.plurals.post_analytics_unclassified_note,
                    state.unclassifiedCount,
                    state.unclassifiedCount,
                )
            }
            adapter?.submitList(if (hasContent) PostAnalyticsRow.from(state.sections) else emptyList())
        } finally {
            rendering = false
        }
    }

    private fun renderFilters(state: PostAnalyticsUiState) {
        val channelChip = when (state.selectedChannel) {
            ChannelType.LINKEDIN -> R.id.chipAnalyticsLinkedIn
            else -> R.id.chipAnalyticsFacebook
        }
        if (binding.chipGroupAnalyticsChannel.checkedChipId != channelChip) {
            binding.chipGroupAnalyticsChannel.check(channelChip)
        }
        val rangeChip = when (state.selectedRange) {
            AnalyticsRange.LAST_30_DAYS -> R.id.chipAnalyticsRange30
            AnalyticsRange.LAST_90_DAYS -> R.id.chipAnalyticsRange90
        }
        if (binding.chipGroupAnalyticsRange.checkedChipId != rangeChip) {
            binding.chipGroupAnalyticsRange.check(rangeChip)
        }
        val tabIndex = PostAnalyticsLabels.TABS.indexOf(state.selectedTab)
        if (binding.tabsPostAnalytics.selectedTabPosition != tabIndex) {
            binding.tabsPostAnalytics.selectTab(binding.tabsPostAnalytics.getTabAt(tabIndex))
        }
    }

    private fun channelNameRes(channel: ChannelType): Int = when (channel) {
        ChannelType.LINKEDIN -> R.string.compose_channel_linkedin
        else -> R.string.compose_channel_facebook
    }
}
