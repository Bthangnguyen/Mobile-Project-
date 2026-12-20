package com.lttbdd.socialagent.data.comments.autoreply

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.data.comments.CommentReplyException
import com.lttbdd.socialagent.data.comments.ReplyDelivery
import com.lttbdd.socialagent.data.comments.ReplyFailure
import com.lttbdd.socialagent.data.comments.ReplySent
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

interface AutoReplyTransport {
    suspend fun newComments(): List<Comment>
    suspend fun find(channel: ChannelType, id: String): Comment?
    suspend fun accountId(comment: Comment): String
    suspend fun delivery(comment: Comment): ReplyDelivery
    suspend fun postText(comment: Comment): String
    suspend fun send(comment: Comment, accountId: String, reply: String, beforeSend: suspend () -> Unit): ReplySent
}

internal class AutoReplyBlocked(val reason: AutoReplyReason) : Exception(reason.name)

/** Thiếu dữ liệu, lỗi hoặc tác vụ dở dang đều chuyển thủ công; không tự thử lại một quyết định. */
class AutoReplyProcessor(
    private val store: AutoReplyStore,
    private val transport: AutoReplyTransport,
    private val policy: AutoReplyPolicy,
    private val isDemoMode: suspend () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun run() {
        // Không xử lý, giữ chỗ hay gửi phản hồi thật khi đang bật chế độ Demo.
        if (isDemoMode()) return
        val configs = store.configs().first().filter { it.enabled }
        if (configs.isEmpty()) return
        val faqs = store.faqs().first()
        for (comment in transport.newComments()) {
            if (isDemoMode()) return
            if (configs.none { it.channel == comment.channel }) continue
            val accountId = try {
                transport.accountId(comment)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Không đoán tài khoản khi không xác định được chủ bài; không dùng token kênh khác.
                store.unowned(comment, now())
                continue
            }
            val config = configs.singleOrNull { it.channel == comment.channel && it.accountId == accountId } ?: continue
            if (!store.claim(config, comment, now())) continue
            val claimed = store.decision(comment.channel, comment.id) ?: continue
            if (claimed.outcome != AutoReplyOutcome.REVIEW || claimed.reason != AutoReplyReason.INTERRUPTED) continue
            val version = claimed.atMillis
            process(config, comment, faqs, version)
        }
    }

    private suspend fun process(config: AutoReplyConfig, comment: Comment, faqs: List<ApprovedFaq>, version: Long) {
        var started = false
        var stage = AutoReplyReason.AI_ERROR
        try {
            if (comment.status != CommentStatus.NEW) throw AutoReplyBlocked(AutoReplyReason.NOT_NEW)
            if (comment.createdAtMillis < config.enabledSinceMillis) throw AutoReplyBlocked(AutoReplyReason.OLD_COMMENT)
            AutoReplyTextSafety.blocked(comment.text)?.let { throw AutoReplyBlocked(it) }
            if (transport.delivery(comment) != ReplyDelivery.API) throw AutoReplyBlocked(AutoReplyReason.HANDOFF)
            stage = AutoReplyReason.POST_MISSING
            val post = transport.postText(comment).takeIf { it.isNotBlank() } ?: throw AutoReplyBlocked(AutoReplyReason.POST_MISSING)
            stage = AutoReplyReason.AI_ERROR
            val assessment = policy.assess(comment, post, config, faqs)
            assessment.reason?.let { throw AutoReplyBlocked(it) }
            // FAQ đã được duyệt: không gọi LLM viết lại hoặc thêm lời chào/cam kết.
            val reply = assessment.faq?.answer?.trim()
                ?: policy.draft(comment, post, config, null)
            // Kiểm tra cục bộ kể cả khi policy được thay bằng implementation khác.
            if (reply.isBlank()) throw AutoReplyBlocked(AutoReplyReason.EMPTY_REPLY)
            AutoReplyTextSafety.blocked(reply)?.let { throw AutoReplyBlocked(it) }
            policy.validate(comment, post, config, assessment.faq, reply)?.let { throw AutoReplyBlocked(it) }
            stage = AutoReplyReason.API_ERROR
            val sent = transport.send(comment, config.accountId, reply) {
                // Callback chạy sau khi gateway đã khóa đúng account/token và kiểm tra quyền thật.
                // Kiểm tra lại chế độ Demo ngay trước khi gửi để tránh bật Demo giữa chừng vẫn gửi thật.
                if (isDemoMode()) throw AutoReplyBlocked(AutoReplyReason.DISABLED)
                val current = transport.find(comment.channel, comment.id)
                if (current != comment || current.status != CommentStatus.NEW) throw AutoReplyBlocked(AutoReplyReason.CHANGED)
                if (!store.beginSend(config, comment)) throw AutoReplyBlocked(AutoReplyReason.DISABLED)
                // Kể từ đây kết quả mặc định trong Room là UNKNOWN, kể cả process chết trước khi ghi kết quả.
                started = true
            }
            check(started)
            withContext(NonCancellable) {
                store.finish(comment, AutoReplyOutcome.REPLIED,
                    if (sent == ReplySent.SAVED) AutoReplyReason.SENT else AutoReplyReason.STATUS_PENDING, now(), version)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                store.finish(comment, if (started) AutoReplyOutcome.UNKNOWN else AutoReplyOutcome.REVIEW,
                    if (started) AutoReplyReason.DELIVERY_UNKNOWN else AutoReplyReason.INTERRUPTED, now(), version)
            }
            throw e
        } catch (e: Exception) {
            val reason = when (e) {
                is AutoReplyBlocked -> e.reason
                is CommentReplyException -> when (e.failure) {
                    ReplyFailure.ACCOUNT -> AutoReplyReason.ACCOUNT
                    ReplyFailure.PERMISSION -> AutoReplyReason.PERMISSION
                    ReplyFailure.HANDED_OFF -> AutoReplyReason.HANDOFF
                    ReplyFailure.POST_UNAVAILABLE -> AutoReplyReason.POST_MISSING
                    ReplyFailure.COMMENT_UNAVAILABLE -> AutoReplyReason.CHANGED
                    else -> if (started) AutoReplyReason.DELIVERY_UNKNOWN else stage
                }
                is IOException -> if (started) AutoReplyReason.DELIVERY_UNKNOWN else stage
                else -> if (started) AutoReplyReason.DELIVERY_UNKNOWN else stage
            }
            val outcome = when {
                reason == AutoReplyReason.DELIVERY_UNKNOWN -> AutoReplyOutcome.UNKNOWN
                reason in listOf(AutoReplyReason.DISABLED, AutoReplyReason.OLD_COMMENT, AutoReplyReason.NOT_NEW) -> AutoReplyOutcome.SKIPPED
                e is AutoReplyBlocked -> AutoReplyOutcome.REVIEW
                else -> AutoReplyOutcome.ERROR
            }
            store.finish(comment, outcome, reason, now(), version)
        }
    }
}
