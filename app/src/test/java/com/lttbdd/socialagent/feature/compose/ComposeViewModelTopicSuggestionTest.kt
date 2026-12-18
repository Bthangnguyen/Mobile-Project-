package com.lttbdd.socialagent.feature.compose

import androidx.lifecycle.SavedStateHandle
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.data.imageinput.FakeImageImportRepository
import com.lttbdd.socialagent.data.source.FakeSourceArticleRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** Chọn một gợi ý topic trên màn Tạo bài (#61): chỉ điền Topic, không chạy agent. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposeViewModelTopicSuggestionTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var savedStateHandle: SavedStateHandle
    private lateinit var viewModel: ComposeViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        savedStateHandle = SavedStateHandle()
        viewModel = ComposeViewModel(savedStateHandle, FakeSourceArticleRepository(), FakeImageImportRepository())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val form get() = viewModel.uiState.value.formState

    @Test
    fun `selected suggestion replaces only the topic and does not submit`() = runTest(dispatcher) {
        viewModel.onTopicChanged("Topic cũ")
        viewModel.onGoalChanged("Tăng tương tác")
        viewModel.onAudienceChanged("Sinh viên")
        viewModel.onToneChanged("friendly")
        viewModel.onLanguageChanged(ContentLanguage.EN)
        viewModel.onChannelToggled(ChannelType.LINKEDIN, true)

        viewModel.onTopicSuggestionSelected("  Mẹo viết bài LinkedIn  ")
        advanceUntilIdle()

        assertEquals("Mẹo viết bài LinkedIn", form.topic)
        assertNull(form.topicError)
        assertEquals("Tăng tương tác", form.goal)
        assertEquals("Sinh viên", form.audience)
        assertEquals("friendly", form.tone)
        assertEquals(ContentLanguage.EN, form.language)
        assertEquals(setOf(ChannelType.LINKEDIN), form.selectedChannels)
        assertEquals("Mẹo viết bài LinkedIn", savedStateHandle.get<String>("compose_topic"))
        assertFalse(viewModel.uiState.value.isSubmitting)
        assertNull("Không được tự gửi tạo bài", withTimeoutOrNull(1) { viewModel.events.first() })
    }

    @Test
    fun `empty suggestion is ignored`() = runTest(dispatcher) {
        viewModel.onTopicChanged("Giữ nguyên")

        viewModel.onTopicSuggestionSelected("   ")
        viewModel.onTopicSuggestionSelected(null)

        assertEquals("Giữ nguyên", form.topic)
    }
}
