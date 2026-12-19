package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.ReconcileResult
import com.lttbdd.socialagent.data.model.OAuthToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.Request
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/** Phản hồi GET đã đóng body bởi transport; không giữ response/token trong lịch sử. */
internal data class ReconciliationResponse(val status: Int, val body: JsonObject?)

/**
 * Đọc feed đúng tài khoản được khóa v1 gắn với lần POST. Chỉ kết luận NotFound khi hết phân trang;
 * lỗi, giới hạn trang/thời gian, dữ liệu mơ hồ hoặc thay đổi tài khoản/quyền đều chuyển duyệt tay.
 */
internal class SocialPostReconciliationApi(
    private val read: suspend (Request) -> ReconciliationResponse,
    private val resolve: suspend (ChannelType, String) -> Pair<String, OAuthToken>?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val timeoutMillis: Long = 20_000,
    private val maxPages: Int = 20,
) {
    suspend fun find(
        channel: ChannelType,
        draft: Draft,
        key: String,
        sinceMillis: Long,
        endpoint: HttpUrl,
        linkedInVersion: String? = null,
        imageUrn: String? = null,
    ): ReconcileResult = try {
        withTimeoutOrNull(timeoutMillis) {
            if (!draft.approved || draft.channel != channel || !key.startsWith("v1:") || maxPages <= 0) {
                stop("account_context_required")
            }
            if (endpoint.query != null || endpoint.fragment != null) stop("invalid_context")
            val until = clock()
            val since = sinceMillis.coerceAtLeast(0)
            if (since > until) stop("invalid_context")
            val initial = owner(channel, key)
            val accountId = initial.first
            val author = if (channel == ChannelType.LINKEDIN) {
                val id = accountId.removePrefix("urn:li:person:")
                if (!id.matches(Regex("[A-Za-z0-9_-]+"))) stop("not_supported")
                "urn:li:person:$id"
            } else accountId
            if (draft.imageUri != null && (channel == ChannelType.FACEBOOK || imageUrn.isNullOrBlank())) {
                // Không có ID ảnh FB trước POST; caption giống nhau chưa chứng minh cùng ảnh.
                stop("media_unverifiable")
            }
            val base = when (channel) {
                ChannelType.FACEBOOK -> {
                    if (!accountId.matches(Regex("[0-9]+")) || endpoint.host != "graph.facebook.com") {
                        stop("account_context_required")
                    }
                    endpoint.newBuilder().addPathSegment(accountId).addPathSegment("feed")
                        .addQueryParameter("fields", "id,message,created_time,from,is_published,attachments{type}")
                        .addQueryParameter("since", (since / 1000).toString())
                        .addQueryParameter("until", (until / 1000 + 1).toString())
                        .addQueryParameter("limit", PAGE_SIZE.toString()).build()
                }
                ChannelType.LINKEDIN -> {
                    if (endpoint.host != "api.linkedin.com" || endpoint.encodedPath != "/rest/posts" ||
                        linkedInVersion?.matches(Regex("[0-9]{6}")) != true
                    ) stop("invalid_context")
                    endpoint.newBuilder().addQueryParameter("q", "author")
                        .addQueryParameter("author", author).addQueryParameter("sortBy", "CREATED")
                        .addQueryParameter("count", PAGE_SIZE.toString()).addQueryParameter("start", "0").build()
                }
            }
            if (base.scheme != "https" || base.port != 443 || base.username.isNotEmpty() || base.password.isNotEmpty()) {
                stop("invalid_context")
            }
            val matches = linkedMapOf<String, String>()
            val seen = hashSetOf<String>()
            var url = base
            repeat(maxPages) {
                if (!seen.add(url.toString())) stop("incomplete_feed")
                val active = owner(channel, key)
                if (active.first != accountId) stop("account_changed")
                val request = Request.Builder().url(url).get()
                    .header("Authorization", "Bearer ${active.second.accessToken}")
                    .apply {
                        if (channel == ChannelType.LINKEDIN) {
                            header("LinkedIn-Version", checkNotNull(linkedInVersion))
                            header("X-Restli-Protocol-Version", "2.0.0")
                            header("X-RestLi-Method", "FINDER")
                        }
                    }.build()
                val response = read(request)
                val after = owner(channel, key)
                if (after.first != accountId) stop("account_changed")
                checkResponse(channel, response)
                val body = response.body ?: stop("invalid_response")
                val rows = body[if (channel == ChannelType.FACEBOOK) "data" else "elements"] as? JsonArray
                    ?: stop("invalid_response")
                for (row in rows) {
                    val item = row as? JsonObject ?: stop("invalid_response")
                    val found = if (channel == ChannelType.FACEBOOK) {
                        facebookMatch(item, draft, author, since, until)
                    } else linkedInMatch(item, draft, author, since, until, imageUrn)
                    if (found != null) matches[found.first] = found.second
                    if (matches.size > 1) stop("ambiguous")
                }
                val next = if (channel == ChannelType.FACEBOOK) {
                    facebookNext(body, url, base)
                } else linkedInNext(body, url, base, author)
                if (next == null) {
                    val found = matches.entries.singleOrNull()
                    return@withTimeoutOrNull if (found == null) ReconcileResult.NotFound
                    else ReconcileResult.Found(found.key, found.value)
                }
                url = next
            }
            stop("incomplete_feed")
        } ?: ReconcileResult.Unavailable("timeout")
    } catch (e: CancellationException) {
        throw e
    } catch (e: ReconciliationStopped) {
        ReconcileResult.Unavailable(e.reason)
    } catch (_: IOException) {
        ReconcileResult.Unavailable("network_error")
    } catch (_: Exception) {
        ReconcileResult.Unavailable("invalid_response")
    }

    private suspend fun owner(channel: ChannelType, key: String): Pair<String, OAuthToken> {
        val value = resolve(channel, key) ?: stop("account_unavailable")
        val token = value.second
        if (token.isExpired(clock()) || token.accessToken.isBlank()) stop("token_expired")
        val scopes = token.scope.orEmpty().split(Regex("[,\\s]+")).toSet()
        val allowed = when (channel) {
            ChannelType.FACEBOOK -> token.isFacebookProfile == false &&
                scopes.containsAll(setOf("pages_read_engagement", "pages_read_user_content")) &&
                (token.pageTasks == null || token.pageTasks.any { it in setOf("CREATE_CONTENT", "MODERATE", "MANAGE") })
            // Posts API cần quyền riêng; social_feed/analytics và w_member_social không thay thế.
            // OAuth mặc định chưa xin quyền này: giữ chờ xác nhận thủ công, xem docs/post-reconciliation.md.
            ChannelType.LINKEDIN -> "r_member_social" in scopes
        }
        if (!allowed) stop("permission_denied")
        return value
    }

    private fun checkResponse(channel: ChannelType, response: ReconciliationResponse) {
        val graph = if (channel == ChannelType.FACEBOOK) response.body?.get("error") as? JsonObject else null
        val code = graph?.get("code").value()?.toIntOrNull()
        when {
            code == 190 && graph?.get("error_subcode").value() == "492" -> stop("permission_denied")
            response.status == 401 || code in setOf(102, 190) -> stop("token_expired")
            // Ưu tiên rate limit khi HTTP 429 đi kèm Graph code thuộc nhóm quyền.
            response.status == 429 || code in setOf(4, 17, 32, 341, 613, 80001) -> stop("rate_limited")
            response.status == 403 || code == 3 || code == 10 || code in 200..299 -> stop("permission_denied")
            code == 368 -> stop("temporarily_blocked")
            response.status in 500..599 || code == 1 || code == 2 -> stop("server_error")
            response.status !in 200..299 || response.body?.containsKey("error") == true -> stop("invalid_response")
        }
    }

    private fun facebookMatch(
        item: JsonObject, draft: Draft, author: String, since: Long, until: Long,
    ): Pair<String, String>? {
        val created = item["created_time"].value()?.let(::facebookTime) ?: stop("invalid_response")
        if (created !in since..until) return null
        val published = (item["is_published"] as? JsonPrimitive)?.booleanOrNull ?: stop("invalid_response")
        val from = (item["from"] as? JsonObject)?.get("id").value() ?: stop("invalid_response")
        if (from != author || normalized(item["message"].value().orEmpty()) != normalized(draft.text)) return null
        if (!published) stop("pending_publication")
        val data = if (item.containsKey("attachments")) {
            val attachments = item["attachments"] as? JsonObject ?: stop("invalid_response")
            attachments["data"] as? JsonArray ?: stop("invalid_response")
        } else null
        if (data?.any { (it as? JsonObject)?.get("type").value() !in setOf("share", "article") } == true) {
            stop("media_unverifiable")
        }
        val id = item["id"].value()?.takeIf { it.matches(Regex("${Regex.escape(author)}_[0-9]+")) }
            ?: stop("invalid_response")
        return id to "https://www.facebook.com/$id"
    }

    private fun linkedInMatch(
        item: JsonObject, draft: Draft, author: String, since: Long, until: Long, imageUrn: String?,
    ): Pair<String, String>? {
        val created = item["createdAt"].value()?.toLongOrNull() ?: stop("invalid_response")
        if (created !in since..until) return null
        val state = item["lifecycleState"].value() ?: stop("invalid_response")
        val actualAuthor = item["author"].value() ?: stop("invalid_response")
        // GET trả Little Text Format: so với đúng nội dung đã POST, không format lại response.
        if (actualAuthor != author ||
            normalized(item["commentary"].value().orEmpty()) != normalized(formatLinkedInCommentary(draft.text))
        ) return null
        if (state != "PUBLISHED") stop("pending_publication")
        val content = if (item.containsKey("content")) item["content"] as? JsonObject ?: stop("invalid_response") else null
        if (draft.imageUri != null) {
            val actualImage = (content?.get("media") as? JsonObject)?.get("id").value()
                ?: stop("media_unverifiable")
            if (actualImage != imageUrn) return null
        } else if (!content.isNullOrEmpty()) stop("media_unverifiable")
        val id = item["id"].value()?.takeIf { it.matches(Regex("urn:li:(share|ugcPost):[0-9]+")) }
            ?: stop("invalid_response")
        return id to "https://www.linkedin.com/feed/update/$id/"
    }

    private fun facebookNext(body: JsonObject, current: HttpUrl, base: HttpUrl): HttpUrl? {
        if (!body.containsKey("paging")) return null
        val paging = body["paging"] as? JsonObject ?: stop("invalid_response")
        if (!paging.containsKey("next")) return null
        val raw = paging["next"].value()?.takeIf(String::isNotBlank) ?: stop("invalid_response")
        val next = current.resolve(raw) ?: stop("invalid_response")
        checkNext(next, base)
        val after = next.queryParameter("after")
        val pagingToken = next.queryParameter("__paging_token")
        val until = next.queryParameter("until")?.toLongOrNull()
        if ((after != null && after.isBlank()) ||
            (pagingToken != null && pagingToken.isBlank()) ||
            (next.queryParameter("until") != null && until == null)
        ) stop("incomplete_feed")
        if (after == null && until == null && pagingToken == null) stop("incomplete_feed")
        if (listOf("after", "until", "__paging_token").any { next.queryParameterValues(it).size > 1 }) {
            stop("incomplete_feed")
        }
        val upper = current.queryParameter("until")!!.toLong()
        if (until != null && until !in 0..upper) stop("incomplete_feed")
        return base.newBuilder()
            .setQueryParameter("until", (until ?: upper).toString())
            .apply {
                after?.let { addQueryParameter("after", it) }
                pagingToken?.let { addQueryParameter("__paging_token", it) }
            }.build()
    }

    private fun linkedInNext(body: JsonObject, current: HttpUrl, base: HttpUrl, author: String): HttpUrl? {
        val paging = body["paging"] as? JsonObject ?: stop("invalid_response")
        val currentStart = current.queryParameter("start")!!.toInt()
        val returnedStart = paging["start"].value()?.toIntOrNull() ?: stop("invalid_response")
        val returnedCount = paging["count"].value()?.toIntOrNull() ?: stop("invalid_response")
        if (returnedStart != currentStart || returnedCount !in 1..PAGE_SIZE) stop("incomplete_feed")
        val links = paging["links"] as? JsonArray ?: stop("invalid_response")
        val nextLinks = links.map { it as? JsonObject ?: stop("invalid_response") }
            .filter { it["rel"].value() == "next" }
        if (nextLinks.isEmpty()) {
            val total = paging["total"].value()?.toLongOrNull()
            val size = (body["elements"] as JsonArray).size
            if (total != null && total > currentStart.toLong() + size) stop("incomplete_feed")
            return null
        }
        if (nextLinks.size != 1) stop("incomplete_feed")
        val raw = nextLinks.single()["href"].value() ?: stop("invalid_response")
        val next = current.resolve(raw) ?: stop("invalid_response")
        checkNext(next, base)
        if ((next.queryParameter("author") != null && next.queryParameter("author") != author) ||
            (next.queryParameter("q") != null && next.queryParameter("q") != "author") ||
            (next.queryParameter("sortBy") != null && next.queryParameter("sortBy") != "CREATED")
        ) stop("incomplete_feed")
        val start = next.queryParameter("start")?.toIntOrNull() ?: stop("invalid_response")
        if (start.toLong() != currentStart.toLong() + returnedCount) stop("incomplete_feed")
        return base.newBuilder().setQueryParameter("start", start.toString()).build()
    }

    private fun checkNext(next: HttpUrl, base: HttpUrl) {
        if (next.scheme != "https" || next.host != base.host || next.port != base.port ||
            next.encodedPath != base.encodedPath || next.username.isNotEmpty() || next.password.isNotEmpty() ||
            next.fragment != null
        ) stop("incomplete_feed")
    }

    private fun facebookTime(raw: String): Long? = runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(raw, DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ")).toInstant().toEpochMilli() }.getOrNull()

    private fun normalized(value: String) = value.replace("\r\n", "\n").trim()

    private class ReconciliationStopped(val reason: String) : Exception()
    private fun stop(reason: String): Nothing = throw ReconciliationStopped(reason)

    private companion object {
        const val PAGE_SIZE = 25
    }
}

private fun JsonElement?.value(): String? = (this as? JsonPrimitive)?.contentOrNull
