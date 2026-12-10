package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.data.comments.CommentReplyException
import com.lttbdd.socialagent.data.comments.ReplyFailure
import com.lttbdd.socialagent.data.network.LinkedInCommentPermissions
import com.lttbdd.socialagent.data.repository.ChannelRepositoryImpl.Companion.FACEBOOK_GRAPH_API_VERSION
import javax.inject.Inject
import java.net.URLEncoder
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** Chỉ giao tiếp HTTP; nhận đầy đủ ngữ cảnh từ repository, không truy vấn Room hay kho token. */
internal class SocialCommentReplyApi @Inject constructor(private val http: PublishHttp) {
    suspend fun postText(comment: Comment, token: String): String {
        if (comment.channel == ChannelType.LINKEDIN && !LinkedInCommentPermissions.isRootPostUrn(comment.remotePostId)) {
            throw CommentReplyException(ReplyFailure.POST_UNAVAILABLE)
        }
        val url = when (comment.channel) {
            ChannelType.FACEBOOK -> facebook.newBuilder().addPathSegment(comment.remotePostId)
                .addQueryParameter("fields", "message").build()
            ChannelType.LINKEDIN -> linkedInPosts.newBuilder()
                .addEncodedPathSegment(encodedUrn(comment.remotePostId)).build()
        }
        val payload = read(comment.channel, request(comment.channel, url, token).build(), ReplyFailure.POST_UNAVAILABLE)
        return payload[if (comment.channel == ChannelType.FACEBOOK) "message" else "commentary"].text()
            ?.takeIf(String::isNotBlank) ?: throw CommentReplyException(ReplyFailure.POST_UNAVAILABLE)
    }

    suspend fun reply(
        comment: Comment, actor: String, token: String, text: String,
        beforeSend: suspend () -> Unit = {},
    ) {
        require(text.isNotBlank())
        val request = when (comment.channel) {
            ChannelType.FACEBOOK -> {
                val url = facebook.newBuilder().addPathSegment(comment.id).addPathSegment("comments").build()
                request(comment.channel, url, token)
                    .post(FormBody.Builder().add("message", text).build().singleAttempt()).build()
            }
            ChannelType.LINKEDIN -> {
                if (LinkedInCommentPermissions.memberActor(actor) != actor) {
                    throw CommentReplyException(ReplyFailure.HANDED_OFF)
                }
                if (!LinkedInCommentPermissions.isRootPostUrn(comment.remotePostId) || !commentId.matches(comment.id)) {
                    throw CommentReplyException(ReplyFailure.SEND)
                }
                // ID bình luận không mang thread URN: đọc khóa chuẩn, không suy diễn từ share/ugcPost.
                val parentUrl = linkedInActions.newBuilder().addEncodedPathSegment(encodedUrn(comment.remotePostId))
                    .addPathSegment("comments").addPathSegment(comment.id).build()
                val parent = read(comment.channel, request(comment.channel, parentUrl, token).build())
                val threadUrn = parent["object"].text()?.takeIf(postUrn::matches)
                    ?: throw CommentReplyException(ReplyFailure.SEND)
                val parentUrn = parent["commentUrn"].text() ?: throw CommentReplyException(ReplyFailure.SEND)
                if (parent["id"].text() != comment.id || parentUrn != "urn:li:comment:($threadUrn,${comment.id})") {
                    throw CommentReplyException(ReplyFailure.SEND)
                }
                val url = linkedInActions.newBuilder().addEncodedPathSegment(encodedUrn(parentUrn))
                    .addPathSegment("comments").build()
                val body = buildJsonObject {
                    put("actor", actor)
                    // GET có thể trả Activity URN khác share/ugcPost. Object luôn là bài gốc đã lưu.
                    put("object", comment.remotePostId)
                    put("parentComment", parentUrn)
                    putJsonObject("message") { put("text", text) }
                }.requestBody()
                request(comment.channel, url, token).post(body).build()
            }
        }
        beforeSend()
        read(comment.channel, request)
    }

    private fun request(channel: ChannelType, url: HttpUrl, token: String): Request.Builder =
        Request.Builder().url(url).header("Authorization", "Bearer $token").apply {
            if (channel == ChannelType.LINKEDIN) {
                header("LinkedIn-Version", "202610")
                header("X-Restli-Protocol-Version", "2.0.0")
            }
        }

    private suspend fun read(
        channel: ChannelType,
        request: Request,
        failure: ReplyFailure = ReplyFailure.SEND,
    ): JsonObject = http.execute(request) { response, _ ->
        // Bài Facebook có thể dài hơn 64 KB UTF-8; đọc đầy đủ trong giới hạn cố định.
        val bytes = response.peekBody(MAX_RESPONSE_BYTES + 1).bytes()
        if (bytes.size > MAX_RESPONSE_BYTES) throw CommentReplyException(failure)
        val payload = try {
            Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject
        } catch (_: SerializationException) {
            null
        }
        val error = payload?.get("error") as? JsonObject
        if (!response.isSuccessful || error != null) {
            // Mã Graph chỉ có ý nghĩa với Facebook; LinkedIn vẫn phân loại theo HTTP status.
            val graphCode = error?.get("code").text()?.toIntOrNull()?.takeIf { channel == ChannelType.FACEBOOK }
            val reason = when {
                graphCode == 190 && error?.get("error_subcode").text() == "492" -> ReplyFailure.PERMISSION
                response.code == 401 || graphCode == 190 || graphCode == 102 -> ReplyFailure.ACCOUNT
                response.code == 403 || graphCode == 10 || (graphCode != null && graphCode in 200..299) -> ReplyFailure.PERMISSION
                else -> failure
            }
            throw CommentReplyException(reason)
        }
        if (request.method == "POST" && payload?.get("id").text().isNullOrBlank() &&
            response.header("x-restli-id").isNullOrBlank()
        ) throw CommentReplyException(ReplyFailure.SEND)
        // LinkedIn có thể trả 201 chỉ với header ID; không bắt buộc body cho thao tác ghi.
        payload ?: if (request.method == "POST") JsonObject(emptyMap()) else throw CommentReplyException(failure)
    }

    private companion object {
        fun encodedUrn(value: String): String = URLEncoder.encode(value, "UTF-8")
        val facebook = "https://graph.facebook.com/$FACEBOOK_GRAPH_API_VERSION/".toHttpUrl()
        val linkedInPosts = "https://api.linkedin.com/rest/posts/".toHttpUrl()
        val linkedInActions = "https://api.linkedin.com/rest/socialActions/".toHttpUrl()
        val postUrn = Regex("urn:li:(?:activity|share|ugcPost):[0-9]+")
        val commentId = Regex("[0-9]+")
        const val MAX_RESPONSE_BYTES = 1024L * 1024
    }
}
