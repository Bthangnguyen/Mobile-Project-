package com.lttbdd.socialagent.data.comments.autoreply

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.data.comments.CommentReplyException
import com.lttbdd.socialagent.data.comments.ReplyDelivery
import com.lttbdd.socialagent.data.comments.ReplyFailure
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AutoReplyProcessorTest {
    private val store = MemoryAutoReplyStore()
    private val transport = TestAutoReplyTransport()
    private val policy = TestAutoReplyPolicy()
    private fun processor(isDemoMode: suspend () -> Boolean = { false }) =
        AutoReplyProcessor(store, transport, policy, isDemoMode) { 300 }
    private fun decision() = store.decisions.value.single()

    @Test fun checkedNotSentUnlocksOnlyManualAndRejectsOldCompletionOrOldDialog() = runTest {
        transport.sendError = IOException("timeout")
        processor().run()
        val old = store.decision(sampleComment.channel, sampleComment.id)!!
        assertTrue(store.resolveDecision(old, false, 500))
        processor().run()
        assertEquals(1, transport.networkCalls)
        // Kết quả worker cũ đến muộn không được ghi đè xác nhận.
        store.finish(sampleComment, AutoReplyOutcome.UNKNOWN, AutoReplyReason.DELIVERY_UNKNOWN, 600, old.atMillis)
        assertEquals(AutoReplyReason.RESOLVED_NOT_SENT, decision().reason)
        store.manualAttempt(sampleComment, "123", 700)
        assertEquals(AutoReplyOutcome.UNKNOWN, decision().outcome)
        assertFalse(store.resolveDecision(old, false, 800))
    }

    @Test fun checkedSentKeepsDedupeAndCannotBeChangedToNotSent() = runTest {
        transport.sendError = IOException("timeout")
        processor().run()
        val old = store.decision(sampleComment.channel, sampleComment.id)!!
        assertTrue(store.resolveDecision(old, true, 500))
        val resolved = store.decision(sampleComment.channel, sampleComment.id)!!
        assertEquals(AutoReplyOutcome.REPLIED, resolved.outcome)
        assertFalse(store.resolveDecision(resolved, false, 600))
        assertTrue(runCatching { store.manualAttempt(sampleComment, "123", 700) }.isFailure)
        processor().run()
        assertEquals(1, transport.networkCalls)
    }

    @Test fun autoTimeoutBlocksManualAttemptEvenAfterRestart() = runTest {
        transport.sendError = IOException("timeout")
        processor().run()
        val failure = runCatching { store.manualAttempt(sampleComment, "123", 500) }.exceptionOrNull()
        assertEquals(ReplyFailure.DELIVERY_UNKNOWN, (failure as CommentReplyException).failure)
        assertEquals(AutoReplyOutcome.UNKNOWN, decision().outcome)
        processor().run()
        assertEquals(1, transport.networkCalls)
    }

    @Test fun disconnectReconnectSameIdNeedsFreshOptInAndErasesFaq() = runTest {
        store.approved.value = listOf(sampleFaq)
        store.clearAccount(sampleConfig.channel, sampleConfig.accountId, "disconnect")
        assertTrue(store.approved.value.isEmpty())
        transport.comments = listOf(sampleComment.copy(createdAtMillis = 1_000))
        processor().run()
        assertEquals(0, transport.networkCalls)
        assertTrue(runCatching { store.saveConfig(sampleConfig, 500) }.isFailure)
        store.saveConfig(store.settings.value.single().copy(enabled = true), 500)
        store.clearAccount(sampleConfig.channel, sampleConfig.accountId, "disconnect")
        assertTrue(store.settings.value.single().enabled)
        processor().run()
        assertEquals(1, transport.networkCalls)
    }

    @Test fun firstConfigurationUsesLongZeroRevision() = runTest {
        store.settings.value = emptyList()
        store.saveConfig(sampleConfig.copy(revision = 0L), 100)
        assertEquals(1L, store.settings.value.single().revision)
    }

    @Test fun eligiblePraiseUsesFullPostAndCorrectAccountThenMarksReplied() = runTest {
        processor().run()
        assertEquals(transport.post, policy.receivedPost)
        assertTrue(policy.receivedPost.length > 120)
        assertEquals(listOf(Triple("7", "123", policy.text)), transport.sent)
        assertEquals(CommentStatus.REPLIED, transport.comments.single().status)
        assertEquals(AutoReplyOutcome.REPLIED, decision().outcome)
        assertEquals(AutoReplyReason.SENT, decision().reason)
    }

    @Test fun approvedFaqSkipsDraftEvenIfLlmWouldAddGreetingOrWhitespace() = runTest {
        store.approved.value = listOf(sampleFaq)
        policy.assessment = AutoReplyAssessment(faq = sampleFaq)
        policy.text = "  Hello! ${sampleFaq.answer}  \n"
        processor().run()
        assertEquals(sampleFaq.answer, transport.sent.single().third)
        assertEquals(0, policy.draftCalls)
        assertEquals(listOf(sampleFaq.answer), policy.validatedReplies)
        assertEquals(AutoReplyOutcome.REPLIED, decision().outcome)
    }

    @Test fun approvedFaqStillFailsLocalSafetyAndIndependentValidation() = runTest {
        policy.assessment = AutoReplyAssessment(faq = sampleFaq.copy(answer = "Contact a@example.com"))
        processor().run()
        assertEquals(AutoReplyReason.PERSONAL_DATA, decision().reason)
        assertTrue(policy.validatedReplies.isEmpty())
        transport.comments = listOf(sampleComment.copy(id = "another"))
        policy.assessment = AutoReplyAssessment(faq = sampleFaq)
        policy.outputReason = AutoReplyReason.UNSAFE
        processor().run()
        assertEquals(AutoReplyReason.UNSAFE, store.decisions.value.last().reason)
        assertEquals(listOf(sampleFaq.answer), policy.validatedReplies)
        assertEquals(0, policy.draftCalls)
        assertEquals(0, transport.networkCalls)
    }

    @Test fun defaultOffAndOtherAccountOrChannelNeverSend() = runTest {
        store.settings.value = emptyList()
        processor().run()
        store.settings.value = listOf(sampleConfig.copy(enabled = false))
        processor().run()
        store.settings.value = listOf(sampleConfig.copy(accountId = "different"))
        processor().run()
        store.settings.value = listOf(sampleConfig.copy(channel = ChannelType.LINKEDIN))
        processor().run()
        assertEquals(0, transport.networkCalls)
        assertTrue(store.decisions.value.isEmpty())
    }

    @Test fun oldOrAlreadyHandledCommentsAreSkipped() = runTest {
        transport.comments = listOf(sampleComment.copy(createdAtMillis = 1))
        processor().run()
        assertEquals(AutoReplyReason.OLD_COMMENT, decision().reason)
        transport.comments = listOf(sampleComment.copy(id = "8", status = CommentStatus.REPLIED))
        processor().run()
        assertEquals(AutoReplyReason.NOT_NEW, store.decisions.value.last().reason)
        assertEquals(0, transport.networkCalls)
    }

    @Test fun handoffOrMissingPostLeavesCommentForManualReview() = runTest {
        transport.mode = ReplyDelivery.HANDED_OFF
        processor().run()
        assertEquals(AutoReplyReason.HANDOFF, decision().reason)
        transport.mode = ReplyDelivery.API
        transport.comments = listOf(sampleComment.copy(id = "8"))
        transport.post = " "
        processor().run()
        assertEquals(AutoReplyReason.POST_MISSING, store.decisions.value.last().reason)
        assertEquals(0, transport.networkCalls)
    }

    @Test fun eachBlockingAssessmentTakesPrecedenceOverSending() = runTest {
        val reasons = listOf(AutoReplyReason.NEGATIVE, AutoReplyReason.SPAM, AutoReplyReason.PERSONAL_DATA,
            AutoReplyReason.UNSAFE, AutoReplyReason.UNCERTAIN, AutoReplyReason.FAQ_MISSING, AutoReplyReason.NOT_ELIGIBLE)
        for ((index, reason) in reasons.withIndex()) {
            transport.comments = listOf(sampleComment.copy(id = "blocked-$index"))
            policy.assessment = AutoReplyAssessment(reason)
            processor().run()
            assertEquals(reason, store.decisions.value.last().reason)
            assertEquals(CommentStatus.NEW, transport.comments.single().status)
        }
        assertEquals(0, transport.networkCalls)
    }

    @Test fun localPersonalDataAndMixedNegativeNeverReachAi() = runTest {
        for ((index, text) in listOf("Great! Call 0901234567", "Great, but this is a scam", "Contact me at a@example.com").withIndex()) {
            transport.comments = listOf(sampleComment.copy(id = "$index", text = text))
            processor().run()
        }
        assertEquals(0, policy.assessmentCalls)
        assertEquals(0, transport.networkCalls)
    }

    @Test fun blankPersonalOrUnsafeGeneratedReplyIsBlocked() = runTest {
        for ((index, text) in listOf(" \n", "Email a@example.com", "Safe-looking reply").withIndex()) {
            transport.comments = listOf(sampleComment.copy(id = "$index"))
            policy.text = text
            policy.outputReason = if (index == 2) AutoReplyReason.UNSAFE else null
            processor().run()
        }
        assertEquals(listOf(AutoReplyReason.EMPTY_REPLY, AutoReplyReason.PERSONAL_DATA, AutoReplyReason.UNSAFE), store.decisions.value.map { it.reason })
        assertEquals(0, transport.networkCalls)
    }

    @Test fun disablingAfterDraftOrWhileParentIsLoadingPreventsNetworkPost() = runTest {
        policy.afterAssessment = { store.saveConfig(sampleConfig.copy(enabled = false), 250) }
        processor().run()
        assertEquals(AutoReplyReason.DISABLED, decision().reason)
        assertEquals(0, transport.networkCalls)
        store.saveConfig(store.settings.value.single().copy(enabled = true), 100)
        transport.comments = listOf(sampleComment.copy(id = "8"))
        policy.afterAssessment = {}
        transport.onSend = { store.saveConfig(store.settings.value.single().copy(enabled = false), 250) }
        processor().run()
        assertEquals(AutoReplyReason.DISABLED, store.decisions.value.last().reason)
        assertEquals(0, transport.networkCalls)
    }

    @Test fun changingFaqRevisionOrCommentOrOwnerBeforeSendPreventsDelivery() = runTest {
        transport.onSend = { store.saveFaq(sampleFaq) }
        processor().run()
        assertEquals(0, transport.networkCalls)
        transport.comments = listOf(sampleComment.copy(id = "8"))
        transport.onSend = { transport.comments = transport.comments.map { it.copy(text = "Changed comment") } }
        processor().run()
        assertEquals(AutoReplyReason.CHANGED, store.decisions.value.last().reason)
        transport.comments = listOf(sampleComment.copy(id = "9"))
        transport.onSend = { transport.owner = "different" }
        processor().run()
        assertEquals(AutoReplyReason.ACCOUNT, store.decisions.value.last().reason)
        assertEquals(0, transport.networkCalls)
    }

    @Test fun lostPermissionOrAiErrorNeverMarksReplied() = runTest {
        policy.failure = IOException()
        processor().run()
        assertEquals(AutoReplyReason.AI_ERROR, decision().reason)
        policy.failure = null
        transport.comments = listOf(sampleComment.copy(id = "8"))
        transport.sendError = CommentReplyException(ReplyFailure.PERMISSION)
        processor().run()
        assertEquals(AutoReplyReason.PERMISSION, store.decisions.value.last().reason)
        assertEquals(CommentStatus.NEW, transport.comments.single().status)
    }

    @Test fun timeoutIsUnknownAndNeverRetriedOnSyncOrProcessorRestart() = runTest {
        transport.sendError = IOException("timeout")
        processor().run()
        assertEquals(AutoReplyOutcome.UNKNOWN, decision().outcome)
        assertEquals(AutoReplyReason.DELIVERY_UNKNOWN, decision().reason)
        transport.sendError = null
        processor().run()
        assertEquals(1, transport.networkCalls)
        assertTrue(transport.sent.isEmpty())
    }

    @Test fun simultaneousWorkersAndResyncSendOnce() = runTest {
        val gate = CompletableDeferred<Unit>()
        policy.afterAssessment = { gate.await() }
        val first = async { processor().run() }
        runCurrent()
        val second = async { processor().run() }
        gate.complete(Unit)
        awaitAll(first, second)
        // Đồng bộ vẫn trả trạng thái NEW cũ cũng không bỏ qua khóa bền vững.
        transport.comments = listOf(sampleComment)
        processor().run()
        assertEquals(1, transport.networkCalls)
        assertEquals(1, store.decisions.value.size)
    }

    @Test fun interruptedAnalysisOrSendingIsNotRetried() = runTest {
        val gate = CompletableDeferred<Unit>()
        policy.afterAssessment = { gate.await() }
        val job = launch { processor().run() }
        runCurrent()
        job.cancel()
        job.join()
        assertEquals(AutoReplyReason.INTERRUPTED, decision().reason)
        policy.afterAssessment = {}
        processor().run()
        assertEquals(0, transport.networkCalls)
    }

    @Test fun remoteSuccessWithLocalStatusPendingIsNotSentAgain() = runTest {
        transport.statusPending = true
        processor().run()
        assertEquals(AutoReplyReason.STATUS_PENDING, decision().reason)
        processor().run()
        assertEquals(1, transport.networkCalls)
    }

    @Test fun manualAttemptEvenIfTimedOutPreventsLaterAutoReply() = runTest {
        store.manualAttempt(sampleComment, "123", 250)
        processor().run()
        assertEquals(AutoReplyReason.DELIVERY_UNKNOWN, decision().reason)
        assertEquals(0, transport.networkCalls)
    }

    @Test fun demoModeSkipsProcessingWithoutCallingPolicyOrTransport() = runTest {
        processor(isDemoMode = { true }).run()
        assertEquals(0, policy.assessmentCalls)
        assertEquals(0, policy.draftCalls)
        assertTrue(policy.validatedReplies.isEmpty())
        assertEquals(0, transport.networkCalls)
        assertTrue(transport.sent.isEmpty())
        assertTrue(store.decisions.value.isEmpty())
        assertEquals(CommentStatus.NEW, transport.comments.single().status)
    }

    @Test fun enablingDemoModeMidFlightPreventsNetworkSend() = runTest {
        var demoEnabled = false
        policy.afterAssessment = { demoEnabled = true }
        processor(isDemoMode = { demoEnabled }).run()
        assertEquals(0, transport.networkCalls)
        assertTrue(transport.sent.isEmpty())
        assertEquals(AutoReplyOutcome.SKIPPED, decision().outcome)
        assertEquals(AutoReplyReason.DISABLED, decision().reason)
        assertEquals(CommentStatus.NEW, transport.comments.single().status)
    }

    @Test fun demoModeReadFailurePreventsProcessingAndSending() = runTest {
        val failure = runCatching {
            processor(isDemoMode = { throw IOException("datastore read failed") }).run()
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(0, policy.assessmentCalls)
        assertEquals(0, transport.networkCalls)
        assertTrue(store.decisions.value.isEmpty())
    }
}
