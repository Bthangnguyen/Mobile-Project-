package com.lttbdd.socialagent.feature.analytics

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.analytics.AnalyticsPost
import com.lttbdd.socialagent.data.analytics.AnalyticsRange
import com.lttbdd.socialagent.data.analytics.AnalyticsTab
import com.lttbdd.socialagent.data.analytics.PostAnalyticsAggregator
import com.lttbdd.socialagent.data.analytics.PostAnalyticsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/**
 * ViewModel khu vực Phân tích (#67): đọc bài có số liệu từ Room rồi nhóm theo tab, kênh và khoảng thời gian
 * bằng [PostAnalyticsAggregator]. Bộ lọc lưu trong [SavedStateHandle] nên giữ được khi xoay màn hình hoặc
 * khi hệ thống huỷ tiến trình. Mở màn hình xếp một lượt gán chủ đề nền cho bài chưa có nhãn.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class PostAnalyticsViewModel internal constructor(
    private val repository: PostAnalyticsRepository,
    private val savedStateHandle: SavedStateHandle,
    private val now: () -> Long,
    private val zoneId: () -> ZoneId,
) : ViewModel() {

    @Inject
    constructor(repository: PostAnalyticsRepository, savedStateHandle: SavedStateHandle) : this(
        repository = repository,
        savedStateHandle = savedStateHandle,
        now = System::currentTimeMillis,
        // Đọc múi giờ mỗi lần tính để đổi múi giờ máy có tác dụng ngay.
        zoneId = ZoneId::systemDefault,
    )

    private val filters = MutableStateFlow(
        Filters(
            tab = enumOrDefault(savedStateHandle[KEY_TAB], AnalyticsTab.TOPIC),
            channel = enumOrDefault(savedStateHandle[KEY_CHANNEL], ChannelType.FACEBOOK),
            range = enumOrDefault(savedStateHandle[KEY_RANGE], AnalyticsRange.LAST_30_DAYS),
        ),
    )
    private val reloadTrigger = MutableStateFlow(0)

    private sealed interface Load {
        data object Loading : Load
        data class Ready(val posts: List<AnalyticsPost>) : Load
        data object Error : Load
    }

    val uiState: StateFlow<PostAnalyticsUiState> = reloadTrigger.flatMapLatest {
        val source: Flow<Load> = repository.observePosts()
            .map<List<AnalyticsPost>, Load> { Load.Ready(it) }
            .onStart { emit(Load.Loading) }
            .catch { emit(Load.Error) }
        combine(source, filters) { load, filter -> render(load, filter) }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = render(Load.Loading, filters.value),
    )

    init {
        repository.requestTopicLabeling()
    }

    fun onTabSelected(tab: AnalyticsTab) = updateFilters { it.copy(tab = tab) }

    fun onChannelSelected(channel: ChannelType) = updateFilters { it.copy(channel = channel) }

    fun onRangeSelected(range: AnalyticsRange) = updateFilters { it.copy(range = range) }

    fun onRetry() {
        reloadTrigger.update { it + 1 }
    }

    private fun updateFilters(change: (Filters) -> Filters) {
        filters.update(change)
        val current = filters.value
        savedStateHandle[KEY_TAB] = current.tab.name
        savedStateHandle[KEY_CHANNEL] = current.channel.name
        savedStateHandle[KEY_RANGE] = current.range.name
    }

    private fun render(load: Load, filter: Filters): PostAnalyticsUiState {
        val base = PostAnalyticsUiState(
            selectedTab = filter.tab,
            selectedChannel = filter.channel,
            selectedRange = filter.range,
        )
        return when (load) {
            Load.Loading -> base.copy(status = PostAnalyticsStatus.LOADING)
            Load.Error -> base.copy(status = PostAnalyticsStatus.ERROR)
            is Load.Ready -> {
                val result = PostAnalyticsAggregator.aggregate(
                    posts = load.posts,
                    channel = filter.channel,
                    range = filter.range,
                    nowMillis = now(),
                    zoneId = zoneId(),
                )
                if (result.isEmpty) {
                    base.copy(status = PostAnalyticsStatus.EMPTY)
                } else {
                    base.copy(
                        status = PostAnalyticsStatus.CONTENT,
                        postCount = result.postCount,
                        unclassifiedCount = result.unclassifiedCount,
                        sections = result.sectionsFor(filter.tab),
                    )
                }
            }
        }
    }

    private data class Filters(
        val tab: AnalyticsTab,
        val channel: ChannelType,
        val range: AnalyticsRange,
    )

    private companion object {
        const val KEY_TAB = "post_analytics_tab"
        const val KEY_CHANNEL = "post_analytics_channel"
        const val KEY_RANGE = "post_analytics_range"

        inline fun <reified T : Enum<T>> enumOrDefault(name: String?, default: T): T =
            enumValues<T>().firstOrNull { it.name == name } ?: default
    }
}
