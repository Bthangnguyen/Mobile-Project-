package com.lttbdd.socialagent.core.database

import com.lttbdd.socialagent.core.database.dao.AutoReplyDao
import com.lttbdd.socialagent.core.database.entity.ApprovedFaqEntity
import com.lttbdd.socialagent.core.database.entity.AutoReplyCleanupReceiptEntity
import com.lttbdd.socialagent.core.database.entity.AutoReplyConfigEntity
import com.lttbdd.socialagent.core.database.entity.AutoReplyDecisionEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Chạy logic manualAttempt thật với tầng lưu trữ giả; transaction/SQL có test Room riêng. */
class AutoReplyDaoManualAttemptTest {
    private val comment = Comment("7", ChannelType.FACEBOOK, "123_42", "Author", "Great work!", 200)
    private val dao = MemoryDao()

    @Test fun unownedReceiptUsesCurrentOwnerAndPostForManualDelivery() = runTest {
        dao.unowned(comment.copy(remotePostId = "old-post"), 200)

        assertTrue(dao.manualAttempt(comment, "123", 100))

        val receipt = dao.decision(comment.channel, comment.id)!!
        assertEquals("123", receipt.accountId)
        assertEquals("123_42", receipt.remotePostId)
        assertEquals("UNKNOWN", receipt.outcome)
        assertEquals("DELIVERY_UNKNOWN", receipt.reason)
        assertEquals(201L, receipt.atMillis)
    }

    @Test fun reviewedReceiptReplacesStaleOwnerAndPost() = runTest {
        dao.row = AutoReplyDecisionEntity(comment.channel, comment.id, "old-owner", "old-post", 200)

        assertTrue(dao.manualAttempt(comment, "123", 300))

        val receipt = dao.decision(comment.channel, comment.id)!!
        assertEquals("123", receipt.accountId)
        assertEquals(comment.remotePostId, receipt.remotePostId)
        assertEquals("UNKNOWN", receipt.outcome)
        assertEquals(300L, receipt.atMillis)
    }

    @Test fun unresolvedOrSentReceiptCannotHaveItsMetadataOverwritten() = runTest {
        for (outcome in listOf("UNKNOWN", "REPLIED")) {
            val original = AutoReplyDecisionEntity(comment.channel, comment.id, "original-owner", "original-post", 200,
                outcome, "DELIVERY_UNKNOWN")
            dao.row = original

            assertFalse(dao.manualAttempt(comment, "123", 300))

            assertEquals(original, dao.decision(comment.channel, comment.id))
        }
    }

    private class MemoryDao : AutoReplyDao() {
        var row: AutoReplyDecisionEntity? = null

        override suspend fun decision(channel: ChannelType, commentId: String) =
            row?.takeIf { it.channel == channel && it.commentId == commentId }

        override suspend fun insertDecision(value: AutoReplyDecisionEntity): Long {
            if (row != null) return -1L
            row = value
            return 1L
        }

        override suspend fun unresolved(channel: ChannelType, id: String): Int =
            if (decision(channel, id)?.outcome in listOf("UNKNOWN", "REPLIED")) 1 else 0

        override suspend fun updateManualTarget(channel: ChannelType, id: String, accountId: String, postId: String) {
            decision(channel, id)?.let { row = it.copy(accountId = accountId, remotePostId = postId) }
        }

        override suspend fun reserveManual(channel: ChannelType, id: String, now: Long) {
            decision(channel, id)?.let {
                row = it.copy(outcome = "UNKNOWN", reason = "DELIVERY_UNKNOWN", atMillis = maxOf(it.atMillis + 1, now))
            }
        }

        override fun configs() = flowOf(emptyList<AutoReplyConfigEntity>())
        override fun faqs() = flowOf(emptyList<ApprovedFaqEntity>())
        override fun history() = flowOf(listOfNotNull(row))
        override suspend fun config(channel: ChannelType, accountId: String): AutoReplyConfigEntity? = error("Không dùng trong test")
        override suspend fun putConfig(value: AutoReplyConfigEntity): Unit = error("Không dùng trong test")
        override suspend fun putFaq(value: ApprovedFaqEntity): Unit = error("Không dùng trong test")
        override suspend fun removeFaq(id: String, channel: ChannelType, accountId: String): Unit = error("Không dùng trong test")
        override suspend fun removeAccountFaqs(channel: ChannelType, accountId: String?): Unit = error("Không dùng trong test")
        override suspend fun disableChannel(channel: ChannelType): Unit = error("Không dùng trong test")
        override suspend fun cleaned(operationId: String, scope: String): Int = error("Không dùng trong test")
        override suspend fun recordCleanup(receipt: AutoReplyCleanupReceiptEntity): Unit = error("Không dùng trong test")
        override suspend fun resolveRow(channel: ChannelType, id: String, accountId: String, postId: String,
            version: Long, wasSent: Boolean, outcome: String, reason: String, now: Long): Int = error("Không dùng trong test")
        override suspend fun reserveSend(channel: ChannelType, accountId: String, commentId: String, revision: Long): Int =
            error("Không dùng trong test")
        override suspend fun updateDecision(channel: ChannelType, commentId: String, outcome: String, reason: String,
            now: Long, expectedVersion: Long?): Unit = error("Không dùng trong test")
    }
}
