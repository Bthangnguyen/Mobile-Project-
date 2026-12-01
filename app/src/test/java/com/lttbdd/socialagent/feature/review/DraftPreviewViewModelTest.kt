package com.lttbdd.socialagent.feature.review

import androidx.lifecycle.SavedStateHandle
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.ai.ContentAgent
import com.lttbdd.socialagent.core.model.AgentEvent
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.RewriteInstruction
import com.lttbdd.socialagent.core.model.TopicBrief
import com.lttbdd.socialagent.data.review.PrePublishWarningType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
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

@OptIn(ExperimentalCoroutinesApi::class)
class DraftPreviewViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var fakeRepository: FakeDraftEditorRepository
    private lateinit var fakeContentAgent: ControllableContentAgent

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeRepository = FakeDraftEditorRepository(
            initialDrafts = listOf(
                Draft(
                    id = "draft-fb",
                    topicId = "topic-1",
                    channel = ChannelType.FACEBOOK,
                    text = "Bài nháp ban đầu cho Facebook",
                    imageUri = "content://com.lttbdd.socialagent.draft-images/old.png",
                    approved = true,
                ),
            ),
        )
        fakeContentAgent = ControllableContentAgent()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(handle: SavedStateHandle): DraftPreviewViewModel =
        DraftPreviewViewModel(fakeRepository, fakeContentAgent, handle)

    @Test
    fun `missing or unknown draftId sets isDraftNotFound true`() = runTest {
        val noArgVm = createViewModel(SavedStateHandle())
        advanceUntilIdle()
        assertTrue(noArgVm.uiState.value.isDraftNotFound)
        assertNull(noArgVm.uiState.value.draft)

        val unknownVm = createViewModel(
            SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "unknown-id")),
        )
        advanceUntilIdle()
        assertTrue(unknownVm.uiState.value.isDraftNotFound)
    }

    @Test
    fun `switching preview channel does not change draft channel or block valid Facebook save`() = runTest {
        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-fb"))
        val viewModel = createViewModel(handle)
        advanceUntilIdle()

        val longFacebookText = "a".repeat(3_500)
        viewModel.onTextChanged(longFacebookText)
        viewModel.onChannelPreviewSelected(ChannelType.LINKEDIN)

        val previewState = viewModel.uiState.value
        assertEquals(ChannelType.LINKEDIN, previewState.selectedChannel)
        // Bộ đếm xem trước theo LinkedIn báo vượt 500 ký tự
        assertTrue(previewState.characterCount.isOverLimit)
        assertEquals(500, previewState.characterCount.excessChars)
        // Nhưng vẫn cho phép lưu vì kênh thật của bản nháp là FACEBOOK (giới hạn 63.206)
        assertTrue(previewState.canSave)
        assertNull(previewState.textErrorRes)

        viewModel.onSaveClicked()
        advanceUntilIdle()

        val savedState = viewModel.uiState.value
        assertEquals(ChannelType.FACEBOOK, savedState.draft?.channel)
        assertEquals(longFacebookText, savedState.draft?.text)
        assertFalse(savedState.draft?.approved ?: true)
        assertEquals(
            DraftPreviewEvent.ShowMessage(R.string.preview_save_success),
            viewModel.events.first(),
        )
    }

    @Test
    fun `manual edit, reset, and save update state and revoke approval`() = runTest {
        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-fb"))
        val viewModel = createViewModel(handle)
        advanceUntilIdle()

        viewModel.onTextChanged("Nội dung sửa tay")
        assertTrue(viewModel.uiState.value.hasUnsavedChanges)
        assertTrue(viewModel.uiState.value.canSave)

        viewModel.onResetEdits()
        assertEquals("Bài nháp ban đầu cho Facebook", viewModel.uiState.value.editedText)
        assertFalse(viewModel.uiState.value.hasUnsavedChanges)

        viewModel.onTextChanged("Nội dung cuối cùng")
        viewModel.onSaveClicked()
        advanceUntilIdle()

        val savedState = viewModel.uiState.value
        assertFalse(savedState.hasUnsavedChanges)
        assertEquals("Nội dung cuối cùng", savedState.draft?.text)
        assertFalse(savedState.draft?.approved ?: true)
    }

    @Test
    fun `storage failure during save emits preview_save_failed without crashing`() = runTest {
        fakeRepository.failNextSaveWithStorageError = true
        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-fb"))
        val viewModel = createViewModel(handle)
        advanceUntilIdle()

        viewModel.onTextChanged("Nội dung mới")
        viewModel.onSaveClicked()
        advanceUntilIdle()

        assertEquals(
            DraftPreviewEvent.ShowMessage(R.string.preview_save_failed),
            viewModel.events.first(),
        )
    }

    @Test
    fun `history failure during save still updates draft and emits preview_save_success_without_history`() = runTest {
        fakeRepository.failNextSaveHistoryOnly = true
        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-fb"))
        val viewModel = createViewModel(handle)
        advanceUntilIdle()

        viewModel.onTextChanged("Nội dung đã sửa nhưng lỗi lịch sử")
        viewModel.onSaveClicked()
        advanceUntilIdle()

        assertEquals("Nội dung đã sửa nhưng lỗi lịch sử", viewModel.uiState.value.draft?.text)
        assertFalse(viewModel.uiState.value.draft?.approved ?: true)
        assertEquals(
            DraftPreviewEvent.ShowMessage(R.string.preview_save_success_without_history),
            viewModel.events.first(),
        )
    }

    @Test
    fun `draft with active publishing post locks editing`() = runTest {
        fakeRepository.activePublishingDraftIds.add("draft-fb")
        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-fb"))
        val viewModel = createViewModel(handle)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.isEditingLockedByPublishing)
        assertFalse(state.canSave)
        assertFalse(state.canRewriteParagraph)
        assertFalse(state.canRegenerateImage)

        viewModel.onTextChanged("Thử sửa khi đang khóa")
        assertEquals("Bài nháp ban đầu cho Facebook", viewModel.uiState.value.editedText)
    }

    @Test
    fun `SavedStateHandle restores normal text but skips oversized text to avoid TransactionTooLargeException`() = runTest {
        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-fb"))
        val firstVm = createViewModel(handle)
        advanceUntilIdle()

        firstVm.onTextChanged("Chưa kịp lưu")
        firstVm.onChannelPreviewSelected(ChannelType.LINKEDIN)

        val restoredVm = createViewModel(handle)
        advanceUntilIdle()
        assertEquals("Chưa kịp lưu", restoredVm.uiState.value.editedText)
        assertEquals(ChannelType.LINKEDIN, restoredVm.uiState.value.selectedChannel)

        // Nội dung vượt ngưỡng MAX_SAVED_STATE_CHARS không bị đẩy vào SavedStateHandle
        val hugeText = "x".repeat(DraftPreviewViewModel.MAX_SAVED_STATE_CHARS + 500)
        restoredVm.onTextChanged(hugeText)
        val afterProcessDeathVm = createViewModel(handle)
        advanceUntilIdle()
        assertEquals("Bài nháp ban đầu cho Facebook", afterProcessDeathVm.uiState.value.editedText)
    }

    @Test
    fun `prePublishWarnings updates in real time as user edits draft text`() = runTest {
        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-fb"))
        val viewModel = createViewModel(handle)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.prePublishWarnings.isEmpty())

        viewModel.onTextChanged("Tăng 60% lượt xem, nhắn 0912345678")
        assertEquals(
            setOf(PrePublishWarningType.PERSONAL_INFO, PrePublishWarningType.UNSOURCED_STATISTIC),
            viewModel.uiState.value.prePublishWarnings.map { it.type }.toSet(),
        )

        viewModel.onTextChanged("Theo báo cáo Q3, lượt xem tăng 60%.")
        assertTrue(viewModel.uiState.value.prePublishWarnings.isEmpty())
    }

    @Test
    fun `rewriteParagraph replaces only selected paragraph, saves to repo, and revokes approval`() = runTest {
        fakeRepository.seed(
            Draft(
                id = "draft-multi",
                topicId = "topic-multi",
                channel = ChannelType.FACEBOOK,
                text = "Hook ban đầu.\n\nĐoạn thân bài dài dòng.\n\nLời kêu gọi hành động.",
                approved = true,
            ),
        )
        fakeContentAgent.onRewrite = { _, paragraph, instruction ->
            assertEquals("Đoạn thân bài dài dòng.", paragraph)
            assertEquals(RewriteInstruction.SHORTER, instruction)
            "Đoạn thân bài súc tích."
        }

        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-multi"))
        val viewModel = createViewModel(handle)
        advanceUntilIdle()

        assertEquals(3, viewModel.uiState.value.paragraphs.size)
        viewModel.onParagraphSelected(1)
        viewModel.onRewriteParagraphClicked(RewriteInstruction.SHORTER)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        val expectedText = "Hook ban đầu.\n\nĐoạn thân bài súc tích.\n\nLời kêu gọi hành động."
        assertFalse(state.isRewritingParagraph)
        assertEquals(expectedText, state.editedText)
        assertEquals(expectedText, state.draft?.text)
        assertFalse(state.draft?.approved ?: true)
        assertFalse(state.hasUnsavedChanges)
        assertEquals(
            DraftPreviewEvent.ShowMessage(R.string.preview_rewrite_success),
            viewModel.events.first(),
        )
    }

    @Test
    fun `rewriteParagraph error keeps existing content and approval intact and shows friendly error`() = runTest {
        fakeContentAgent.onRewrite = { _, _, _ ->
            throw IllegalStateException("Secret API key sk-123 failed")
        }
        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-fb"))
        val viewModel = createViewModel(handle)
        advanceUntilIdle()

        viewModel.onRewriteParagraphClicked(RewriteInstruction.NEW_HOOK)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isRewritingParagraph)
        assertEquals("Bài nháp ban đầu cho Facebook", state.editedText)
        assertEquals("Bài nháp ban đầu cho Facebook", state.draft?.text)
        assertTrue(state.draft?.approved == true)
        assertEquals(
            DraftPreviewEvent.ShowMessage(R.string.preview_rewrite_failed),
            viewModel.events.first(),
        )
    }

    @Test
    fun `duplicate rewrite clicks are ignored while in-flight and cancel stops the job cleanly`() = runTest {
        val gate = CompletableDeferred<String>()
        var rewriteCalls = 0
        fakeContentAgent.onRewrite = { _, _, _ ->
            rewriteCalls++
            gate.await()
        }

        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-fb"))
        val viewModel = createViewModel(handle)
        advanceUntilIdle()

        viewModel.onRewriteParagraphClicked(RewriteInstruction.MORE_FORMAL)
        runCurrent()
        assertTrue(viewModel.uiState.value.isRewritingParagraph)
        assertFalse(viewModel.uiState.value.canRewriteParagraph)

        // Bấm lặp trong lúc đang chạy phải bị chặn
        viewModel.onRewriteParagraphClicked(RewriteInstruction.SHORTER)
        runCurrent()
        assertEquals(1, rewriteCalls)

        // Huỷ yêu cầu đang chạy
        viewModel.onCancelRewriteClicked()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.isRewritingParagraph)
        assertEquals("Bài nháp ban đầu cho Facebook", viewModel.uiState.value.editedText)
    }

    @Test
    fun `regenerateImage updates imageUri, revokes approval, and preserves unsaved text edits`() = runTest {
        val newUri = "content://com.lttbdd.socialagent.draft-images/new-image.png"
        fakeContentAgent.onRegenerateImage = { draft ->
            assertEquals("Nội dung người dùng đang sửa dở", draft.text)
            newUri
        }

        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-fb"))
        val viewModel = createViewModel(handle)
        advanceUntilIdle()

        viewModel.onTextChanged("Nội dung người dùng đang sửa dở")
        viewModel.onRegenerateImageClicked()
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isRegeneratingImage)
        assertEquals(newUri, state.draft?.imageUri)
        assertFalse(state.draft?.approved ?: true)
        // Văn bản đang sửa dở của người dùng không bị mất khi sinh lại ảnh
        assertEquals("Nội dung người dùng đang sửa dở", state.editedText)
        assertTrue(state.hasUnsavedChanges)
        assertEquals(
            DraftPreviewEvent.ShowMessage(R.string.preview_regenerate_image_success),
            viewModel.events.first(),
        )
    }

    @Test
    fun `regenerateImage error keeps old imageUri intact and blocks duplicate clicks while running`() = runTest {
        val gate = CompletableDeferred<String>()
        var regenCalls = 0
        fakeContentAgent.onRegenerateImage = {
            regenCalls++
            gate.await()
        }

        val handle = SavedStateHandle(mapOf(DraftPreviewViewModel.ARG_DRAFT_ID to "draft-fb"))
        val viewModel = createViewModel(handle)
        advanceUntilIdle()

        viewModel.onRegenerateImageClicked()
        runCurrent()
        assertTrue(viewModel.uiState.value.isRegeneratingImage)
        assertFalse(viewModel.uiState.value.canRegenerateImage)

        viewModel.onRegenerateImageClicked()
        runCurrent()
        assertEquals(1, regenCalls)

        gate.completeExceptionally(IllegalStateException("Provider timeout"))
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isRegeneratingImage)
        assertEquals("content://com.lttbdd.socialagent.draft-images/old.png", state.draft?.imageUri)
        assertTrue(state.draft?.approved == true)
        assertEquals(
            DraftPreviewEvent.ShowMessage(R.string.preview_regenerate_image_failed),
            viewModel.events.first(),
        )
    }

    private class ControllableContentAgent : ContentAgent {
        var onRewrite: suspend (Draft, String, RewriteInstruction) -> String = { _, p, _ -> p }
        var onRegenerateImage: suspend (Draft) -> String = { "content://com.lttbdd.socialagent.draft-images/default.png" }

        override fun generate(brief: TopicBrief): Flow<AgentEvent> = emptyFlow()
        override fun regenerate(brief: TopicBrief, channel: ChannelType): Flow<AgentEvent> = emptyFlow()
        override suspend fun rewriteParagraph(
            draft: Draft,
            paragraph: String,
            instruction: RewriteInstruction,
        ): String = onRewrite(draft, paragraph, instruction)

        override suspend fun regenerateImage(draft: Draft): String = onRegenerateImage(draft)
    }

    private class FakeDraftEditorRepository(
        initialDrafts: List<Draft>,
    ) : DraftEditorRepository {
        private val store = initialDrafts.associateBy { it.id }.toMutableMap()
        val activePublishingDraftIds = mutableSetOf<String>()
        var failNextSaveWithStorageError = false
        var failNextSaveHistoryOnly = false

        fun seed(draft: Draft) {
            store[draft.id] = draft
        }

        override suspend fun getDraft(draftId: String): Draft? = store[draftId]

        override suspend fun hasActivePublishingPosts(draftId: String): Boolean =
            draftId in activePublishingDraftIds

        override suspend fun saveEditedDraft(draftId: String, newText: String): DraftSaveResult {
            if (failNextSaveWithStorageError) {
                failNextSaveWithStorageError = false
                return DraftSaveResult.StorageError(IllegalStateException("Simulated DB failure"))
            }
            val current = store[draftId] ?: return DraftSaveResult.NotFound
            if (draftId in activePublishingDraftIds) return DraftSaveResult.BlockedByActivePublish
            if (newText.isBlank()) return DraftSaveResult.BlockedBlankContent
            if (DraftCharacterCounter.evaluate(newText, current.channel).isOverLimit) {
                return DraftSaveResult.BlockedOverLimit
            }
            val updated = current.copy(text = newText, approved = false)
            store[draftId] = updated
            if (failNextSaveHistoryOnly) {
                failNextSaveHistoryOnly = false
                return DraftSaveResult.SavedWithoutHistory(updated, IllegalStateException("Simulated history error"))
            }
            return DraftSaveResult.Saved(updated)
        }

        override suspend fun saveRegeneratedImage(draftId: String, newImageUri: String): DraftSaveResult {
            if (failNextSaveWithStorageError) {
                failNextSaveWithStorageError = false
                return DraftSaveResult.StorageError(IllegalStateException("Simulated DB failure"))
            }
            val current = store[draftId] ?: return DraftSaveResult.NotFound
            if (draftId in activePublishingDraftIds) return DraftSaveResult.BlockedByActivePublish
            if (newImageUri.isBlank()) return DraftSaveResult.BlockedBlankContent
            val updated = current.copy(imageUri = newImageUri, approved = false)
            store[draftId] = updated
            return DraftSaveResult.Saved(updated)
        }
    }
}
