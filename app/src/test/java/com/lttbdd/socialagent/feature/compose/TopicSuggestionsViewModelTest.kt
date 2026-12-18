package com.lttbdd.socialagent.feature.compose

import androidx.lifecycle.SavedStateHandle
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.data.suggestion.SuggestionException
import com.lttbdd.socialagent.data.suggestion.SuggestionFailure
import com.lttbdd.socialagent.data.suggestion.SuggestionSource
import com.lttbdd.socialagent.data.suggestion.TopicSuggestion
import com.lttbdd.socialagent.data.suggestion.TopicSuggestionRepository
import com.lttbdd.socialagent.data.suggestion.TopicSuggestionSet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Hộp Gợi ý topic (#61): số lần gọi AI, hủy, lỗi, cache. Repository giả, không gọi AI hay mạng. */
@OptIn(ExperimentalCoroutinesApi::class)
class TopicSuggestionsViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val repository = FakeRepository()

    private val fresh = set(createdAt = 2L, topic = "Mới")
    private val old = set(createdAt = 1L, topic = "Cũ")

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(
        language: ContentLanguage = ContentLanguage.VI,
        handle: SavedStateHandle = SavedStateHandle(mapOf(TopicSuggestionsViewModel.ARG_LANGUAGE to language.name)),
    ) = TopicSuggestionsViewModel(repository, handle)

    @Test
    fun `opening without cache generates exactly once`() = runTest(dispatcher) {
        repository.next = { fresh }

        val vm = viewModel()
        advanceUntilIdle()

        assertEquals(listOf(ContentLanguage.VI), repository.generated)
        assertEquals(TopicSuggestionsUiState.Content(fresh), vm.uiState.value)
    }

    @Test
    fun `opening with cache of the same language shows it without calling the ai`() = runTest(dispatcher) {
        repository.cache = old

        val vm = viewModel()
        advanceUntilIdle()

        assertTrue(repository.generated.isEmpty())
        assertEquals(TopicSuggestionsUiState.Content(old), vm.uiState.value)
    }

    @Test
    fun `cache in another language is not shown and a new set is generated`() = runTest(dispatcher) {
        repository.cache = old.copy(language = ContentLanguage.EN)
        repository.next = { fresh }

        val vm = viewModel(ContentLanguage.VI)
        advanceUntilIdle()

        assertEquals(1, repository.generated.size)
        assertEquals(TopicSuggestionsUiState.Content(fresh), vm.uiState.value)
    }

    @Test
    fun `each refresh tap makes one request and taps while loading are ignored`() = runTest(dispatcher) {
        repository.cache = old
        val vm = viewModel()
        advanceUntilIdle()
        val gate = CompletableDeferred<TopicSuggestionSet>()
        repository.next = { gate.await() }

        vm.onGenerate()
        vm.onGenerate()
        vm.onGenerate()
        advanceUntilIdle()
        assertEquals(TopicSuggestionsUiState.Loading, vm.uiState.value)
        gate.complete(fresh)
        advanceUntilIdle()

        assertEquals(1, repository.generated.size)
        assertEquals(TopicSuggestionsUiState.Content(fresh), vm.uiState.value)

        repository.next = { fresh }
        vm.onGenerate()
        advanceUntilIdle()
        assertEquals(2, repository.generated.size)
    }

    @Test
    fun `cancel stops the request and goes back to previous suggestions`() = runTest(dispatcher) {
        repository.cache = old
        val vm = viewModel()
        advanceUntilIdle()
        repository.next = { CompletableDeferred<TopicSuggestionSet>().await() }

        vm.onGenerate()
        advanceUntilIdle()
        vm.onCancel()
        advanceUntilIdle()

        assertTrue(repository.cancelled)
        assertEquals(TopicSuggestionsUiState.Content(old), vm.uiState.value)
    }

    @Test
    fun `cancel without previous suggestions shows cancelled state and can start again`() = runTest(dispatcher) {
        repository.next = { CompletableDeferred<TopicSuggestionSet>().await() }
        val vm = viewModel()
        advanceUntilIdle()

        vm.onCancel()
        advanceUntilIdle()
        assertEquals(TopicSuggestionsUiState.Cancelled, vm.uiState.value)
        assertTrue(repository.cancelled)

        repository.next = { fresh }
        vm.onGenerate()
        advanceUntilIdle()
        assertEquals(TopicSuggestionsUiState.Content(fresh), vm.uiState.value)
    }

    @Test
    fun `errors without previous suggestions show error state`() = runTest(dispatcher) {
        repository.next = { throw SuggestionException(SuggestionFailure.AI_MISSING_KEY) }

        val vm = viewModel()
        advanceUntilIdle()

        assertEquals(TopicSuggestionsUiState.Error(SuggestionFailure.AI_MISSING_KEY), vm.uiState.value)
    }

    @Test
    fun `no sources shows empty state`() = runTest(dispatcher) {
        repository.next = { throw SuggestionException(SuggestionFailure.NO_SOURCES) }

        val vm = viewModel()
        advanceUntilIdle()

        assertEquals(TopicSuggestionsUiState.Empty, vm.uiState.value)
    }

    @Test
    fun `refresh while offline keeps old suggestions with a network error`() = runTest(dispatcher) {
        repository.cache = old
        val vm = viewModel()
        advanceUntilIdle()
        repository.next = { throw SuggestionException(SuggestionFailure.NO_NETWORK) }

        vm.onGenerate()
        advanceUntilIdle()

        assertEquals(TopicSuggestionsUiState.Content(old, SuggestionFailure.NO_NETWORK), vm.uiState.value)
    }

    @Test
    fun `unexpected errors are shown as unknown`() = runTest(dispatcher) {
        repository.next = { throw IllegalStateException("raw response with secrets") }

        val vm = viewModel()
        advanceUntilIdle()

        assertEquals(TopicSuggestionsUiState.Error(SuggestionFailure.UNKNOWN), vm.uiState.value)
    }

    @Test
    fun `after process death the ai is not called again automatically`() = runTest(dispatcher) {
        repository.next = { throw SuggestionException(SuggestionFailure.AI_NETWORK) }
        val handle = SavedStateHandle(mapOf(TopicSuggestionsViewModel.ARG_LANGUAGE to "EN"))
        viewModel(handle = handle)
        advanceUntilIdle()

        val restored = viewModel(handle = handle)
        advanceUntilIdle()

        assertEquals(listOf(ContentLanguage.EN), repository.generated)
        assertEquals(TopicSuggestionsUiState.Cancelled, restored.uiState.value)
    }

    private fun set(createdAt: Long, topic: String) = TopicSuggestionSet(
        suggestions = listOf(
            TopicSuggestion(topic, "Lý do", SuggestionSource.Trend("X", "Src", "https://news.example.com/x")),
        ),
        createdAtMillis = createdAt,
        language = ContentLanguage.VI,
    )

    private class FakeRepository : TopicSuggestionRepository {
        var cache: TopicSuggestionSet? = null
        var next: suspend () -> TopicSuggestionSet = { error("Chưa cấu hình") }
        val generated = mutableListOf<ContentLanguage>()
        var cancelled = false

        override suspend fun cached(): TopicSuggestionSet? = cache

        override suspend fun generate(language: ContentLanguage): TopicSuggestionSet {
            generated += language
            try {
                return next()
            } catch (error: kotlinx.coroutines.CancellationException) {
                cancelled = true
                throw error
            }
        }
    }
}
