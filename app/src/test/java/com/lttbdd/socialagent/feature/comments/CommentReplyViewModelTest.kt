package com.lttbdd.socialagent.feature.comments

import androidx.lifecycle.SavedStateHandle
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.data.comments.CommentReplyException
import com.lttbdd.socialagent.data.comments.CommentReplyOperations
import com.lttbdd.socialagent.data.comments.ReplyDelivery
import com.lttbdd.socialagent.data.comments.ReplyFailure
import com.lttbdd.socialagent.data.comments.ReplyLanguage
import com.lttbdd.socialagent.data.comments.ReplySent
import com.lttbdd.socialagent.data.comments.ReplyTone
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyDecision
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyOutcome
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyReason
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CommentReplyViewModelTest {
    @Before fun setUp() { Dispatchers.setMain(StandardTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun unresolved() = AutoReplyDecision(ChannelType.FACEBOOK, "7", "123", "123_1", 100,
        AutoReplyOutcome.UNKNOWN, AutoReplyReason.DELIVERY_UNKNOWN)

    @Test fun initialReceiptReadFailureIsUnknownAndRecoversAfterRetry() = runTest {
        val fake = FakeReplies().apply { failReviewRead = true }
        val vm = open(fake)
        advanceUntilIdle()
        vm.edit("Keep draft")
        assertEquals(ReplyFailure.DELIVERY_UNKNOWN, vm.uiState.value.error)
        assertTrue(vm.uiState.value.reviewUnavailable)
        assertFalse(vm.uiState.value.canSend)
        fake.failReviewRead = false
        vm.retryContext()
        advanceUntilIdle()
        assertNull(vm.uiState.value.error)
        assertFalse(vm.uiState.value.reviewUnavailable)
        assertEquals("Keep draft", vm.uiState.value.text)
        assertTrue(vm.uiState.value.canSend)
    }

    @Test fun receiptReadFailureDuringReloadKeepsDraftAndSendLocked() = runTest {
        val fake = FakeReplies()
        val vm = open(fake)
        advanceUntilIdle()
        vm.edit("Existing edited draft")
        fake.failReviewRead = true
        vm.retryContext()
        advanceUntilIdle()
        assertEquals(ReplyFailure.DELIVERY_UNKNOWN, vm.uiState.value.error)
        assertTrue(vm.uiState.value.reviewUnavailable)
        assertFalse(vm.uiState.value.canSend)
        assertEquals("Existing edited draft", vm.uiState.value.text)
        assertTrue(fake.sends.isEmpty())
    }

    @Test fun actualDeliveryAccountFailureStillReportsAccount() = runTest {
        val fake = FakeReplies().apply { deliveryFailure = CommentReplyException(ReplyFailure.ACCOUNT) }
        val vm = open(fake)
        advanceUntilIdle()
        assertEquals(ReplyFailure.ACCOUNT, vm.uiState.value.error)
        assertFalse(vm.uiState.value.reviewUnavailable)
        assertFalse(vm.uiState.value.canSend)
    }

    @Test fun receiptReadFailureStaysLockedEvenIfAiClearsError() = runTest {
        val fake = FakeReplies().apply {
            sendFailure = CommentReplyException(ReplyFailure.ACCOUNT)
            receiptOnFailure = unresolved()
            failReviewAfterSend = true
        }
        val vm = open(fake)
        advanceUntilIdle()
        vm.edit("Keep draft")
        vm.send()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.reviewUnavailable)
        assertFalse(vm.uiState.value.canSend)
        vm.suggest("vi")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.reviewUnavailable)
        assertFalse(vm.uiState.value.canSend)
        fake.failReviewRead = false
        vm.retryContext()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.reviewUnavailable)
        assertEquals(fake.review, vm.uiState.value.pendingReview)
        assertFalse(vm.uiState.value.canSend)
    }

    @Test fun accountErrorAfterBeforeSendRefreshesUnknownImmediately() = runTest {
        assertReceiptAfterSendFailure(ReplyFailure.ACCOUNT)
    }

    @Test fun permissionErrorAfterBeforeSendRefreshesUnknownImmediately() = runTest {
        assertReceiptAfterSendFailure(ReplyFailure.PERMISSION)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.assertReceiptAfterSendFailure(failure: ReplyFailure) {
        val expected = unresolved()
        val fake = FakeReplies().apply {
            sendFailure = CommentReplyException(failure)
            receiptOnFailure = expected
        }
        val vm = open(fake)
        advanceUntilIdle()
        vm.edit("Keep edited reply")
        assertTrue(vm.uiState.value.canSend)
        vm.send()
        advanceUntilIdle()
        assertEquals(failure, vm.uiState.value.error)
        assertEquals(expected, vm.uiState.value.pendingReview)
        assertFalse(vm.uiState.value.canSend)
        assertEquals("Keep edited reply", vm.uiState.value.text)
        vm.send()
        assertEquals(1, fake.sends.size)
        val reopened = open(fake)
        advanceUntilIdle()
        reopened.edit("Still blocked")
        assertEquals(expected, reopened.uiState.value.pendingReview)
        assertFalse(reopened.uiState.value.canSend)
    }

    @Test fun reopeningUnknownLocksSendEvenAfterEditingAndAiDraft() = runTest {
        val fake = FakeReplies().apply { review = unresolved() }
        val vm = open(fake)
        advanceUntilIdle()
        assertEquals(fake.review, vm.uiState.value.pendingReview)
        vm.edit("Draft")
        vm.suggest("vi")
        advanceUntilIdle()
        assertFalse(vm.uiState.value.canSend)
        vm.send()
        assertTrue(fake.sends.isEmpty())
    }

    @Test fun checkedNotSentPreservesDraftAndRequiresSeparateSendPress() = runTest {
        val expected = unresolved()
        val fake = FakeReplies().apply { review = expected }
        val vm = open(fake)
        advanceUntilIdle()
        vm.edit("Latest edited draft")
        vm.resolveReview(false, expected)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.canSend)
        assertEquals("Latest edited draft", vm.uiState.value.text)
        assertTrue(fake.sends.isEmpty())
        vm.send()
        advanceUntilIdle()
        assertEquals("Latest edited draft", fake.sends.single().second)
    }

    @Test fun checkedSentMarksRepliedWithoutCallingSend() = runTest {
        val expected = unresolved()
        val fake = FakeReplies().apply { review = expected }
        val vm = open(fake)
        advanceUntilIdle()
        vm.resolveReview(true, expected)
        advanceUntilIdle()
        assertEquals(CommentStatus.REPLIED, vm.uiState.value.comment!!.status)
        assertFalse(vm.uiState.value.canSend)
        assertTrue(fake.sends.isEmpty())
        val reopened = open(fake)
        advanceUntilIdle()
        reopened.edit("Must not send")
        assertFalse(reopened.uiState.value.canSend)
    }

    @Test fun failedOrStaleConfirmationKeepsDraftAndSendLocked() = runTest {
        val expected = unresolved()
        val fake = FakeReplies().apply { review = expected; reviewFailure = true }
        val vm = open(fake)
        advanceUntilIdle()
        vm.edit("Keep this draft")
        vm.resolveReview(false, expected)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.canSend)
        assertEquals("Keep this draft", vm.uiState.value.text)
        fake.reviewFailure = false
        fake.review = expected.copy(atMillis = 200)
        vm.retryContext()
        advanceUntilIdle()
        vm.resolveReview(false, expected)
        advanceUntilIdle()
        assertEquals(fake.review, vm.uiState.value.pendingReview)
        assertTrue(fake.sends.isEmpty())
    }

    @Test fun languageDefaultsToCommentAndCanBeSelectedExplicitly() = runTest {
        val fake = FakeReplies()
        val vm = open(fake)
        advanceUntilIdle()
        assertEquals(ReplyLanguage.COMMENT, vm.uiState.value.language)
        vm.suggest()
        advanceUntilIdle()
        assertEquals("auto", fake.suggestions.last().language)
        for (language in listOf(ReplyLanguage.VI, ReplyLanguage.EN)) {
            vm.selectLanguage(language)
            vm.suggest()
            advanceUntilIdle()
            assertEquals(language.code, fake.suggestions.last().language)
        }
        assertTrue(fake.sends.isEmpty())
    }

    @Test fun specificAiFailuresKeepDraftAndNeverSend() = runTest {
        val fake = FakeReplies()
        val vm = open(fake)
        advanceUntilIdle()
        for (failure in listOf(ReplyFailure.AI_MISSING_KEY, ReplyFailure.AI_AUTHENTICATION, ReplyFailure.AI_PERMISSION,
            ReplyFailure.AI_BUDGET_DAILY, ReplyFailure.AI_BUDGET_MONTHLY, ReplyFailure.AI_BUDGET_UNAVAILABLE,
            ReplyFailure.AI_TIMEOUT, ReplyFailure.AI_NETWORK, ReplyFailure.AI_DEMO)) {
            vm.edit("Keep this edited reply")
            fake.aiFailure = CommentReplyException(failure)
            vm.suggest()
            advanceUntilIdle()
            assertEquals(failure, vm.uiState.value.error)
            assertEquals("Keep this edited reply", vm.uiState.value.text)
            assertFalse(vm.uiState.value.isGenerating)
        }
        assertTrue(fake.sends.isEmpty())
    }

    @Test fun handoffAndReadPermissionErrorShowOnlyTheHandoffNotice() = runTest {
        val fake = FakeReplies().apply {
            comment = comment.copy(channel = ChannelType.LINKEDIN, remotePostId = "urn:li:share:42")
            delivery = ReplyDelivery.HANDED_OFF
            postFailure = CommentReplyException(ReplyFailure.PERMISSION)
        }
        val vm = open(fake, ChannelType.LINKEDIN)
        advanceUntilIdle()
        assertEquals(ReplyDelivery.HANDED_OFF, vm.uiState.value.delivery)
        assertEquals(ReplyFailure.PERMISSION, vm.uiState.value.error)
        assertNull(vm.uiState.value.displayError)
        vm.edit("Keep manual reply")
        assertNotNull(vm.handoff())
        assertTrue(fake.sends.isEmpty())
    }

    @Test fun handoffDoesNotHideIndependentPostAiOrNetworkErrors() {
        for (error in listOf(ReplyFailure.POST_UNAVAILABLE, ReplyFailure.AI, ReplyFailure.NETWORK)) {
            val state = CommentReplyState(delivery = ReplyDelivery.HANDED_OFF, error = error)
            assertEquals(error, state.displayError)
        }
        assertNull(CommentReplyState(delivery = ReplyDelivery.HANDED_OFF, error = ReplyFailure.HANDED_OFF).displayError)
        assertEquals(ReplyFailure.PERMISSION,
            CommentReplyState(delivery = ReplyDelivery.API, error = ReplyFailure.PERMISSION).displayError)
    }

    @Test fun suggestionUsesContextToneAndLanguageWithoutSending() = runTest {
        val fake = FakeReplies()
        val vm = open(fake)
        advanceUntilIdle()
        vm.selectTone(ReplyTone.EMPATHETIC)
        vm.suggest("vi")
        assertTrue(vm.uiState.value.isGenerating)
        advanceUntilIdle()
        assertEquals(Suggestion(fake.comment, "Original post", ReplyTone.EMPATHETIC, "vi"), fake.suggestions.single())
        assertEquals("AI reply", vm.uiState.value.text)
        assertTrue(fake.sends.isEmpty())
    }

    @Test fun sendUsesLatestEditedTextAndMarksOnlySelectedCommentAsReplied() = runTest {
        for (channel in ChannelType.entries) {
            val fake = FakeReplies().apply { comment = comment.copy(channel = channel) }
            val vm = open(fake, channel)
            advanceUntilIdle()
            vm.suggest("en")
            advanceUntilIdle()
            vm.edit("First edit")
            vm.edit("  Latest edit\nTiếng Việt  ")
            vm.send()
            advanceUntilIdle()
            assertEquals(listOf(fake.comment to "  Latest edit\nTiếng Việt  "), fake.sends)
            assertEquals(ReplySent.SAVED, vm.uiState.value.sent)
            assertEquals(CommentStatus.REPLIED, vm.uiState.value.comment?.status)
            assertFalse(vm.uiState.value.canSend)
            vm.send()
            advanceUntilIdle()
            assertEquals(1, fake.sends.size)
        }
    }

    @Test fun deletingOrEnteringWhitespaceNeverSends() = runTest {
        val fake = FakeReplies()
        val vm = open(fake)
        advanceUntilIdle()
        for (text in listOf("", " ", "\n\t", "\u00a0\u2003")) {
            vm.edit("Draft to delete")
            vm.edit(text)
            assertFalse(vm.uiState.value.canSend)
            vm.send()
        }
        advanceUntilIdle()
        assertTrue(fake.sends.isEmpty())
    }

    @Test fun missingOriginalPostBlocksAiAndRetryRetainsManualEdits() = runTest {
        val fake = FakeReplies().apply { failPost = true }
        val vm = open(fake)
        advanceUntilIdle()
        vm.edit("Keep my draft")
        assertEquals(ReplyFailure.POST_UNAVAILABLE, vm.uiState.value.error)
        vm.suggest("vi")
        advanceUntilIdle()
        assertTrue(fake.suggestions.isEmpty())
        assertTrue(vm.uiState.value.canSend)
        fake.failPost = false
        vm.retryContext()
        vm.retryContext()
        advanceUntilIdle()
        assertEquals(2, fake.postReads)
        assertEquals("Original post", vm.uiState.value.postText)
        assertEquals("Keep my draft", vm.uiState.value.text)
        assertTrue(vm.uiState.value.canSuggest)
    }

    @Test fun blankPostIsUnavailableAndMissingCommentCanBeRetried() = runTest {
        val fake = FakeReplies().apply { missingComment = true }
        val vm = open(fake)
        advanceUntilIdle()
        assertEquals(ReplyFailure.COMMENT_UNAVAILABLE, vm.uiState.value.error)
        assertFalse(vm.uiState.value.canSend)
        fake.missingComment = false
        fake.post = "  "
        vm.retryContext()
        advanceUntilIdle()
        assertEquals(ReplyFailure.POST_UNAVAILABLE, vm.uiState.value.error)
        assertFalse(vm.uiState.value.canSuggest)
    }

    @Test fun generatingLocksDuplicateAiAndSendRequests() = runTest {
        val fake = FakeReplies().apply { generation = CompletableDeferred() }
        val vm = open(fake)
        advanceUntilIdle()
        vm.edit("My draft")
        vm.suggest("vi")
        vm.suggest("vi")
        vm.send()
        vm.edit("Unexpected edit while locked")
        vm.selectTone(ReplyTone.PROFESSIONAL)
        advanceUntilIdle()
        assertEquals(1, fake.suggestions.size)
        assertTrue(fake.sends.isEmpty())
        assertTrue(vm.uiState.value.busy)
        assertEquals("My draft", vm.uiState.value.text)
        fake.generation!!.complete("Generated")
        advanceUntilIdle()
        assertEquals("Generated", vm.uiState.value.text)
        assertFalse(vm.uiState.value.busy)
    }

    @Test fun sendingLocksDuplicateSendAndGenerationUntilCompletion() = runTest {
        val fake = FakeReplies().apply { sending = CompletableDeferred() }
        val vm = open(fake)
        advanceUntilIdle()
        vm.edit("Reviewed")
        vm.send()
        vm.send()
        vm.suggest("vi")
        assertTrue(vm.uiState.value.isSending)
        advanceUntilIdle()
        assertEquals(1, fake.sends.size)
        assertTrue(fake.suggestions.isEmpty())
        fake.sending!!.complete(ReplySent.SAVED)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isSending)
        assertEquals("Reviewed", vm.uiState.value.text)
    }

    @Test fun aiFailureOrEmptyResponseKeepsDraftAndAllowsExplicitRetry() = runTest {
        for (empty in listOf(false, true)) {
            val fake = FakeReplies().apply {
                aiFailure = if (empty) null else IOException()
                generated = if (empty) "  " else "Success"
            }
            val vm = open(fake)
            advanceUntilIdle()
            vm.edit("User draft")
            vm.suggest("en")
            advanceUntilIdle()
            assertEquals(ReplyFailure.AI, vm.uiState.value.error)
            assertEquals("User draft", vm.uiState.value.text)
            assertFalse(vm.uiState.value.busy)
            fake.aiFailure = null
            fake.generated = "Recovered"
            vm.suggest("en")
            advanceUntilIdle()
            assertEquals("Recovered", vm.uiState.value.text)
            assertTrue(fake.sends.isEmpty())
        }
    }

    @Test fun sendErrorsKeepEditsAndExplicitRetryUsesNewText() = runTest {
        for (failure in listOf(IOException(), CommentReplyException(ReplyFailure.PERMISSION), IllegalStateException())) {
            val fake = FakeReplies().apply { sendFailure = failure }
            val vm = open(fake)
            advanceUntilIdle()
            vm.edit("Keep edits")
            vm.send()
            advanceUntilIdle()
            assertEquals("Keep edits", vm.uiState.value.text)
            assertNotNull(vm.uiState.value.error)
            assertTrue(vm.uiState.value.canSend)
            assertEquals(CommentStatus.NEW, vm.uiState.value.comment?.status)
            fake.sendFailure = null
            vm.edit("Latest after error")
            vm.send()
            advanceUntilIdle()
            assertEquals("Latest after error", fake.sends.last().second)
            assertEquals(ReplySent.SAVED, vm.uiState.value.sent)
        }
    }

    @Test fun localStatusFailureAfterDeliveryCannotTriggerAnotherSend() = runTest {
        val fake = FakeReplies().apply { sent = ReplySent.STATUS_PENDING }
        val vm = open(fake)
        advanceUntilIdle()
        vm.edit("Reply")
        vm.send()
        advanceUntilIdle()
        assertEquals(ReplySent.STATUS_PENDING, vm.uiState.value.sent)
        vm.send()
        vm.retryContext()
        advanceUntilIdle()
        assertEquals(1, fake.sends.size)
    }

    @Test fun cancellationKeepsTextAndReleasesLoadingFlags() = runTest {
        val fake = FakeReplies().apply { aiFailure = CancellationException() }
        val vm = open(fake)
        advanceUntilIdle()
        vm.edit("Keep")
        vm.suggest("vi")
        advanceUntilIdle()
        assertFalse(vm.uiState.value.busy)
        assertNull(vm.uiState.value.error)
        assertEquals("Keep", vm.uiState.value.text)
    }

    @Test fun missingLinkedInPermissionsShowsHandoffAndKeepsLatestDraftWithoutSending() = runTest {
        val fake = FakeReplies().apply {
            comment = comment.copy(channel = ChannelType.LINKEDIN, remotePostId = "urn:li:share:42")
            delivery = ReplyDelivery.HANDED_OFF
        }
        val vm = open(fake, ChannelType.LINKEDIN)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.canSend)
        vm.edit("First draft")
        vm.edit("Latest reviewed text")
        assertTrue(vm.uiState.value.canHandOff)
        val handoff = checkNotNull(vm.handoff())
        assertEquals("Latest reviewed text", handoff.text)
        assertEquals("https://www.linkedin.com/feed/update/urn:li:share:42/", handoff.postUrl)
        vm.send()
        advanceUntilIdle()
        assertTrue(fake.sends.isEmpty())
        assertNull(vm.uiState.value.sent)
        assertEquals(CommentStatus.NEW, vm.uiState.value.comment?.status)
        assertEquals("Latest reviewed text", vm.uiState.value.text)
        vm.edit("\n ")
        assertFalse(vm.uiState.value.canHandOff)
        assertNull(vm.handoff())
    }

    @Test fun manualHandoffStillWorksWhenOriginalPostCannotBeLoaded() = runTest {
        val fake = FakeReplies().apply {
            comment = comment.copy(channel = ChannelType.LINKEDIN, remotePostId = "urn:li:ugcPost:42")
            delivery = ReplyDelivery.HANDED_OFF
            failPost = true
        }
        val vm = open(fake, ChannelType.LINKEDIN)
        advanceUntilIdle()
        vm.edit("Manual reply")
        assertEquals(ReplyFailure.POST_UNAVAILABLE, vm.uiState.value.error)
        assertFalse(vm.uiState.value.canSuggest)
        assertFalse(vm.uiState.value.canSend)
        assertNotNull(vm.handoff())
    }

    @Test fun permissionRevokedDuringSendTransitionsToHandoffWithoutLosingText() = runTest {
        val fake = FakeReplies().apply {
            comment = comment.copy(channel = ChannelType.LINKEDIN, remotePostId = "urn:li:share:42")
            sendFailure = CommentReplyException(ReplyFailure.PERMISSION)
        }
        val vm = open(fake, ChannelType.LINKEDIN)
        advanceUntilIdle()
        vm.edit("Keep my edits")
        vm.send()
        advanceUntilIdle()
        assertEquals(ReplyDelivery.HANDED_OFF, vm.uiState.value.delivery)
        assertFalse(vm.uiState.value.canSend)
        assertEquals("Keep my edits", vm.handoff()?.text)
        assertNull(vm.uiState.value.sent)
    }

    @Test fun reconnectAndRetryRechecksDeliveryWithoutDiscardingDraft() = runTest {
        val fake = FakeReplies().apply {
            comment = comment.copy(channel = ChannelType.LINKEDIN, remotePostId = "urn:li:share:42")
            delivery = ReplyDelivery.HANDED_OFF
        }
        val vm = open(fake, ChannelType.LINKEDIN)
        advanceUntilIdle()
        vm.edit("Saved in this screen")
        fake.delivery = ReplyDelivery.API
        vm.retryContext()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.canSend)
        assertFalse(vm.uiState.value.canHandOff)
        assertEquals("Saved in this screen", vm.uiState.value.text)
        assertTrue(fake.sends.isEmpty())
    }

    private fun open(fake: FakeReplies, channel: ChannelType = ChannelType.FACEBOOK) = CommentReplyViewModel(
        fake, SavedStateHandle(mapOf("channel" to channel.name, "commentId" to "7")),
    )

    private data class Suggestion(val comment: Comment, val post: String, val tone: ReplyTone, val language: String)

    private class FakeReplies : CommentReplyOperations {
        var comment = Comment("7", ChannelType.FACEBOOK, "123_1", "Author", "Question?", 100)
        var review: AutoReplyDecision? = null
        var reviewFailure = false
        var failReviewRead = false
        var failReviewAfterSend = false
        override suspend fun pendingReview(comment: Comment): AutoReplyDecision? {
            if (failReviewRead) throw IOException()
            return review
        }
        override suspend fun resolveReview(comment: Comment, expected: AutoReplyDecision, wasSent: Boolean): ReplySent? {
            if (reviewFailure || review != expected) throw IOException()
            if (wasSent) this.comment = this.comment.copy(status = CommentStatus.REPLIED)
            review = null
            return if (wasSent) ReplySent.SAVED else null
        }
        var missingComment = false
        var failPost = false
        var postFailure: Exception? = null
        var post = "Original post"
        var postReads = 0
        var generation: CompletableDeferred<String>? = null
        var sending: CompletableDeferred<ReplySent>? = null
        var aiFailure: Exception? = null
        var sendFailure: Exception? = null
        var receiptOnFailure: AutoReplyDecision? = null
        var generated = "AI reply"
        var sent = ReplySent.SAVED
        var delivery = ReplyDelivery.API
        var deliveryFailure: Exception? = null
        val suggestions = mutableListOf<Suggestion>()
        val sends = mutableListOf<Pair<Comment, String>>()

        override suspend fun find(channel: ChannelType, id: String): Comment? {
            assertEquals(comment.channel, channel)
            assertEquals(comment.id, id)
            return comment.takeUnless { missingComment }
        }
        override suspend fun delivery(comment: Comment): ReplyDelivery {
            deliveryFailure?.let { throw it }
            return delivery
        }
        override suspend fun postText(comment: Comment): String {
            postReads++
            postFailure?.let { throw it }
            if (failPost) throw IOException()
            return post
        }
        override suspend fun suggest(comment: Comment, postText: String, tone: ReplyTone, language: String): String {
            suggestions += Suggestion(comment, postText, tone, language)
            aiFailure?.let { throw it }
            return generation?.await() ?: generated
        }
        override suspend fun send(comment: Comment, text: String): ReplySent {
            sends += comment to text
            sendFailure?.let {
                receiptOnFailure?.let { receipt -> review = receipt }
                if (failReviewAfterSend) failReviewRead = true
                throw it
            }
            return sending?.await() ?: sent
        }
    }
}
