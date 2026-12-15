package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.repository.ChannelRepositoryImpl.Companion.FACEBOOK_GRAPH_API_VERSION
import java.io.IOException
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** API chỉ đọc. Token nằm trong Authorization, không trong URL/log. */
internal class SocialPostMetricsApi(private val http: PublishHttp) {
    suspend fun read(channel: ChannelType, post: String, owner: String, token: OAuthToken): PostMetricReading = try {
        if (token.accessToken.isBlank() || token.isExpired()) throw MetricsException(MetricsFailure.AUTH)
        val scopes = token.scope.orEmpty().split(Regex("[,\\s]+")).toSet()
        when (channel) {
            ChannelType.FACEBOOK -> {
                if (token.isFacebookProfile != false || !owner.matches(Regex("[0-9]+")))
                    throw MetricsException(MetricsFailure.UNSUPPORTED)
                if ("pages_read_engagement" !in scopes) throw MetricsException(MetricsFailure.PERMISSION)
                // Post fields không phải Page Insights; để API xác minh quyền đọc thực tế.
                if (!post.matches(Regex("[0-9]+(?:_[0-9]+)?"))) throw MetricsException(MetricsFailure.INVALID_RESPONSE)
                if ('_' in post && post.substringBefore('_') != owner) throw MetricsException(MetricsFailure.ACCOUNT)
                val url = "https://graph.facebook.com/$FACEBOOK_GRAPH_API_VERSION/".toHttpUrl().newBuilder()
                    .addPathSegment(post).addQueryParameter("fields", "id,from,reactions.limit(0).summary(total_count),comments.limit(0).summary(true),shares").build()
                val (body, now) = get(Request.Builder().url(url), token, channel)
                if (body["id"].text() != post || (body["from"] as? JsonObject)?.get("id").text() != owner)
                    throw MetricsException(MetricsFailure.ACCOUNT)
                // post_media_view/reach không phải impressions; không thay thế metric đã deprecated.
                PostMetricReading(channel, post, summary(body, "reactions"), summary(body, "comments"),
                    shareCount(body), null, now)
            }
            ChannelType.LINKEDIN -> {
                if (!post.matches(Regex("urn:li:(?:share|ugcPost):[0-9]+"))) throw MetricsException(MetricsFailure.UNSUPPORTED)
                if (owner.startsWith("urn:li:organization:")) {
                    if (!owner.matches(Regex("urn:li:organization:[0-9]+"))) throw MetricsException(MetricsFailure.ACCOUNT)
                    if ("rw_organization_admin" !in scopes) throw MetricsException(MetricsFailure.PERMISSION)
                    val param = if (post.startsWith("urn:li:share:")) "shares" else "ugcPosts"
                    val url = "https://api.linkedin.com/rest/organizationalEntityShareStatistics".toHttpUrl().newBuilder()
                        .addQueryParameter("q", "organizationalEntity").addQueryParameter("organizationalEntity", owner)
                        .addEncodedQueryParameter(param, "List(${encoded(post)})").build()
                    val (body, now) = get(linkedIn(Request.Builder().url(url)), token, channel)
                    val elements = body["elements"] as? JsonArray ?: invalid()
                    if (elements.isEmpty()) {
                        // Chỉ endpoint Org đã lọc đúng một bài có quy ước: bài bị lược bỏ có các counter bằng 0.
                        PostMetricReading(channel, post, 0, 0, 0, 0, now,
                            InteractionKind.LIKES, MetricsScope.ORGANIC_ROLLING_YEAR)
                    } else {
                        val element = elements.singleOrNull() as? JsonObject ?: invalid()
                        if (element["organizationalEntity"].text() != owner || element[if (param == "shares") "share" else "ugcPost"].text() != post) invalid()
                        val values = element["totalShareStatistics"] as? JsonObject ?: invalid()
                        PostMetricReading(channel, post, integer(values["likeCount"], signed = true), number(values["commentCount"]),
                            number(values["shareCount"]), number(values["impressionCount"]), now,
                            InteractionKind.LIKES, MetricsScope.ORGANIC_ROLLING_YEAR)
                    }
                } else {
                    if (memberUrn(owner) == null) throw MetricsException(MetricsFailure.ACCOUNT)
                    if ("r_member_postAnalytics" !in scopes) throw MetricsException(MetricsFailure.PERMISSION)
                    val counts = mutableMapOf<String, Long?>()
                    var capturedAt = 0L
                    for (metric in listOf("REACTION", "COMMENT", "RESHARE", "IMPRESSION")) {
                        val kind = if (post.startsWith("urn:li:share:")) "share" else "ugc"
                        val url = "https://api.linkedin.com/rest/memberCreatorPostAnalytics".toHttpUrl().newBuilder()
                            .addQueryParameter("q", "entity").addEncodedQueryParameter("entity", "($kind:${encoded(post)})")
                            .addQueryParameter("queryType", metric).addQueryParameter("aggregation", "TOTAL").build()
                        val (body, now) = get(linkedIn(Request.Builder().url(url)), token, channel)
                        counts[metric] = memberCount(body, post, metric)
                        capturedAt = now
                    }
                    PostMetricReading(channel, post, counts["REACTION"], counts["COMMENT"], counts["RESHARE"], counts["IMPRESSION"], capturedAt)
                }
            }
        }
    } catch (e: CancellationException) { throw e
    } catch (e: MetricsException) { throw e
    } catch (_: IOException) { throw MetricsException(MetricsFailure.NETWORK) }

