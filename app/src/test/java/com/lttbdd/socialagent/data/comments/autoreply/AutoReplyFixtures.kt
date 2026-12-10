package com.lttbdd.socialagent.data.comments.autoreply

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.data.comments.ReplyDelivery
import com.lttbdd.socialagent.data.comments.ReplySent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val sampleComment = Comment("7", ChannelType.FACEBOOK, "123_42", "Author", "Great work!", 200)
internal val sampleConfig = AutoReplyConfig(ChannelType.FACEBOOK, "123", enabled = true, enabledSinceMillis = 100, revision = 1)
internal val sampleFaq = ApprovedFaq("faq-1", ChannelType.FACEBOOK, "123", "What time do you open?", "We open at 9 am.", 1)

internal class MemoryAutoReplyStore : AutoReplyStore {
    val settings = MutableStateFlow(listOf(sampleConfig))
    val approved = MutableStateFlow(emptyList<ApprovedFaq>())
    val decisions = MutableStateFlow(emptyList<AutoReplyDecision>())
    private val mutex = Mutex()
    private val cleaned = mutableSetOf<Pair<String, String>>()
    override fun configs() = settings
    override fun faqs() = approved
    override fun history() = decisions
    override suspend fun decision(channel: ChannelType, commentId: String) = decisions.value.singleOrNull { it.channel == channel && it.commentId == commentId }
    override suspend fun resolveDecision(expected: AutoReplyDecision, wasSent: Boolean, now: Long) = mutex.withLock {
        val row = decision(expected.channel, expected.commentId)
        if (row != expected || (row.outcome != AutoReplyOutcome.UNKNOWN && !(wasSent && row.outcome == AutoReplyOutcome.REPLIED))) return@withLock false
        val comment = sampleComment.copy(channel = expected.channel, id = expected.commentId)
        update(comment, if (wasSent) AutoReplyOutcome.REPLIED else AutoReplyOutcome.REVIEW,
            if (wasSent) AutoReplyReason.RESOLVED_SENT else AutoReplyReason.RESOLVED_NOT_SENT, maxOf(row.atMillis + 1, now))
        true
    }
    override suspend fun config(channel: ChannelType, accountId: String) = settings.value.find { it.channel == channel && it.accountId == accountId }
    override suspend fun saveConfig(value: AutoReplyConfig, now: Long) = mutex.withLock {
        val old = config(value.channel, value.accountId)
        check(value.revision == (old?.revision ?: 0L))
        settings.value = settings.value.filterNot { it.channel == value.channel && it.accountId == value.accountId } + value.copy(
            revision = (old?.revision ?: 0L) + 1,
            enabledSinceMillis = if (value.enabled && old?.enabled != true) now else old?.enabledSinceMillis ?: Long.MAX_VALUE,
        )
    }
    override suspend fun saveFaq(value: ApprovedFaq, expectedRevision: Long?) {
        if (expectedRevision != null) check(expectedRevision == (config(value.channel, value.accountId)?.revision ?: 0L))
        approved.value = approved.value.filterNot { it.id == value.id } + value
        val config = config(value.channel, value.accountId) ?: AutoReplyConfig(value.channel, value.accountId)
        saveConfig(config, value.approvedAtMillis)
    }
    override suspend fun deleteFaq(value: ApprovedFaq) {
        approved.value = approved.value.filterNot { it.id == value.id }
        config(value.channel, value.accountId)?.let { saveConfig(it, 1) }
    }
    override suspend fun claim(config: AutoReplyConfig, comment: Comment, now: Long) = mutex.withLock {
        if (config(config.channel, config.accountId) != config || !config.enabled ||
            decisions.value.any { it.channel == comment.channel && it.commentId == comment.id }) return@withLock false
        decisions.value += AutoReplyDecision(comment.channel, comment.id, config.accountId, comment.remotePostId, now)
        true
    }
    override suspend fun beginSend(config: AutoReplyConfig, comment: Comment) = mutex.withLock {
        val old = decisions.value.singleOrNull { it.channel == comment.channel && it.commentId == comment.id }
        if (config(config.channel, config.accountId) != config || !config.enabled ||
            old?.outcome != AutoReplyOutcome.REVIEW || old.reason != AutoReplyReason.INTERRUPTED) return@withLock false
        update(comment, AutoReplyOutcome.UNKNOWN, AutoReplyReason.DELIVERY_UNKNOWN, old.atMillis)
        true
    }
    override suspend fun finish(comment: Comment, outcome: AutoReplyOutcome, reason: AutoReplyReason, now: Long, expectedVersion: Long?) = mutex.withLock {
        val old = decision(comment.channel, comment.id) ?: return@withLock
        if (expectedVersion != null && expectedVersion != old.atMillis) return@withLock
        if (old.outcome != AutoReplyOutcome.UNKNOWN && !(old.outcome == AutoReplyOutcome.REVIEW && old.reason == AutoReplyReason.INTERRUPTED)) return@withLock
        update(comment, outcome, reason, maxOf(old.atMillis + 1, now))
    }
    override suspend fun manualAttempt(comment: Comment, accountId: String, now: Long) = mutex.withLock {
        val existing = decisions.value.singleOrNull { it.channel == comment.channel && it.commentId == comment.id }
        if (existing?.outcome == AutoReplyOutcome.UNKNOWN || existing?.outcome == AutoReplyOutcome.REPLIED) {
            throw com.lttbdd.socialagent.data.comments.CommentReplyException(com.lttbdd.socialagent.data.comments.ReplyFailure.DELIVERY_UNKNOWN)
        }
        if (existing == null) decisions.value += AutoReplyDecision(comment.channel, comment.id, accountId,
            comment.remotePostId, now)
        decisions.value = decisions.value.map {
            if (it.channel == comment.channel && it.commentId == comment.id) {
                it.copy(accountId = accountId, remotePostId = comment.remotePostId)
            } else it
        }
        val row = decision(comment.channel, comment.id)!!
        update(comment, AutoReplyOutcome.UNKNOWN, AutoReplyReason.DELIVERY_UNKNOWN, maxOf(row.atMillis + 1, now))
    }

