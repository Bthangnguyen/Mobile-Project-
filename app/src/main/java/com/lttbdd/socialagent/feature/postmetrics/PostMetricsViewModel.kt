package com.lttbdd.socialagent.feature.postmetrics

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.data.analytics.PostMetricsPage
import com.lttbdd.socialagent.data.analytics.PostMetricsSource
import com.lttbdd.socialagent.data.social.MetricsException
import com.lttbdd.socialagent.data.social.MetricsFailure
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class PostMetricsUiState(
    val page: PostMetricsPage? = null,
    val isLoading: Boolean = false,
    val error: MetricsFailure? = null,
)

@HiltViewModel
class PostMetricsViewModel @Inject constructor(
    private val source: PostMetricsSource,
    savedState: SavedStateHandle,
) : ViewModel() {
    private val postId = savedState.get<String>("postId").orEmpty()
    private val _state = MutableStateFlow(PostMetricsUiState())
    val state = _state.asStateFlow()

    init { refresh(loadCache = true) }

    fun refresh() = refresh(loadCache = false)

    private fun refresh(loadCache: Boolean) {
        if (_state.value.isLoading) return
        _state.value = _state.value.copy(isLoading = true, error = null)
        viewModelScope.launch {
            try {
                if (loadCache) {
                    try { _state.value = _state.value.copy(page = source.cached(postId))
                    } catch (e: CancellationException) { throw e
                    } catch (_: Exception) { /* Cache lỗi không ngăn thử lấy dữ liệu thật. */ }
                }
                _state.value = PostMetricsUiState(page = source.refresh(postId))
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = (e as? MetricsException)?.failure ?: MetricsFailure.STORAGE)
            } finally {
                _state.value = _state.value.copy(isLoading = false)
            }
        }
    }
}
