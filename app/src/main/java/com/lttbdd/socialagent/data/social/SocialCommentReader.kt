package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.data.repository.ChannelRepositoryImpl.Companion.FACEBOOK_GRAPH_API_VERSION
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class RemoteCommentPage(val comments: List<Comment>, val next: String?)

internal class CommentApiException(val retryable: Boolean, val status: Int? = null) : Exception()

/** Đọc bình luận bằng token của tài khoản đang đồng bộ. Chỉ gửi token tới máy chủ API đã cấu hình. */
internal class SocialCommentReader(private val client: Call.Factory) {
    @Inject constructor() : this(
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(25, TimeUnit.SECONDS)
            .build(),
    )

    suspend fun fetchPage(
        channel: ChannelType,
        postId: String,
        token: String,
        cursor: String?,
    ): RemoteCommentPage = when (channel) {
        ChannelType.FACEBOOK -> facebookPage(postId, token, cursor)
        ChannelType.LINKEDIN -> linkedInPage(postId, token, cursor)
    }

    private fun linkedInRequest(url: HttpUrl, token: String) = request(url, token).newBuilder()
        .header("LinkedIn-Version", LINKEDIN_VERSION)
        .header("X-Restli-Protocol-Version", "2.0.0")
        .build()

    private suspend fun facebookPage(postId: String, token: String, cursor: String?): RemoteCommentPage {
        val url = FACEBOOK_BASE.newBuilder().addPathSegment(postId).addPathSegment("comments")
            .addQueryParameter("filter", "stream")
            .addQueryParameter("fields", "id,from,message,created_time")
            .addQueryParameter("limit", "50")
            .apply { cursor?.let { addQueryParameter("after", it) } }
            .build()
        val payload = read(request(url, token))
        val comments = payload.rows("data").map { item ->
            val timestamp = OffsetDateTime.parse(item.requiredText("created_time"), FACEBOOK_TIME)
            Comment(
                id = item.requiredText("id"),
                channel = ChannelType.FACEBOOK,
                remotePostId = postId,
                authorName = item.obj("from")?.text("name").orEmpty(),
                text = item.text("message").orEmpty(),
                createdAtMillis = timestamp.toInstant().toEpochMilli(),
            )
        }
        val paging = payload.obj("paging")
        // Graph có thể trả cursors ở trang cuối. Chỉ đọc tiếp khi có next, và không gửi URL next.
        val next = paging?.text("next")?.takeIf(String::isNotBlank)?.let {
            paging.obj("cursors")?.requiredText("after") ?: throw CommentApiException(false)
        }
        return RemoteCommentPage(comments, next)
    }

    private suspend fun linkedInPage(postId: String, token: String, cursor: String?): RemoteCommentPage {
        if (cursor == null) {
            val summaryUrl = LINKEDIN_BASE.newBuilder()
                .addEncodedPathSegment(postId.replace(":", "%3A")).build()
            val summary = try {
                read(linkedInRequest(summaryUrl, token))
            } catch (e: CommentApiException) {
                if (e.status != 404) throw e
                // Xác nhận bài còn truy cập được trước khi coi social action chưa tồn tại là rỗng.
                val postUrl = "https://api.linkedin.com/rest/posts/".toHttpUrl().newBuilder()
                    .addEncodedPathSegment(postId.replace(":", "%3A")).build()
                read(linkedInRequest(postUrl, token)).requiredText("author")
                return RemoteCommentPage(emptyList(), null)
            }
            if ("commentsSummary" !in summary ||
                summary.obj("commentsSummary")?.number("totalFirstLevelComments") == 0L
            ) {
                return RemoteCommentPage(emptyList(), null)
            }
        }
        val start = cursor?.toLong() ?: 0L
        val url = LINKEDIN_BASE.newBuilder()
            .addEncodedPathSegment(postId.replace(":", "%3A"))
            .addPathSegment("comments")
            .addQueryParameter("start", start.toString())
            .addQueryParameter("count", LINKEDIN_PAGE_SIZE.toString())
            .build()
        val payload = read(
            request(url, token).newBuilder()
                .header("LinkedIn-Version", LINKEDIN_VERSION)
                .header("X-Restli-Protocol-Version", "2.0.0")
                .build(),
        )
        val rows = payload.rows("elements")
        val comments = rows.map { item ->
            val actor = item.obj("actor~")
            val name = listOfNotNull(actor?.text("localizedFirstName"), actor?.text("localizedLastName"))
                .joinToString(" ").ifBlank { actor?.text("localizedName") ?: item.text("actor").orEmpty() }
            Comment(
                id = item.requiredText("id"),
                channel = ChannelType.LINKEDIN,
                remotePostId = postId,
                authorName = name,
                text = item.obj("message")?.text("text").orEmpty(),
                createdAtMillis = item.obj("created")?.number("time") ?: throw CommentApiException(false),
            )
        }
        return RemoteCommentPage(comments, linkedInNext(payload.obj("paging"), start, rows.size))
    }

