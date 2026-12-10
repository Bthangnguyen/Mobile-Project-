package com.lttbdd.socialagent.data.comments.autoreply

import com.lttbdd.socialagent.core.database.dao.CommentDao
import com.lttbdd.socialagent.core.database.toModel
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.data.comments.AutomaticCommentReplyGateway
import com.lttbdd.socialagent.data.comments.CommentReplyException
import com.lttbdd.socialagent.data.comments.CommentReplyGateway
import com.lttbdd.socialagent.data.comments.CommentReplyRepository
import com.lttbdd.socialagent.data.comments.ReplyDelivery
import com.lttbdd.socialagent.data.comments.ReplyFailure
import com.lttbdd.socialagent.data.comments.ReplySent
import javax.inject.Inject
import kotlinx.coroutines.flow.first

internal class RoomAutoReplyTransport @Inject constructor(
    private val comments: CommentDao,
    private val replies: CommentReplyRepository,
    private val gateway: CommentReplyGateway,
) : AutoReplyTransport {
    override suspend fun newComments(): List<Comment> = comments.observe(status = CommentStatus.NEW).first().map { it.toModel() }
    override suspend fun find(channel: ChannelType, id: String): Comment? = replies.find(channel, id)
    override suspend fun accountId(comment: Comment): String =
        (gateway as? AutomaticCommentReplyGateway)?.accountId(comment) ?: throw CommentReplyException(ReplyFailure.ACCOUNT)
    override suspend fun delivery(comment: Comment): ReplyDelivery = replies.delivery(comment)
    override suspend fun postText(comment: Comment): String = replies.postText(comment)
    override suspend fun send(comment: Comment, accountId: String, reply: String, beforeSend: suspend () -> Unit): ReplySent =
        replies.sendAutomatic(comment, accountId, reply, beforeSend)
}
