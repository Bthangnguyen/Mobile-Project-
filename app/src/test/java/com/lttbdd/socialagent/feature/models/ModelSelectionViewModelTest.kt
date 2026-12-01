package com.lttbdd.socialagent.feature.models

import com.lttbdd.socialagent.core.model.LlmProvider
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.data.ai.FakeKeyAvailability
import com.lttbdd.socialagent.data.ai.FallbackPreferenceStore
import com.lttbdd.socialagent.data.ai.FakeTaskModelStore
import com.lttbdd.socialagent.data.ai.ModelSelectionRepository
import com.lttbdd.socialagent.data.ai.TaskModelResolver
import com.lttbdd.socialagent.data.ai.TaskModelSelection
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ModelSelectionViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = FakeTaskModelStore()
    private val keys = FakeKeyAvailability(LlmProvider.GEMINI, LlmProvider.OPENAI)
    private val fallback = FakeFallbackPreference()

    /** Dựng sau `setMain`: `init` của ViewModel đã khởi chạy coroutine theo dõi công tắc (#72). */
    private lateinit var viewModel: ModelSelectionViewModel

    private class FakeFallbackPreference : FallbackPreferenceStore {
        val enabled = MutableStateFlow(false)
        val saved = mutableListOf<Boolean>()

        /** Làm hỏng thao tác ghi (ví dụ `IOException` khi đầy bộ nhớ). */
        var writeFailure: Throwable? = null

        /** Làm hỏng thao tác đọc/theo dõi. */
        var observeFailure: Throwable? = null

        /** Giữ thao tác ghi đang treo cho tới khi test hoàn tất, để kiểm tra trạng thái "đang lưu". */
        var writeGate: CompletableDeferred<Unit>? = null

        /** Giữ giá trị đầu tiên của [observe] cho tới khi test hoàn tất, để kiểm tra trạng thái "chưa tải xong". */
        var observeGate: CompletableDeferred<Unit>? = null

        override fun observe(): Flow<Boolean> = flow {
            observeGate?.await()
            observeFailure?.let { throw it }
            emitAll(enabled)
        }

        override suspend fun setEnabled(enabled: Boolean) {
            writeGate?.await()
            writeFailure?.let { throw it }
            saved += enabled
            this.enabled.value = enabled
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        viewModel = ModelSelectionViewModel(
            ModelSelectionRepository(store, TaskModelResolver(store, keys), keys),
            fallback,
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ---------- #72: tự chuyển nhà cung cấp phụ ----------

    @Test
    fun `fallback switch is off by default once the stored value arrives`() = runTest(dispatcher) {
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.fallbackLoaded)
        assertFalse(viewModel.uiState.value.fallbackEnabled)
        assertTrue(fallback.saved.isEmpty())
    }

    @Test
    fun `fallback switch stays locked and ignores toggles until the stored value arrives`() = runTest(dispatcher) {
        advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        fallback.observeGate = gate
        fallback.enabled.value = true
        val loading = ModelSelectionViewModel(
            ModelSelectionRepository(store, TaskModelResolver(store, keys), keys),
            fallback,
        )
        advanceUntilIdle()

        // Chưa biết giá trị đang lưu: UI khóa công tắc, và ViewModel cũng không ghi gì dù bị gọi.
        assertFalse(loading.uiState.value.fallbackLoaded)
        loading.onFallbackToggled(false)
        advanceUntilIdle()
        assertTrue(fallback.saved.isEmpty())
        assertFalse(loading.uiState.value.fallbackSaving)

        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(loading.uiState.value.fallbackLoaded)
        assertTrue("Phải hiện đúng giá trị đang lưu, không phải mặc định tắt", loading.uiState.value.fallbackEnabled)
    }

    @Test
    fun `fallback state follows the store without a refresh so there is a single source of truth`() = runTest(dispatcher) {
        fallback.enabled.value = true
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.fallbackEnabled)

        // Đổi ở nơi khác (ví dụ tiến trình khác ghi): UI theo sau, không cần refresh().
        fallback.enabled.value = false
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.fallbackEnabled)
    }

    @Test
    fun `refresh no longer re-reads the switch so it cannot overwrite a newer value with an old one`() = runTest(dispatcher) {
        advanceUntilIdle()
        viewModel.onFallbackToggled(true)
        viewModel.refresh()
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.fallbackEnabled)
        assertEquals(listOf(true), fallback.saved)
    }

    @Test
    fun `toggling fallback saves it once`() = runTest(dispatcher) {
        advanceUntilIdle()

        viewModel.onFallbackToggled(true)
        viewModel.onFallbackToggled(true)
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.fallbackEnabled)
        assertFalse(viewModel.uiState.value.fallbackSaving)
        assertFalse(viewModel.uiState.value.fallbackSaveFailed)
        assertEquals(listOf(true), fallback.saved)
    }

    @Test
    fun `fallback switch is locked while the value is being written`() = runTest(dispatcher) {
        advanceUntilIdle()
        fallback.writeGate = CompletableDeferred()

        viewModel.onFallbackToggled(true)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.fallbackSaving)
        // Giá trị đang lưu chưa đổi cho tới khi ghi xong; lần bấm thứ hai bị bỏ qua.
        assertFalse(viewModel.uiState.value.fallbackEnabled)
        viewModel.onFallbackToggled(false)
        viewModel.onFallbackToggled(true)

        fallback.writeGate?.complete(Unit)
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.fallbackSaving)
        assertTrue(viewModel.uiState.value.fallbackEnabled)
        assertEquals(listOf(true), fallback.saved)
    }

    @Test
    fun `write failure keeps the old value, reports the error and does not crash`() = runTest(dispatcher) {
        advanceUntilIdle()
        fallback.writeFailure = IOException("disk full")

        viewModel.onFallbackToggled(true)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse("Lưu lỗi thì công tắc phải về giá trị cũ", state.fallbackEnabled)
        assertTrue(state.fallbackSaveFailed)
        assertFalse("Công tắc phải được mở khóa để thử lại", state.fallbackSaving)
        assertTrue(fallback.saved.isEmpty())
    }

    @Test
    fun `failed write can be retried and the error is cleared`() = runTest(dispatcher) {
        advanceUntilIdle()
        fallback.writeFailure = IOException("disk full")
        viewModel.onFallbackToggled(true)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.fallbackSaveFailed)

        fallback.writeFailure = null
        viewModel.onFallbackToggled(true)
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.fallbackEnabled)
        assertFalse(viewModel.uiState.value.fallbackSaveFailed)
        assertEquals(listOf(true), fallback.saved)
    }

    @Test
    fun `failing to turn fallback off keeps it on`() = runTest(dispatcher) {
        fallback.enabled.value = true
        advanceUntilIdle()
        fallback.writeFailure = IOException("disk full")

        viewModel.onFallbackToggled(false)
        advanceUntilIdle()

        assertTrue("Chưa tắt được thì vẫn đang bật và phải hiện đúng như vậy", viewModel.uiState.value.fallbackEnabled)
        assertTrue(viewModel.uiState.value.fallbackSaveFailed)
    }

    @Test
    fun `cancellation while saving is not swallowed and is not reported as an error`() = runTest(dispatcher) {
        advanceUntilIdle()
        fallback.writeFailure = CancellationException("cancelled")

        viewModel.onFallbackToggled(true)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.fallbackSaveFailed)
        assertFalse(state.fallbackSaving)
        assertFalse(state.fallbackEnabled)
    }

    @Test
    fun `read failure locks the switch and reports it instead of showing off as a real value`() = runTest(dispatcher) {
        // Dựng lại ViewModel với store lỗi ngay từ đầu.
        fallback.observeFailure = IOException("unreadable")
        val failing = ModelSelectionViewModel(
            ModelSelectionRepository(store, TaskModelResolver(store, keys), keys),
            fallback,
        )
        advanceUntilIdle()

        val state = failing.uiState.value
        assertTrue(state.fallbackReadFailed)
        assertFalse("Chưa biết giá trị thật nên công tắc vẫn khóa", state.fallbackLoaded)

        failing.onFallbackToggled(true)
        advanceUntilIdle()
        assertTrue(fallback.saved.isEmpty())
    }

    @Test
    fun `a transient read failure recovers on its own without a refresh`() = runTest(dispatcher) {
        fallback.observeFailure = IOException("unreadable")
        val recovering = ModelSelectionViewModel(
            ModelSelectionRepository(store, TaskModelResolver(store, keys), keys),
            fallback,
        )
        runCurrent()
        assertTrue(recovering.uiState.value.fallbackReadFailed)

        // Kho phục hồi và giá trị đang lưu là bật (router lúc này cũng đọc được "bật").
        fallback.observeFailure = null
        fallback.enabled.value = true
        advanceTimeBy(ModelSelectionViewModel.FALLBACK_RETRY_MILLIS + 1)
        runCurrent()

        val state = recovering.uiState.value
        assertFalse(state.fallbackReadFailed)
        assertTrue(state.fallbackLoaded)
        assertTrue(state.fallbackEnabled)
    }

    @Test
    fun `the store reporting an unreadable value locks the switch but keeps the last known value`() = runTest(dispatcher) {
        val setting = MutableStateFlow<Boolean?>(true)
        val flaky = object : FallbackPreferenceStore {
            override fun observe(): Flow<Boolean> = flow { emit(setting.value ?: false) }
            override fun observeSetting(): Flow<Boolean?> = setting
            override suspend fun setEnabled(enabled: Boolean) = Unit
        }
        val vm = ModelSelectionViewModel(ModelSelectionRepository(store, TaskModelResolver(store, keys), keys), flaky)
        runCurrent()
        assertTrue(vm.uiState.value.fallbackEnabled)

        setting.value = null
        runCurrent()

        assertTrue(vm.uiState.value.fallbackReadFailed)
        assertTrue("Không hiện tắt khi chưa chắc", vm.uiState.value.fallbackEnabled)

        setting.value = true
        runCurrent()
        assertFalse(vm.uiState.value.fallbackReadFailed)
    }

    @Test
    fun `refresh resumes observing after the stream ended because of a read failure`() = runTest(dispatcher) {
        fallback.observeFailure = IOException("unreadable")
        val recovering = ModelSelectionViewModel(
            ModelSelectionRepository(store, TaskModelResolver(store, keys), keys),
            fallback,
        )
        runCurrent()
        assertFalse("Đang trong các lượt tự thử lại thì chưa đánh dấu hết lượt", recovering.uiState.value.fallbackReadRetriesExhausted)

        advanceUntilIdle()
        assertFalse(recovering.uiState.value.fallbackEnabled)
        assertTrue("Hết 5 lượt tự thử thì báo dừng và chờ mở lại màn hình", recovering.uiState.value.fallbackReadRetriesExhausted)

        fallback.observeFailure = null
        fallback.enabled.value = true
        recovering.refresh()
        advanceUntilIdle()

        assertTrue(recovering.uiState.value.fallbackEnabled)
        assertFalse(recovering.uiState.value.fallbackReadRetriesExhausted)
    }

    private fun task(task: LlmTask) = viewModel.uiState.value.tasks.getValue(task)

    @Test
    fun `loads defaults for text tasks and an unselected image task`() = runTest(dispatcher) {
        assertTrue(viewModel.uiState.value.loading)
        viewModel.refresh()
        advanceUntilIdle()
        val state = viewModel.uiState.value
        assertFalse(state.loading)
        assertFalse(state.busy)
        assertEquals(mapOf(LlmProvider.GEMINI to true, LlmProvider.OPENAI to true), state.providerKeys)
        assertEquals("gemini-2.5-flash", task(LlmTask.WRITE_POST).modelInput)
        assertEquals(TaskModelStatus.READY, task(LlmTask.WRITE_POST).status)
        assertTrue(task(LlmTask.WRITE_POST).isDefault)
        assertEquals("gemini-2.5-flash-lite", task(LlmTask.CLASSIFY_COMMENT).modelInput)
        assertEquals(TaskModelStatus.NOT_SELECTED, task(LlmTask.GENERATE_IMAGE).status)
        assertEquals("", task(LlmTask.GENERATE_IMAGE).modelInput)
    }

    @Test
    fun `changing provider suggests that provider's first model and leaves other tasks alone`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.onProviderSelected(LlmTask.WRITE_POST, LlmProvider.OPENAI)
        assertEquals(LlmProvider.OPENAI, task(LlmTask.WRITE_POST).provider)
        assertEquals("gpt-6-luna", task(LlmTask.WRITE_POST).modelInput)
        assertEquals(listOf("gpt-6-luna", "gpt-6.1-terra"), task(LlmTask.WRITE_POST).suggestions)
        assertEquals(LlmProvider.GEMINI, task(LlmTask.CLASSIFY_COMMENT).provider)
        // Chưa lưu thì chưa ghi gì xuống store.
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun `provider without key cannot be selected and shows the missing key message`() = runTest(dispatcher) {
        keys.configured -= LlmProvider.OPENAI
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.onProviderSelected(LlmTask.WRITE_POST, LlmProvider.OPENAI)
        assertEquals(LlmProvider.GEMINI, task(LlmTask.WRITE_POST).provider)
        assertEquals(ModelSelectionMessage.MISSING_API_KEY, task(LlmTask.WRITE_POST).message)
    }

    @Test
    fun `saves a selection and reloads status from storage`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.onProviderSelected(LlmTask.WRITE_POST, LlmProvider.OPENAI)
        viewModel.onModelEdited(LlmTask.WRITE_POST, "gpt-6.1-terra")
        viewModel.save(LlmTask.WRITE_POST)
        assertTrue(viewModel.uiState.value.busy)
        advanceUntilIdle()
        assertEquals(TaskModelSelection(LlmProvider.OPENAI, "gpt-6.1-terra"), store.values[LlmTask.WRITE_POST])
        assertEquals(ModelSelectionMessage.SAVED, task(LlmTask.WRITE_POST).message)
        assertFalse(task(LlmTask.WRITE_POST).isDefault)
        assertEquals(TaskModelStatus.READY, task(LlmTask.WRITE_POST).status)
        assertEquals(1, store.saveCalls)
    }

    @Test
    fun `rejects invalid input with a specific message and does not write`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.onModelEdited(LlmTask.GENERATE_IMAGE, "gemini-2.5-flash")
        viewModel.save(LlmTask.GENERATE_IMAGE)
        advanceUntilIdle()
        assertEquals(ModelSelectionMessage.INCOMPATIBLE, task(LlmTask.GENERATE_IMAGE).message)
        viewModel.onModelEdited(LlmTask.GENERATE_IMAGE, "")
        viewModel.save(LlmTask.GENERATE_IMAGE)
        advanceUntilIdle()
        assertEquals(ModelSelectionMessage.EMPTY, task(LlmTask.GENERATE_IMAGE).message)
        viewModel.onModelEdited(LlmTask.WRITE_POST, "not valid!")
        viewModel.save(LlmTask.WRITE_POST)
        advanceUntilIdle()
        assertEquals(ModelSelectionMessage.INVALID_FORMAT, task(LlmTask.WRITE_POST).message)
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun `editing a model clears the previous message`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.onModelEdited(LlmTask.WRITE_POST, "")
        viewModel.save(LlmTask.WRITE_POST)
        advanceUntilIdle()
        assertEquals(ModelSelectionMessage.EMPTY, task(LlmTask.WRITE_POST).message)
        viewModel.onModelEdited(LlmTask.WRITE_POST, "gemini-2.5-flash")
        assertNull(task(LlmTask.WRITE_POST).message)
    }

    @Test
    fun `key deleted after saving puts the task in needs key state on refresh without losing the draft`() = runTest(dispatcher) {
        store.values[LlmTask.WRITE_POST] = TaskModelSelection(LlmProvider.OPENAI, "gpt-6-luna")
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(TaskModelStatus.READY, task(LlmTask.WRITE_POST).status)
        viewModel.onModelEdited(LlmTask.CLASSIFY_COMMENT, "gemini-2.5-flash")
        keys.configured -= LlmProvider.OPENAI
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(TaskModelStatus.NEEDS_API_KEY, task(LlmTask.WRITE_POST).status)
        assertEquals(LlmProvider.OPENAI, task(LlmTask.WRITE_POST).provider)
        assertEquals(false, viewModel.uiState.value.providerKeys[LlmProvider.OPENAI])
        assertEquals("gemini-2.5-flash", task(LlmTask.CLASSIFY_COMMENT).modelInput)
    }

    @Test
    fun `refresh drops stale messages so they do not contradict the new status`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.reset(LlmTask.WRITE_POST)
        advanceUntilIdle()
        assertEquals(ModelSelectionMessage.RESET, task(LlmTask.WRITE_POST).message)
        keys.configured -= LlmProvider.GEMINI
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(TaskModelStatus.NEEDS_API_KEY, task(LlmTask.WRITE_POST).status)
        assertNull(task(LlmTask.WRITE_POST).message)
    }

    @Test
    fun `reset returns a text task to default and clears an image selection`() = runTest(dispatcher) {
        store.values[LlmTask.WRITE_POST] = TaskModelSelection(LlmProvider.OPENAI, "gpt-6-luna")
        store.values[LlmTask.GENERATE_IMAGE] = TaskModelSelection(LlmProvider.GEMINI, "gemini-3.1-flash-lite-image")
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(TaskModelStatus.READY, task(LlmTask.GENERATE_IMAGE).status)
        viewModel.reset(LlmTask.WRITE_POST)
        advanceUntilIdle()
        viewModel.reset(LlmTask.GENERATE_IMAGE)
        advanceUntilIdle()
        assertEquals("gemini-2.5-flash", task(LlmTask.WRITE_POST).modelInput)
        assertTrue(task(LlmTask.WRITE_POST).isDefault)
        assertEquals(ModelSelectionMessage.RESET, task(LlmTask.GENERATE_IMAGE).message)
        assertEquals(TaskModelStatus.NOT_SELECTED, task(LlmTask.GENERATE_IMAGE).status)
        assertTrue(store.values.isEmpty())
    }

    @Test
    fun `storage failure reports an error only on the task being saved and does not leave the screen busy`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        store.failure = IllegalStateException("disk")
        viewModel.save(LlmTask.WRITE_POST)
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.busy)
        assertEquals(ModelSelectionMessage.ERROR, task(LlmTask.WRITE_POST).message)
        assertNull(task(LlmTask.CLASSIFY_COMMENT).message)
        assertNull(task(LlmTask.GENERATE_IMAGE).message)
        store.failure = null
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(TaskModelStatus.READY, task(LlmTask.WRITE_POST).status)
    }

    @Test
    fun `initial load failure is exposed and retry succeeds`() = runTest(dispatcher) {
        store.failure = IllegalStateException("disk")
        viewModel.refresh()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.loadFailed)
        assertFalse(viewModel.uiState.value.loading)
        store.failure = null
        viewModel.refresh()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.loadFailed)
        assertEquals(3, viewModel.uiState.value.tasks.size)
    }

    @Test
    fun `reset failure is reported only on its own task`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        store.failure = IllegalStateException("disk")
        viewModel.reset(LlmTask.CLASSIFY_COMMENT)
        advanceUntilIdle()
        assertEquals(ModelSelectionMessage.ERROR, task(LlmTask.CLASSIFY_COMMENT).message)
        assertNull(task(LlmTask.WRITE_POST).message)
        assertNull(task(LlmTask.GENERATE_IMAGE).message)
    }

    @Test
    fun `refresh requested while busy runs after the current operation and picks up key changes`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(TaskModelStatus.READY, task(LlmTask.WRITE_POST).status)
        viewModel.save(LlmTask.WRITE_POST)
        assertTrue(viewModel.uiState.value.busy)
        // Người dùng sang màn API key, xóa key rồi quay lại trong lúc lưu: onStart gọi refresh khi còn bận.
        keys.configured -= LlmProvider.GEMINI
        viewModel.refresh()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.busy)
        assertEquals(false, viewModel.uiState.value.providerKeys[LlmProvider.GEMINI])
        assertEquals(TaskModelStatus.NEEDS_API_KEY, task(LlmTask.WRITE_POST).status)
    }

    @Test
    fun `pending refresh also runs when the busy operation fails`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        store.saveFailure = IllegalStateException("disk")
        viewModel.save(LlmTask.WRITE_POST)
        viewModel.refresh()
        keys.configured -= LlmProvider.GEMINI
        advanceUntilIdle()
        assertEquals(false, viewModel.uiState.value.providerKeys[LlmProvider.GEMINI])
        assertEquals(TaskModelStatus.NEEDS_API_KEY, task(LlmTask.WRITE_POST).status)
        assertFalse(viewModel.uiState.value.busy)
    }

    @Test
    fun `saving an unknown model with a doubtful name saves it and shows the warning message`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.onModelEdited(LlmTask.GENERATE_IMAGE, "my-custom-model")
        viewModel.save(LlmTask.GENERATE_IMAGE)
        advanceUntilIdle()
        assertEquals(ModelSelectionMessage.SAVED_WITH_WARNING, task(LlmTask.GENERATE_IMAGE).message)
        assertEquals("my-custom-model", store.values[LlmTask.GENERATE_IMAGE]?.modelId)
        assertEquals(TaskModelStatus.READY, task(LlmTask.GENERATE_IMAGE).status)
    }

    @Test
    fun `gemini id that the router would reject is refused at save time`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.onModelEdited(LlmTask.WRITE_POST, "tunedModels/my-model")
        viewModel.save(LlmTask.WRITE_POST)
        advanceUntilIdle()
        assertEquals(ModelSelectionMessage.INVALID_FORMAT, task(LlmTask.WRITE_POST).message)
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun `operations are ignored while another one is running`() = runTest(dispatcher) {
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.onModelEdited(LlmTask.WRITE_POST, "gemini-2.5-flash-lite")
        viewModel.save(LlmTask.WRITE_POST)
        viewModel.save(LlmTask.WRITE_POST)
        viewModel.reset(LlmTask.CLASSIFY_COMMENT)
        advanceUntilIdle()
        assertEquals(1, store.saveCalls)
        assertTrue(LlmTask.CLASSIFY_COMMENT !in store.values)
    }
}
