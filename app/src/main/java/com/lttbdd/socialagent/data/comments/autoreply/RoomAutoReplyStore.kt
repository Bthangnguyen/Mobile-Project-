package com.lttbdd.socialagent.data.comments.autoreply

import com.lttbdd.socialagent.core.database.dao.AutoReplyDao
import com.lttbdd.socialagent.core.database.entity.ApprovedFaqEntity
import com.lttbdd.socialagent.core.database.entity.AutoReplyConfigEntity
import com.lttbdd.socialagent.core.database.entity.AutoReplyDecisionEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.data.comments.CommentReplyException
import com.lttbdd.socialagent.data.comments.ReplyFailure
import com.lttbdd.socialagent.data.comments.ReplyTone
import kotlinx.coroutines.flow.map

/** Ánh xạ model F6 vào DB chung; mọi thao tác giữ chỗ/đối soát vẫn nguyên tử tại DAO. */
class RoomAutoReplyStore(private val dao: AutoReplyDao) : AutoReplyStore {
    override fun configs() = dao.configs().map { rows -> rows.map { it.model() } }
    override fun faqs() = dao.faqs().map { rows -> rows.map { it.model() } }
    override fun history() = dao.history().map { rows -> rows.map { it.model() } }
    override suspend fun decision(channel: ChannelType, commentId: String) = dao.decision(channel, commentId)?.model()
    override suspend fun config(channel: ChannelType, accountId: String) = dao.config(channel, accountId)?.model()

    override suspend fun resolveDecision(expected: AutoReplyDecision, wasSent: Boolean, now: Long) =
        dao.resolveDecision(expected.entity(), wasSent, now)

    override suspend fun saveConfig(value: AutoReplyConfig, now: Long) = dao.saveConfig(value.entity(), now)
    override suspend fun saveFaq(value: ApprovedFaq, expectedRevision: Long?) = dao.saveFaq(value.entity(), expectedRevision)
    override suspend fun deleteFaq(value: ApprovedFaq) = dao.deleteFaq(value.entity())
    override suspend fun claim(config: AutoReplyConfig, comment: Comment, now: Long) = dao.claim(config.entity(), comment, now)
    override suspend fun beginSend(config: AutoReplyConfig, comment: Comment) = dao.beginSend(config.entity(), comment)

    override suspend fun manualAttempt(comment: Comment, accountId: String, now: Long) {
        if (!dao.manualAttempt(comment, accountId, now)) throw CommentReplyException(ReplyFailure.DELIVERY_UNKNOWN)
    }

    override suspend fun clearAccount(channel: ChannelType, accountId: String, operationId: String) =
        dao.clearAccount(channel, accountId, operationId)

    override suspend fun clearChannel(channel: ChannelType, operationId: String) = dao.clearChannel(channel, operationId)
    override suspend fun unowned(comment: Comment, now: Long) = dao.unowned(comment, now)

    override suspend fun finish(comment: Comment, outcome: AutoReplyOutcome, reason: AutoReplyReason, now: Long, expectedVersion: Long?) =
        dao.finish(comment, outcome.name, reason.name, now, expectedVersion)
}

private fun AutoReplyConfig.entity() = AutoReplyConfigEntity(
    channel, accountId, enabled, enabledSinceMillis, tone.name, language, revision,
)
private fun AutoReplyConfigEntity.model() = AutoReplyConfig(
    channel, accountId, enabled, enabledSinceMillis, ReplyTone.valueOf(tone), language, revision,
)
private fun ApprovedFaq.entity() = ApprovedFaqEntity(id, channel, accountId, question, answer, approvedAtMillis)
private fun ApprovedFaqEntity.model() = ApprovedFaq(id, channel, accountId, question, answer, approvedAtMillis)
private fun AutoReplyDecision.entity() = AutoReplyDecisionEntity(
    channel, commentId, accountId, remotePostId, atMillis, outcome.name, reason.name,
)
private fun AutoReplyDecisionEntity.model() = AutoReplyDecision(
    channel, commentId, accountId, remotePostId, atMillis,
    AutoReplyOutcome.valueOf(outcome), AutoReplyReason.valueOf(reason),
)