    override suspend fun clearAccount(channel: ChannelType, accountId: String, operationId: String) {
        if (!cleaned.add(operationId to "ACCOUNT:$accountId")) return
        val old = config(channel, accountId) ?: AutoReplyConfig(channel, accountId)
        settings.value = settings.value.filterNot { it.channel == channel && it.accountId == accountId } + old.copy(enabled = false, enabledSinceMillis = Long.MAX_VALUE, revision = old.revision + 1)
        approved.value = approved.value.filterNot { it.channel == channel && it.accountId == accountId }
    }
    override suspend fun clearChannel(channel: ChannelType, operationId: String) {
        if (!cleaned.add(operationId to "CHANNEL:$channel")) return
        for (config in settings.value.filter { it.channel == channel }) clearAccount(channel, config.accountId, operationId)
        approved.value = approved.value.filterNot { it.channel == channel }
    }
    override suspend fun unowned(comment: Comment, now: Long) = mutex.withLock {
        if (decisions.value.none { it.channel == comment.channel && it.commentId == comment.id }) {
            decisions.value += AutoReplyDecision(comment.channel, comment.id, "", comment.remotePostId, now,
                AutoReplyOutcome.REVIEW, AutoReplyReason.ACCOUNT)
        }
    }
    private fun update(comment: Comment, outcome: AutoReplyOutcome, reason: AutoReplyReason, now: Long) {
        decisions.value = decisions.value.map {
            if (it.channel == comment.channel && it.commentId == comment.id) it.copy(outcome = outcome, reason = reason, atMillis = now) else it
        }
    }
}

internal class TestAutoReplyTransport : AutoReplyTransport {
    var comments = listOf(sampleComment)
    var owner = "123"
    var mode = ReplyDelivery.API
    var post = "Full original post. ".repeat(30)
    var postError: Exception? = null
    var sendError: Exception? = null
    var statusPending = false
    var onSend: suspend () -> Unit = {}
    var networkCalls = 0
    val sent = mutableListOf<Triple<String, String, String>>()
    override suspend fun newComments() = comments
    override suspend fun find(channel: ChannelType, id: String) = comments.find { it.channel == channel && it.id == id }
    override suspend fun accountId(comment: Comment) = owner
    override suspend fun delivery(comment: Comment) = mode
    override suspend fun postText(comment: Comment): String { postError?.let { throw it }; return post }
    override suspend fun send(comment: Comment, accountId: String, reply: String, beforeSend: suspend () -> Unit): ReplySent {
        onSend()
        if (owner != accountId) throw AutoReplyBlocked(AutoReplyReason.ACCOUNT)
        if (mode != ReplyDelivery.API) throw AutoReplyBlocked(AutoReplyReason.HANDOFF)
        beforeSend()
        networkCalls++
        sendError?.let { throw it }
        sent += Triple(comment.id, accountId, reply)
        if (!statusPending) comments = comments.map { if (it == comment) it.copy(status = CommentStatus.REPLIED) else it }
        return if (statusPending) ReplySent.STATUS_PENDING else ReplySent.SAVED
    }
}

internal class TestAutoReplyPolicy : AutoReplyPolicy {
    var assessment = AutoReplyAssessment()
    var text = "Thank you for your kind feedback!"
    var outputReason: AutoReplyReason? = null
    var failure: Exception? = null
    var afterAssessment: suspend () -> Unit = {}
    var draftCalls = 0
    var validatedReplies = mutableListOf<String>()
    var assessmentCalls = 0
    var receivedPost = ""
    override suspend fun assess(comment: Comment, post: String, config: AutoReplyConfig, faqs: List<ApprovedFaq>): AutoReplyAssessment {
        assessmentCalls++
        receivedPost = post
        failure?.let { throw it }
        afterAssessment()
        return assessment
    }
    override suspend fun draft(comment: Comment, post: String, config: AutoReplyConfig, faq: ApprovedFaq?): String {
        draftCalls++
        return text
    }
    override suspend fun validate(comment: Comment, post: String, config: AutoReplyConfig, faq: ApprovedFaq?, reply: String): AutoReplyReason? {
        validatedReplies += reply
        return outputReason
    }
}
