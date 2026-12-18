package com.lttbdd.socialagent.feature.analytics

import androidx.lifecycle.SavedStateHandle
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import com.lttbdd.socialagent.data.analytics.AnalyticsGroupKey
import com.lttbdd.socialagent.data.analytics.AnalyticsPost
import com.lttbdd.socialagent.data.analytics.AnalyticsRange
import com.lttbdd.socialagent.data.analytics.AnalyticsSectionType
import com.lttbdd.socialagent.data.analytics.AnalyticsTab
import com.lttbdd.socialagent.data.analytics.PostAnalyticsRepository
import java.io.IOException
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Issue #67: ViewModel khu vực Phân tích (lọc kênh, khoảng thời gian, tab, các trạng thái). */
@OptIn(ExperimentalCoroutinesApi::class)
class PostAnalyticsViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val repository = FakeRepository()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(handle: SavedStateHandle = SavedStateHandle()) = PostAnalyticsViewModel(
        repository = repository,
        savedStateHandle = handle,
        now = { NOW },
        zoneId = { ZoneOffset.UTC },
    )

    private fun TestScope.collect(vm: PostAnalyticsViewModel) {
        backgroundScope.launch(dispatcher) { vm.uiState.collect {} }
    }

    @Test
    fun `starts loading and requests topic labeling once`() = runTest(dispatcher) {
        val vm = viewModel()
        collect(vm)
        advanceUntilIdle()

        assertEquals(PostAnalyticsStatus.LOADING, vm.uiState.value.status)
        assertEquals(1, repository.labelingRequests)
    }

    @Test
    fun `shows content for the default Facebook channel and 30 days on the topic tab`() = runTest(dispatcher) {
        val vm = viewModel()
        collect(vm)
        repository.emit(
            post("fb1", ChannelType.FACEBOOK, topic = "Mẹo"),
            post("fb2", ChannelType.FACEBOOK, topic = null),
            post("li1", ChannelType.LINKEDIN, topic = "Tuyển dụng"),
        )
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(PostAnalyticsStatus.CONTENT, state.status)
        assertEquals(AnalyticsTab.TOPIC, state.selectedTab)
        assertEquals(2, state.postCount)
        assertEquals(1, state.unclassifiedCount)
        assertTrue(state.showUnclassifiedNote)
        assertEquals(
            listOf(AnalyticsGroupKey.Topic("Mẹo"), AnalyticsGroupKey.Unclassified),
            state.sections.single().groups.map { it.key },
        )
    }

    @Test
    fun `switching channel and range changes the counted posts`() = runTest(dispatcher) {
        val vm = viewModel()
        collect(vm)
        repository.emit(
            post("fb-new", ChannelType.FACEBOOK, ageDays = 3),
            post("fb-old", ChannelType.FACEBOOK, ageDays = 60),
            post("li-old", ChannelType.LINKEDIN, ageDays = 60),
        )
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.postCount)

        vm.onRangeSelected(AnalyticsRange.LAST_90_DAYS)
        advanceUntilIdle()
        assertEquals(2, vm.uiState.value.postCount)

        vm.onChannelSelected(ChannelType.LINKEDIN)
        advanceUntilIdle()
        assertEquals(ChannelType.LINKEDIN, vm.uiState.value.selectedChannel)
        assertEquals(1, vm.uiState.value.postCount)

        vm.onRangeSelected(AnalyticsRange.LAST_30_DAYS)
        advanceUntilIdle()
        assertEquals(PostAnalyticsStatus.EMPTY, vm.uiState.value.status)
    }

    @Test
    fun `switching tab shows that tab's sections`() = runTest(dispatcher) {
        val vm = viewModel()
        collect(vm)
        repository.emit(post("fb1", ChannelType.FACEBOOK))
        advanceUntilIdle()

        vm.onTabSelected(AnalyticsTab.FORMAT)
        advanceUntilIdle()
        assertEquals(
            listOf(AnalyticsSectionType.IMAGE, AnalyticsSectionType.LENGTH),
            vm.uiState.value.sections.map { it.type },
        )
        assertFalse(vm.uiState.value.showUnclassifiedNote)

        vm.onTabSelected(AnalyticsTab.TIME)
        advanceUntilIdle()
        assertEquals(
            listOf(AnalyticsSectionType.DAY_OF_WEEK, AnalyticsSectionType.TIME_SLOT),
            vm.uiState.value.sections.map { it.type },
        )
    }

    @Test
    fun `no posts gives the empty state`() = runTest(dispatcher) {
        val vm = viewModel()
        collect(vm)
        repository.emit()
        advanceUntilIdle()

        assertEquals(PostAnalyticsStatus.EMPTY, vm.uiState.value.status)
        assertTrue(vm.uiState.value.sections.isEmpty())
    }

    @Test
    fun `read error shows the error state and retry reloads`() = runTest(dispatcher) {
        repository.failNext = true
        val vm = viewModel()
        collect(vm)
        advanceUntilIdle()
        assertEquals(PostAnalyticsStatus.ERROR, vm.uiState.value.status)

        vm.onRetry()
        advanceUntilIdle()
        repository.emit(post("fb1", ChannelType.FACEBOOK))
        advanceUntilIdle()
        assertEquals(PostAnalyticsStatus.CONTENT, vm.uiState.value.status)
    }

    @Test
    fun `filters survive process death through the saved state`() = runTest(dispatcher) {
        val handle = SavedStateHandle()
        val first = viewModel(handle)
        first.onTabSelected(AnalyticsTab.TIME)
        first.onChannelSelected(ChannelType.LINKEDIN)
        first.onRangeSelected(AnalyticsRange.LAST_90_DAYS)

        val restored = viewModel(SavedStateHandle(handle.keys().associateWith { handle.get<Any>(it) }))

        val state = restored.uiState.value
        assertEquals(AnalyticsTab.TIME, state.selectedTab)
        assertEquals(ChannelType.LINKEDIN, state.selectedChannel)
        assertEquals(AnalyticsRange.LAST_90_DAYS, state.selectedRange)
    }

    @Test
    fun `unknown saved values fall back to defaults`() = runTest(dispatcher) {
        val handle = SavedStateHandle(
            mapOf(
                "post_analytics_tab" to "NOPE",
                "post_analytics_channel" to "MYSPACE",
                "post_analytics_range" to "",
            ),
        )

        val state = viewModel(handle).uiState.value

        assertEquals(AnalyticsTab.TOPIC, state.selectedTab)
        assertEquals(ChannelType.FACEBOOK, state.selectedChannel)
        assertEquals(AnalyticsRange.LAST_30_DAYS, state.selectedRange)
    }

    private fun post(
        id: String,
        channel: ChannelType,
        topic: String? = null,
        ageDays: Int = 1,
    ): AnalyticsPost {
        val publishedAt = NOW - ageDays * DAY
        return AnalyticsPost(
            channel = channel,
            remotePostId = id,
            publishedAtMillis = publishedAt,
            textLength = 120,
            hasImage = false,
            topic = topic,
            metrics = PostMetrics(channel, id, 5, 1, 0, 100, publishedAt + 1),
        )
    }

    private class FakeRepository : PostAnalyticsRepository {
        private val posts = MutableSharedFlow<List<AnalyticsPost>>(replay = 1)
        var failNext = false
        var labelingRequests = 0

        suspend fun emit(vararg items: AnalyticsPost) = posts.emit(items.toList())

        override fun observePosts(): Flow<List<AnalyticsPost>> = flow {
            if (failNext) {
                failNext = false
                throw IOException("đọc DB lỗi")
            }
            posts.collect { emit(it) }
        }

        override fun requestTopicLabeling() {
            labelingRequests++
        }
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1_000
        const val NOW = 1_800_000_000_000L
    }
}
