package com.lttbdd.socialagent.feature.analytics

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.analytics.AnalyticsDashboardRepository
import com.lttbdd.socialagent.data.analytics.DashboardAggregator
import com.lttbdd.socialagent.data.analytics.DashboardPeriod
import com.lttbdd.socialagent.data.analytics.DashboardSnapshot
import com.lttbdd.socialagent.data.analytics.TopPostSort
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ViewModel cho màn hình Dashboard tăng trưởng (F7, Issue #48).
 * Quan sát dữ liệu offline-first từ [AnalyticsDashboardRepository], kết hợp bộ lọc kênh,
 * khoảng thời gian và tiêu chí xếp hạng Top bài qua [DashboardAggregator].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class AnalyticsDashboardViewModel internal constructor(
    private val repository: AnalyticsDashboardRepository,
    private val now: () -> Long,
    private val zoneId: ZoneId,
) : ViewModel() {

    @Inject
    constructor(repository: AnalyticsDashboardRepository) : this(
        repository = repository,
        now = System::currentTimeMillis,
        zoneId = ZoneId.systemDefault(),
    )

    private val filterState = MutableStateFlow(FilterSelection())
    private val isRefreshing = MutableStateFlow(false)
    private val reloadTrigger = MutableStateFlow(0)
    private var refreshJob: Job? = null

    private val _events = Channel<AnalyticsDashboardEvent>(Channel.BUFFERED)
    val events: Flow<AnalyticsDashboardEvent> = _events.receiveAsFlow()

    private sealed interface LoadResult {
        data object Loading : LoadResult
        data class Ready(val snapshot: DashboardSnapshot) : LoadResult
        data object Error : LoadResult
    }

    val uiState: StateFlow<AnalyticsDashboardUiState> = reloadTrigger.flatMapLatest {
        val sourceFlow: Flow<LoadResult> = repository.observeDashboard()
            .map<DashboardSnapshot, LoadResult> { LoadResult.Ready(it) }
            .onStart { emit(LoadResult.Loading) }
            .catch { emit(LoadResult.Error) }

        combine(sourceFlow, filterState, isRefreshing) { load, filters, refreshing ->
            when (load) {
                LoadResult.Loading -> AnalyticsDashboardUiState(
                    isLoading = true,
                    isRefreshing = refreshing,
                    selectedChannel = filters.channel,
                    selectedPeriod = filters.period,
                    topPostSort = filters.sort,
                )

                LoadResult.Error -> AnalyticsDashboardUiState(
                    isLoading = false,
                    isRefreshing = refreshing,
                    hasLoadError = true,
                    selectedChannel = filters.channel,
                    selectedPeriod = filters.period,
                    topPostSort = filters.sort,
                )

                is LoadResult.Ready -> {
                    val aggregated = DashboardAggregator.aggregate(
                        snapshot = load.snapshot,
                        selectedChannel = filters.channel,
                        period = filters.period,
                        topPostSort = filters.sort,
                        nowMillis = now(),
                        zoneId = zoneId,
                    )
                    AnalyticsDashboardUiState(
                        isLoading = false,
                        isRefreshing = refreshing,
                        hasLoadError = false,
                        selectedChannel = filters.channel,
                        selectedPeriod = filters.period,
                        topPostSort = filters.sort,
                        summary = aggregated.summary,
                        followerSeries = aggregated.followerSeries,
                        weeklyEngagement = aggregated.weeklyEngagement,
                        topPosts = aggregated.topPosts,
                        channelComparisons = aggregated.channelComparisons,
                        isEmpty = aggregated.isEmpty,
                    )
                }
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AnalyticsDashboardUiState(),
    )

    fun onChannelFilterSelected(channel: ChannelType?) {
        filterState.update { current ->
            if (current.channel == channel) current else current.copy(channel = channel)
        }
    }

    fun onPeriodSelected(period: DashboardPeriod) {
        filterState.update { current ->
            if (current.period == period) current else current.copy(period = period)
        }
    }

    fun onTopPostSortSelected(sort: TopPostSort) {
        filterState.update { current ->
            if (current.sort == sort) current else current.copy(sort = sort)
        }
    }

    fun onRetryLoad() {
        reloadTrigger.update { it + 1 }
    }

    /** Làm mới số liệu thủ công; bỏ qua khi lượt làm mới trước chưa xong để tránh gọi trùng. */
    fun onRefresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            isRefreshing.value = true
            try {
                val outcome = repository.refresh()
                val messageRes = when {
                    outcome.hasFailures -> R.string.dashboard_refresh_partial_failed
                    outcome.unsupportedChannels.isNotEmpty() &&
                        outcome.syncedPosts == 0 &&
                        outcome.syncedFollowers == 0 -> R.string.dashboard_refresh_unsupported
                    outcome.syncedPosts > 0 || outcome.syncedFollowers > 0 -> R.string.dashboard_refresh_success
                    else -> R.string.dashboard_refresh_up_to_date
                }
                _events.trySend(AnalyticsDashboardEvent.ShowMessage(messageRes))
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                _events.trySend(AnalyticsDashboardEvent.ShowMessage(R.string.dashboard_refresh_failed))
            } finally {
                isRefreshing.value = false
            }
        }
    }

    private data class FilterSelection(
        val channel: ChannelType? = null,
        val period: DashboardPeriod = DashboardPeriod.LAST_8_WEEKS,
        val sort: TopPostSort = TopPostSort.BY_ENGAGEMENT,
    )
}
