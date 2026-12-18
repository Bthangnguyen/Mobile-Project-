package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.PostMetrics
import com.lttbdd.socialagent.core.model.PublishResult
import com.lttbdd.socialagent.core.model.ReconcileResult
import com.lttbdd.socialagent.core.publishing.PublishErrorReason
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.fake.FakeSocialChannelClient
import com.lttbdd.socialagent.data.publishing.PublishKeyBinding
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/**
 * Đăng bài cá nhân LinkedIn qua Posts API. Bài có ảnh đi qua Images API trước:
 * `initializeUpload` → `PUT` ảnh lên `uploadUrl` → chờ ảnh `AVAILABLE` → đăng với `content.media.id`.
 *
 * @param readImage đọc ảnh từ `Draft.imageUri`; trả `null` nếu ảnh không đọc được hoặc không phải ảnh.
 * @param imagePollDelayMillis khoảng chờ giữa hai lần kiểm tra trạng thái ảnh.
 */
internal class LinkedInClient(
    private val destinations: PublishDestinations,
    private val http: PublishHttp,
    private val readImage: suspend (String) -> RequestBody?,
    private val journal: PublishJournal = PublishJournal(),
    private val imagePollDelayMillis: Long = IMAGE_POLL_DELAY_MILLIS,
    private val metrics: suspend (String) -> com.lttbdd.socialagent.core.model.PostMetrics = { throw UnsupportedOperationException(METRICS_NOT_SUPPORTED) },
) : SocialChannelClient by FakeSocialChannelClient(ChannelType.LINKEDIN), PublishKeyBinding {
    override val type = ChannelType.LINKEDIN

    override suspend fun fetchMetrics(remotePostId: String) = metrics(remotePostId)

    override suspend fun fetchFollowerCount(): Int = throw UnsupportedOperationException(METRICS_NOT_SUPPORTED)

    override suspend fun findPublishedPost(draft: Draft, sinceMillis: Long) =
        ReconcileResult.Unavailable("account_context_required")

    override fun forPublishKey(key: String): SocialChannelClient = object : SocialChannelClient by this {
        override suspend fun findPublishedPost(draft: Draft, sinceMillis: Long): ReconcileResult {
            val receipt = journal.receiptForReconciliation(type, key)
            if (receipt?.draftFingerprint != draft.publishFingerprint()) {
                return ReconcileResult.Unavailable("context_unverifiable")
            }
            return SocialPostReconciliationApi(
                read = { request -> http.execute(request) { response, _ -> ReconciliationResponse(response.code, response.readJson()) } },
                resolve = destinations::resolve,
            ).find(type, draft, key, sinceMillis, posts, API_VERSION, receipt.imageUrn)
        }
    }

    override suspend fun publish(draft: Draft, idempotencyKey: String): PublishResult =
        journal.publish(type, idempotencyKey, draft) { publishOnce(draft, idempotencyKey) }

    private suspend fun PublishJournal.Session.publishOnce(draft: Draft, idempotencyKey: String): PublishResult {
        if (!draft.approved || draft.channel != type || draft.text.isBlank()) {
            return PublishResult.PermanentError(PublishErrorReason.CONTENT_REJECTED)
        }
        val (id, token) = readPublishDestination { destinations.resolve(type, idempotencyKey) }
            .getOrElse { return PublishResult.RetryableError(DESTINATION_STORAGE_ERROR) }
            ?: return PublishResult.PermanentError(PublishErrorReason.PERMISSION_DENIED)
        val author = memberUrn(id) ?: return PublishResult.PermanentError(PublishErrorReason.PERMISSION_DENIED)
        if (token.isExpired() || token.accessToken.isBlank()) return PublishResult.PermanentError(PublishErrorReason.AUTH_EXPIRED)
        if (!token.hasPublishingPermission(type)) {
            return PublishResult.PermanentError(PublishErrorReason.PERMISSION_DENIED)
        }

        // Bài có ảnh bắt buộc phải có image URN; lỗi upload trả về hàng đợi, không tự đăng thành bài chữ.
        val image = draft.imageUri?.let { uri ->
            when (val upload = uploadImage(author, token.accessToken, uri)) {
                is UploadStep.Next -> upload.value
                is UploadStep.Stop -> return upload.result
            }
        }

        val body = buildJsonObject {
            put("author", author)
            put("commentary", formatLinkedInCommentary(draft.text))
            put("visibility", "PUBLIC")
            putJsonObject("distribution") {
                put("feedDistribution", "MAIN_FEED")
                putJsonArray("targetEntities") {}
                putJsonArray("thirdPartyDistributionChannels") {}
            }
            if (image != null) {
                putJsonObject("content") {
                    putJsonObject("media") {
                        put("id", image)
                        draft.imageAltText?.takeIf(String::isNotBlank)?.let { put("altText", it) }
                    }
                }
            }
            put("lifecycleState", "PUBLISHED")
            put("isReshareDisabledByAuthor", false)
        }.requestBody()
        val request = restRequest(posts, token.accessToken).post(body).build()
        return createPost {
            http.execute(request) { response, now ->
                val header = response.header("Retry-After")
                checkPublishHttpStatus(response.code, header, now)?.let { return@execute it }
                if (response.code == 408) throw SocketTimeoutException()
                if (!response.isSuccessful) return@execute publishError(type, response.code, header, response.readJson(), now)
                val post = response.header("x-restli-id")?.takeIf(postUrn::matches)
                    ?: throw IOException("Phản hồi LinkedIn thiếu URN bài.")
                PublishResult.Success(post, "https://www.linkedin.com/feed/update/$post/")
            }
        }
    }

    /**
     * Upload ảnh và trả image URN. Bước này chưa tạo bài nên mọi lỗi tạm thời đều trả
     * [PublishResult.RetryableError], không để hàng đợi đánh dấu "chưa rõ kết quả".
     * Lỗi chắc chắn chưa gửi (DNS, không kết nối được, bắt tay TLS) được ném lại nguyên kiểu
     * để hàng đợi hoàn lượt thử như bài chữ.
     */
    private suspend fun PublishJournal.Session.uploadImage(owner: String, accessToken: String, uri: String): UploadStep<String> = try {
        val existing = imageUrn
        if (existing != null) {
            awaitAvailable(existing, accessToken) ?: UploadStep.Next(existing)
        } else {
            val source = readImage(uri)
            if (source == null) {
                UploadStep.Stop(PublishResult.PermanentError(PublishErrorReason.CONTENT_REJECTED))
            } else when (val target = initializeUpload(owner, accessToken)) {
                is UploadStep.Stop -> target
                is UploadStep.Next -> {
                    val failed = putImage(target.value.uploadUrl, accessToken, source)
                    if (failed != null) failed else {
                        rememberImage(target.value.image)
                        awaitAvailable(target.value.image, accessToken) ?: UploadStep.Next(target.value.image)
                    }
                }
            }
        }
    } catch (e: UnknownHostException) {
        throw e
    } catch (e: ConnectException) {
        throw e
    } catch (e: SSLHandshakeException) {
        throw e
    } catch (_: IOException) {
        // Timeout hay đứt kết nối khi upload: bài chưa được tạo, an toàn để upload lại ở lượt sau.
        UploadStep.Stop(PublishResult.RetryableError(PublishErrorReason.NETWORK_UNAVAILABLE))
    }

    private suspend fun initializeUpload(owner: String, accessToken: String): UploadStep<UploadTarget> {
        val body = buildJsonObject {
            putJsonObject("initializeUploadRequest") { put("owner", owner) }
        }.requestBody()
        return http.execute(restRequest(initializeUpload, accessToken).post(body).build()) { response, now ->
            if (!response.isSuccessful) return@execute UploadStep.Stop(uploadError(response, now))
            val value = response.readJson()?.get("value") as? JsonObject
            val image = value?.get("image").text()?.takeIf(imageUrn::matches)
            // Chỉ gửi token tới host của LinkedIn qua HTTPS (quy tắc 5 của AGENTS.md).
            val uploadUrl = value?.get("uploadUrl").text()?.toHttpUrlOrNull()?.takeIf(::isLinkedInUploadUrl)
            if (image == null || uploadUrl == null) {
                UploadStep.Stop(PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR))
            } else {
                UploadStep.Next(UploadTarget(image, uploadUrl))
            }
        }
    }

    /** Trả `null` khi upload thành công. */
    private suspend fun putImage(uploadUrl: HttpUrl, accessToken: String, source: RequestBody): UploadStep.Stop? {
        val request = Request.Builder()
            .url(uploadUrl)
            .header("Authorization", "Bearer $accessToken")
            .put(source.singleAttempt())
            .build()
        return http.execute(request) { response, now ->
            if (response.isSuccessful) null else UploadStep.Stop(uploadError(response, now))
        }
    }

    /**
     * LinkedIn xử lý ảnh bất đồng bộ và từ chối bài gắn ảnh chưa `AVAILABLE`. Kiểm tra tối đa
     * [IMAGE_STATUS_CHECKS] lần; quá số lần thì giữ URN trong journal và trả lỗi tạm thời để lượt sau kiểm tra tiếp.
     * Trả `null` khi có thể đăng bài.
     *
     * ⚠️ Chưa xác minh với App thật: token chỉ có `w_member_social` có thể không được đọc ảnh (HTTP 403).
     * Khi đó vẫn đăng bài thay vì chặn mọi bài có ảnh.
     */
    private suspend fun awaitAvailable(image: String, accessToken: String): UploadStep.Stop? {
        val url = images.newBuilder().addEncodedPathSegment(URLEncoder.encode(image, Charsets.UTF_8.name())).build()
        repeat(IMAGE_STATUS_CHECKS) { attempt ->
            if (attempt > 0) delay(imagePollDelayMillis)
            val status = http.execute(restRequest(url, accessToken).get().build()) { response, now ->
                when {
                    response.code == 403 -> ImageStatus.Unreadable
                    // Ảnh vừa upload có thể chưa đọc được ngay: chờ như đang xử lý.
                    response.code == 404 -> ImageStatus.Processing
                    !response.isSuccessful -> ImageStatus.Failed(uploadError(response, now))
                    else -> when (response.readJson()?.get("status").text()) {
                        "AVAILABLE" -> ImageStatus.Available
                        "PROCESSING_FAILED" -> ImageStatus.Failed(
                            PublishResult.PermanentError(PublishErrorReason.CONTENT_REJECTED),
                        )
                        else -> ImageStatus.Processing
                    }
                }
            }
            when (status) {
                ImageStatus.Available, ImageStatus.Unreadable -> return null
                is ImageStatus.Failed -> return UploadStep.Stop(status.result)
                ImageStatus.Processing -> Unit
            }
        }
        return UploadStep.Stop(PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR))
    }

    /** Lỗi HTTP khi upload: bài chưa được tạo nên 5xx, 408, 409 và 429 đều thử lại được. */
    private fun uploadError(response: Response, now: Long): PublishResult {
        val retryAfter = retryAfterMillis(response.header("Retry-After"), now)
        return when (response.code) {
            401 -> PublishResult.PermanentError(PublishErrorReason.AUTH_EXPIRED)
            403 -> PublishResult.PermanentError(PublishErrorReason.PERMISSION_DENIED)
            429 -> PublishResult.RetryableError(PublishErrorReason.RATE_LIMITED, retryAfter)
            408, 409 -> PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR, retryAfter)
            in 400..499 -> PublishResult.PermanentError(PublishErrorReason.CONTENT_REJECTED)
            else -> PublishResult.RetryableError(PublishErrorReason.SERVER_ERROR, retryAfter)
        }
    }

    private fun restRequest(url: HttpUrl, accessToken: String): Request.Builder = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $accessToken")
        .header("LinkedIn-Version", API_VERSION)
        .header("X-Restli-Protocol-Version", "2.0.0")

    private fun isLinkedInUploadUrl(url: HttpUrl): Boolean =
        url.isHttps && (url.host == "linkedin.com" || url.host.endsWith(".linkedin.com"))

    private class UploadTarget(val image: String, val uploadUrl: HttpUrl)

    /** Một bước upload: đi tiếp với [Next.value] hoặc dừng với kết quả trả cho hàng đợi. */
    private sealed interface UploadStep<out T> {
        data class Next<T>(val value: T) : UploadStep<T>
        data class Stop(val result: PublishResult) : UploadStep<Nothing>
    }

    private sealed interface ImageStatus {
        data object Available : ImageStatus
        data object Processing : ImageStatus
        data object Unreadable : ImageStatus
        data class Failed(val result: PublishResult) : ImageStatus
    }

    private companion object {
        const val API_VERSION = "202610"
        const val IMAGE_STATUS_CHECKS = 5
        const val IMAGE_POLL_DELAY_MILLIS = 1_500L
        val posts = "https://api.linkedin.com/rest/posts".toHttpUrl()
        val images = "https://api.linkedin.com/rest/images".toHttpUrl()
        val initializeUpload = images.newBuilder().addQueryParameter("action", "initializeUpload").build()
        val postUrn = Regex("urn:li:(?:share|ugcPost):[0-9]+")
        val imageUrn = Regex("urn:li:image:[A-Za-z0-9_-]+")
    }
}

// Nhận hashtag có ít nhất một chữ cái theo quy tắc viết bài của #27.
private val hashtagPattern = Regex("""(?<![\p{L}\p{M}\p{N}_&/#\\])#(?=[\p{N}_]*\p{L})([\p{L}\p{M}\p{N}_]+)""")

private fun formatLinkedInCommentary(text: String): String = buildString {
    var start = 0
    for (hashtag in hashtagPattern.findAll(text)) {
        appendEscapedLittleText(text.substring(start, hashtag.range.first))
        append("{hashtag|\\#|")
        appendEscapedLittleText(hashtag.groupValues[1])
        append('}')
        start = hashtag.range.last + 1
    }
    appendEscapedLittleText(text.substring(start))
}

private fun StringBuilder.appendEscapedLittleText(text: String) {
    for (character in text) {
        if (character in "|{}@[]()<>#\\*_~") append('\\')
        append(character)
    }
}