    private fun linkedInNext(paging: JsonObject?, start: Long, rowCount: Int): String? {
        val links = paging?.get("links") as? JsonArray
        val nextLink = links?.filterIsInstance<JsonObject>()?.firstOrNull { it.text("rel") == "next" }
        val next = if (nextLink != null) {
            // URL có thể tương đối. Chỉ lấy offset và giữ nguyên host, path và token của request gốc.
            LINKEDIN_BASE.resolve(nextLink.requiredText("href"))?.queryParameter("start")?.toLongOrNull()
                ?.takeIf { it > start } ?: throw CommentApiException(false)
        } else {
            val pageSize = paging?.number("count")?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: LINKEDIN_PAGE_SIZE
            val offset = start + pageSize
            val total = paging?.number("total")
            val hasMore = total?.let { offset < it } ?: (links == null && rowCount.toLong() >= pageSize)
            offset.takeIf { rowCount > 0 && hasMore }
        }
        return next?.toString()
    }

    private fun request(url: HttpUrl, token: String) =
        Request.Builder().url(url).header("Authorization", "Bearer $token").build()

    private suspend fun read(request: Request): JsonObject = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val payload = try {
                    response.use {
                        val rawBody = readBodyBounded(it)
                        val payload = runCatching {
                            Json.parseToJsonElement(rawBody) as? JsonObject
                        }.getOrNull()
                        val error = payload?.obj("error")
                        if (!it.isSuccessful || error != null) {
                            val graphRetry = request.url.host == "graph.facebook.com" &&
                                (error?.number("code") in GRAPH_RATE_LIMIT_CODES ||
                                    (error?.get("is_transient") as? JsonPrimitive)?.content == "true")
                            throw CommentApiException(
                                it.code == 408 || it.code == 429 || it.code in 500..599 || graphRetry,
                                it.code,
                            )
                        }
                        payload ?: throw CommentApiException(false)
                    }
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                    return
                }
                continuation.resume(payload)
            }
        })
    }

    /** Đọc phản hồi với giới hạn dung lượng để tránh OOM khi chạy trong CommentSyncWorker. */
    private fun readBodyBounded(response: Response): String {
        val body = response.body
        if (body.contentLength() > MAX_RESPONSE_BYTES) {
            throw CommentApiException(retryable = false, status = response.code)
        }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_RESPONSE_BYTES) {
                    throw CommentApiException(retryable = false, status = response.code)
                }
                out.write(buffer, 0, read)
            }
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun JsonObject.rows(key: String): List<JsonObject> =
        (get(key) as? JsonArray)?.map { it as? JsonObject ?: throw CommentApiException(false) }
            ?: throw CommentApiException(false)

    private fun JsonObject.obj(key: String) = get(key) as? JsonObject
    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
    private fun JsonObject.requiredText(key: String) =
        text(key)?.takeIf(String::isNotBlank) ?: throw CommentApiException(false)

    private companion object {
        val FACEBOOK_BASE = "https://graph.facebook.com/$FACEBOOK_GRAPH_API_VERSION/".toHttpUrl()
        val LINKEDIN_BASE = "https://api.linkedin.com/rest/socialActions/".toHttpUrl()
        val FACEBOOK_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss[XXX][XX]")
        val GRAPH_RATE_LIMIT_CODES = setOf(4L, 17L, 32L, 613L, 80001L)
        const val LINKEDIN_VERSION = "202610"
        const val LINKEDIN_PAGE_SIZE = 20L
        const val MAX_RESPONSE_BYTES = 4L * 1024 * 1024
    }
}