    private suspend fun get(builder: Request.Builder, token: OAuthToken, channel: ChannelType): Pair<JsonObject, Long> =
        http.execute(builder.header("Authorization", "Bearer ${token.accessToken}").get().build()) { response, now ->
            val body = response.readJson()
            val error = body?.get("error") as? JsonObject
            val code = error?.get("code").text()?.toIntOrNull()?.takeIf { channel == ChannelType.FACEBOOK }
            val failure = when {
                code == 368 -> MetricsFailure.TEMPORARILY_BLOCKED
                response.code == 429 || (channel == ChannelType.FACEBOOK && code in setOf(4, 17, 32, 341, 613, 80001)) -> MetricsFailure.RATE_LIMIT
                code == 190 && error?.get("error_subcode").text() == "492" -> MetricsFailure.PERMISSION
                response.code == 401 || code in setOf(102, 190) -> MetricsFailure.AUTH
                response.code == 403 || code in setOf(3, 10) || (code != null && code in 200..299) -> MetricsFailure.PERMISSION
                response.code == 404 || (code == 100 && error?.get("error_subcode").text() == "33") -> MetricsFailure.NOT_FOUND
                response.code >= 500 || response.code == 408 || code in setOf(1, 2) -> MetricsFailure.NETWORK
                !response.isSuccessful || body?.containsKey("error") == true -> MetricsFailure.INVALID_RESPONSE
                else -> null
            }
            if (failure != null) throw MetricsException(failure)
            (body ?: invalid()) to now
        }

    private fun linkedIn(builder: Request.Builder) = builder.header("LinkedIn-Version", "202610")
        .header("X-Restli-Protocol-Version", "2.0.0")

    companion object {
        private fun encoded(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        private fun invalid(): Nothing = throw MetricsException(MetricsFailure.INVALID_RESPONSE)

        internal fun number(value: JsonElement?): Long? = integer(value, signed = false)

        // LinkedIn Org likeCount có thể âm do unlike của sponsored share được tính vào organic.
        private fun integer(value: JsonElement?, signed: Boolean): Long? {
            if (value == null || value == JsonNull) return null
            val primitive = value as? JsonPrimitive ?: invalid()
            val pattern = if (signed) "-?[0-9]+" else "[0-9]+"
            if (primitive.isString || !primitive.content.matches(Regex(pattern))) invalid()
            return primitive.longOrNull ?: invalid()
        }

        private fun shareCount(body: JsonObject): Long? {
            val shares = body["shares"] ?: return null
            if (shares == JsonNull) return null
            return number((shares as? JsonObject ?: invalid())["count"])
        }

        private fun summary(body: JsonObject, key: String): Long? {
            val value = body[key] ?: return null
            val edge = value as? JsonObject ?: invalid()
            val summary = edge["summary"] ?: return null
            return number((summary as? JsonObject ?: invalid())["total_count"])
        }

        internal fun memberCount(body: JsonObject, post: String, metric: String): Long? {
            val elements = body["elements"] as? JsonArray ?: invalid()
            if (elements.isEmpty()) return null // Không suy đoán 0 từ danh sách rỗng.
            val value = elements.singleOrNull() as? JsonObject ?: invalid()
            if (value["dateRange"] != null) invalid() // Chỉ ghép các metric lifetime TOTAL.
            val target = value["targetEntity"]
            val targetPost = target.text() ?: (target as? JsonObject)?.let { it["share"].text() ?: it["ugc"].text() }
            val type = value["metricType"]
            val typeName = type.text() ?: (type as? JsonObject)?.values?.singleOrNull().text()
            if (targetPost != post || typeName != metric) invalid()
            return number(value["count"])
        }
    }
}
