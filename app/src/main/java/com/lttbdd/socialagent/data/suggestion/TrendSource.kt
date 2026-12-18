package com.lttbdd.socialagent.data.suggestion

import com.lttbdd.socialagent.core.model.ContentLanguage
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import kotlin.coroutines.resumeWithException

/** Nguồn chủ đề đang xu hướng cho phần gợi ý topic (#61). */
interface TrendSource {
    /** Tải tối đa [RssTrendParser.MAX_ITEMS] mục theo ngôn ngữ; lỗi ném [TrendFetchException]. */
    suspend fun fetch(language: ContentLanguage): List<TrendItem>
}

/** Một feed xu hướng công khai, không cần key. [sourceName] hiển thị cạnh gợi ý. */
data class TrendFeed(val url: String, val sourceName: String)

/**
 * Cấu hình nguồn xu hướng: đổi nguồn chỉ cần sửa ở đây.
 *
 * Mặc định là RSS "Trending now" của Google Trends theo quốc gia (VI → Việt Nam, EN → Mỹ).
 * Đã kiểm tra ngày 17/12/2026: `https://trends.google.com/trending/rss?geo=VN` trả 200, RSS 2.0, khoảng 10 mục;
 * đường dẫn cũ `/trends/trendingsearches/daily/rss` trả 404. Điều khoản sử dụng feed chưa được xác minh.
 */
object TrendFeeds {
    private const val GOOGLE_TRENDS_RSS = "https://trends.google.com/trending/rss?geo="

    fun forLanguage(language: ContentLanguage): TrendFeed = when (language) {
        ContentLanguage.VI -> TrendFeed(GOOGLE_TRENDS_RSS + "VN", "Google Trends (VN)")
        ContentLanguage.EN -> TrendFeed(GOOGLE_TRENDS_RSS + "US", "Google Trends (US)")
    }
}

/**
 * Tải feed bằng OkHttp rồi đọc bằng [RssTrendParser].
 *
 * Request chỉ là GET tới URL cố định của feed: không cookie, không query hay header nào chứa dữ liệu người dùng
 * (bài, số liệu, token). Giới hạn [MAX_BYTES]; huỷ coroutine thì huỷ request. Không log URL hay nội dung.
 */
class RssTrendSource(
    private val client: OkHttpClient = defaultClient(),
    private val feedFor: (ContentLanguage) -> TrendFeed = TrendFeeds::forLanguage,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : TrendSource {

    override suspend fun fetch(language: ContentLanguage): List<TrendItem> = withContext(ioDispatcher) {
        val feed = feedFor(language)
        val request = Request.Builder()
            .url(feed.url)
            .get()
            .header("Accept", ACCEPT)
            .header("User-Agent", USER_AGENT)
            .build()
        val response = try {
            client.newCall(request).await()
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            throw TrendFetchException(TrendFetchFailure.NETWORK)
        }
        response.use { readTrends(it, feed) }
    }

    private suspend fun readTrends(response: Response, feed: TrendFeed): List<TrendItem> {
        if (!response.isSuccessful) throw TrendFetchException(TrendFetchFailure.HTTP)
        val body = response.body
        if (body.contentLength() > MAX_BYTES) throw TrendFetchException(TrendFetchFailure.TOO_LARGE)
        val bytes = try {
            readLimited(body.source())
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            throw TrendFetchException(TrendFetchFailure.NETWORK)
        }
        val charset = body.contentType()?.charset()?.name()
        return RssTrendParser.parse(bytes.inputStream(), charset).mapIndexed { index, trend ->
            TrendItem(
                id = "t${index + 1}",
                title = trend.title,
                headline = trend.headline,
                link = trend.link,
                sourceName = feed.sourceName,
            )
        }
    }

    private suspend fun readLimited(source: BufferedSource): ByteArray {
        val buffer = Buffer()
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = source.read(buffer, CHUNK_BYTES)
            if (read == -1L) break
            if (buffer.size > MAX_BYTES) throw TrendFetchException(TrendFetchFailure.TOO_LARGE)
        }
        return buffer.readByteArray()
    }

    companion object {
        const val TIMEOUT_MILLIS = 10_000L
        const val MAX_BYTES = 1L * 1024 * 1024
        private const val CHUNK_BYTES = 8L * 1024
        private const val ACCEPT = "application/rss+xml, application/atom+xml, application/xml;q=0.9, text/xml;q=0.8"

        /** User-Agent chung, không chứa thông tin người dùng hay thiết bị. */
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android) SocialAgent/1.0 (trends)"

        /**
         * Không cookie, không cache, tổng thời gian tối đa 10 giây. Không theo redirect đổi giao thức
         * (`https` → `http`), để feed `https` không bị hạ xuống kết nối không mã hoá nếu sau này đổi nguồn
         * trong [TrendFeeds]; redirect như vậy trả mã 3xx và được báo là [TrendFetchFailure.HTTP].
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .followSslRedirects(false)
            .build()
    }
}

/** Chờ kết quả [Call] mà không chặn thread; huỷ coroutine thì huỷ request và đóng response đến muộn. */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, value, _ -> value.close() }
            }

            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }
        },
    )
}
