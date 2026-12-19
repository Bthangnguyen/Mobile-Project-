package com.lttbdd.socialagent.data.source

import com.lttbdd.socialagent.core.model.SourceArticle
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Tải trang bài viết từ URL người dùng nhập (Issue #58) rồi giao cho [ArticleExtractor] trích nội dung.
 *
 * Giới hạn khi tải:
 * - Tổng thời gian tối đa [totalTimeoutMillis] (mặc định 15 giây), tính cả các lần chuyển hướng.
 * - Tối đa [MAX_REDIRECTS] lần chuyển hướng; mỗi bước tự xử lý để đếm và chỉ đi tới `http`/`https`.
 * - Chỉ nhận `text/html`; dừng đọc ngay khi vượt [MAX_BYTES].
 * - Không gửi cookie ([defaultClient] dùng [CookieJar.NO_COOKIES]) và không chạy JavaScript (Jsoup chỉ parse).
 * - Chống SSRF: chỉ tải từ địa chỉ công khai. Host của URL đầu vào và của **mỗi** bước chuyển hướng được kiểm tra
 *   bằng [PublicAddressPolicy] trước khi gửi request; [defaultClient] dùng [PublicOnlyDns] để kiểm tra mọi IP
 *   sau khi phân giải DNS (chặn tên miền công khai trỏ về IP nội bộ). Vi phạm báo [ArticleFetchFailure.BLOCKED_ADDRESS].
 * - Luôn kết nối trực tiếp, không qua proxy ([defaultClient] dùng [Proxy.NO_PROXY]): qua HTTP proxy thì proxy tự
 *   phân giải tên miền đích, [PublicOnlyDns] không được gọi và không kiểm tra được IP mà proxy thực sự kết nối.
 *
 * Hạn chót chung: mỗi request (kể cả request sau chuyển hướng) chỉ được dùng phần thời gian còn lại của
 * [totalTimeoutMillis] (gán vào [Call.timeout], OkHttp tự huỷ call khi hết). Body được đọc ngay trong callback của
 * OkHttp, trong lúc coroutine vẫn đang chờ, nên hết giờ hoặc huỷ coroutine ở BẤT KỲ giai đoạn nào (chờ header hay
 * đang đọc body) đều gọi `Call.cancel()` ngay: socket bị đóng, `source.read()` đang chặn thoát ra và response
 * được đóng. [fetch] trả [ArticleFetchFailure.TIMEOUT] đúng hạn mà không phải chờ lần đọc đang treo.
 *
 * Không ghi log URL hay nội dung trang. Lỗi luôn là [ArticleFetchException] với mã an toàn;
 * huỷ coroutine sẽ huỷ request đang chạy.
 */
class ArticleFetcher(
    private val client: OkHttpClient,
    private val extractor: ArticleExtractor = ArticleExtractor(),
    /** Kiểm tra máy có mạng để phân biệt "không có mạng" với "không kết nối được trang". */
    private val isOnline: () -> Boolean = { true },
    private val totalTimeoutMillis: Long = TIMEOUT_MILLIS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    /** Tải [url] và trả về bài đã trích. Ném [ArticleFetchException] khi không đọc được. */
    suspend fun fetch(url: String): SourceArticle {
        val start = SourceUrl.parse(url) ?: throw ArticleFetchException(ArticleFetchFailure.INVALID_URL)
        // Chạy trên dispatcher IO thật nên withTimeout đo theo thời gian thật, kể cả khi gọi từ test.
        return withContext(ioDispatcher) {
            requirePublicHost(start)
            if (!isOnline()) throw ArticleFetchException(ArticleFetchFailure.NO_NETWORK)
            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMillis)
            val page = try {
                withTimeout(totalTimeoutMillis) { download(start, deadlineNanos) }
            } catch (_: TimeoutCancellationException) {
                throw ArticleFetchException(ArticleFetchFailure.TIMEOUT)
            }
            extractor.extract(page.bytes, page.charset, page.finalUrl)
        }
    }

    private suspend fun download(start: HttpUrl, deadlineNanos: Long): DownloadedPage {
        var url = start
        var redirects = 0
        while (true) {
            when (val hop = execute(url, deadlineNanos)) {
                is Hop.Redirect -> {
                    // Đích phải là http/https (resolve trả null với scheme khác) và không nhúng userinfo.
                    val next = hop.location?.let { url.resolve(it) }
                        ?.takeIf(SourceUrl::isAcceptable)
                        ?: throw ArticleFetchException(ArticleFetchFailure.HTTP_OTHER, hop.code)
                    if (redirects >= MAX_REDIRECTS) {
                        throw ArticleFetchException(ArticleFetchFailure.TOO_MANY_REDIRECTS)
                    }
                    // Trang công khai có thể chuyển hướng sang 127.0.0.1, 192.168.x.x, 169.254.169.254...
                    requirePublicHost(next)
                    redirects++
                    url = next
                }
                is Hop.Page -> return DownloadedPage(finalUrl = url, bytes = hop.bytes, charset = hop.charset)
            }
        }
    }

    /**
     * Gửi một request và xử lý xong response (chuyển hướng, mã lỗi, content type, đọc body có giới hạn) trong callback
     * của OkHttp. Coroutine chờ suốt cả quá trình nên huỷ/hết giờ luôn huỷ được call, kể cả khi đang đọc body.
     */
    private suspend fun execute(url: HttpUrl, deadlineNanos: Long): Hop {
        val remainingNanos = deadlineNanos - System.nanoTime()
        if (remainingNanos <= 0) throw ArticleFetchException(ArticleFetchFailure.TIMEOUT)
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "text/html")
            .header("User-Agent", USER_AGENT)
            .build()
        val call = client.newCall(request)
        // Request sau chuyển hướng chỉ được dùng phần thời gian còn lại, không có thêm 15 giây riêng.
        call.timeout().timeout(remainingNanos, TimeUnit.NANOSECONDS)
        return try {
            call.awaitHop()
        } catch (error: IOException) {
            throw mapIoFailure(error)
        }
    }

    /** Host không phải địa chỉ công khai thì dừng trước khi gửi request (OkHttp không gọi [okhttp3.Dns] cho host dạng IP). */
    private fun requirePublicHost(url: HttpUrl) {
        if (PublicAddressPolicy.isBlockedHost(url.host)) {
            throw ArticleFetchException(ArticleFetchFailure.BLOCKED_ADDRESS)
        }
    }

    private suspend fun mapIoFailure(error: IOException): ArticleFetchException {
        // Request bị huỷ vì coroutine bị huỷ (kể cả hết giờ của withTimeout): để huỷ lan tiếp.
        currentCoroutineContext().ensureActive()
        val failure = when {
            // PublicOnlyDns chặn vì tên miền phân giải ra IP không công khai.
            error.isCausedByNonPublicAddress() -> ArticleFetchFailure.BLOCKED_ADDRESS
            error is SocketTimeoutException -> ArticleFetchFailure.TIMEOUT
            // OkHttp báo hết callTimeout bằng InterruptedIOException.
            error is InterruptedIOException -> ArticleFetchFailure.TIMEOUT
            !isOnline() -> ArticleFetchFailure.NO_NETWORK
            else -> ArticleFetchFailure.CONNECTION_FAILED
        }
        return ArticleFetchException(failure)
    }

    private class DownloadedPage(val finalUrl: HttpUrl, val bytes: ByteArray, val charset: Charset?)

    companion object {
        const val TIMEOUT_MILLIS = 15_000L
        const val MAX_REDIRECTS = 5
        const val MAX_BYTES = 2L * 1024 * 1024

        /** User-Agent chung, không chứa thông tin người dùng hay thiết bị. */
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android) SocialAgent/1.0 (article preview)"

        /**
         * Client dùng cho đọc bài: tự xử lý chuyển hướng, không cookie, không cache, callTimeout 15 giây,
         * chỉ kết nối tới IP công khai ([PublicOnlyDns]).
         * Mỗi bước chuyển hướng cũng bị giới hạn bởi tổng thời gian trong [fetch].
         *
         * Chính sách proxy: luôn kết nối trực tiếp ([Proxy.NO_PROXY]), bỏ qua proxy hệ thống (proxy Wi-Fi,
         * `ProxySelector`). Như vậy OkHttp luôn tự phân giải tên miền đích qua [PublicOnlyDns] và chỉ mở socket tới IP
         * đã kiểm tra. Đánh đổi: mạng bắt buộc đi qua proxy sẽ không đọc được bài (báo lỗi kết nối); VPN không bị ảnh
         * hưởng vì hoạt động ở tầng IP.
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .retryOnConnectionFailure(false)
            .proxy(Proxy.NO_PROXY)
            .dns(PublicOnlyDns())
            .build()
    }
}

private const val MAX_CAUSE_DEPTH = 8
private const val CHUNK_BYTES = 8L * 1024

/** Lỗi do [PublicOnlyDns] chặn, kể cả khi OkHttp bọc lại trong exception khác. */
private fun Throwable.isCausedByNonPublicAddress(): Boolean =
    generateSequence(this) { it.cause }.take(MAX_CAUSE_DEPTH).any { it is NonPublicAddressException }

/** Kết quả của một request: chuyển hướng (chưa đi tiếp) hoặc trang HTML đã đọc xong. */
private sealed interface Hop {
    class Redirect(val code: Int, val location: String?) : Hop

    class Page(val bytes: ByteArray, val charset: Charset?) : Hop
}

/**
 * Chạy [Call] mà không chặn thread của coroutine. Response được xử lý trọn vẹn (kể cả đọc body) trên thread của
 * OkHttp rồi mới trả về, nên coroutine vẫn đang chờ trong lúc đọc body: huỷ coroutine (hoặc hết giờ của
 * `withTimeout`) gọi [Call.cancel] ngay, làm `source.read()` đang chặn thoát ra; response luôn được đóng.
 */
private suspend fun Call.awaitHop(): Hop = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onResponse(call: Call, response: Response) {
                // Bắt mọi lỗi: exception thoát khỏi callback sẽ không tới được coroutine.
                runCatching { response.use { it.toHop(call) } }.fold(
                    onSuccess = { continuation.resume(it) },
                    onFailure = { continuation.resumeWithException(it) },
                )
            }

            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }
        },
    )
}

private fun Response.toHop(call: Call): Hop {
    if (isRedirect) return Hop.Redirect(code, header("Location"))
    if (!isSuccessful) throw httpFailure(code)
    val type = body.contentType()
    if (type == null || type.type != "text" || type.subtype != "html") {
        throw ArticleFetchException(ArticleFetchFailure.NOT_HTML)
    }
    if (body.contentLength() > ArticleFetcher.MAX_BYTES) throw ArticleFetchException(ArticleFetchFailure.TOO_LARGE)
    return Hop.Page(bytes = readLimited(body.source(), call), charset = type.charset())
}

/** Đọc từng phần, dừng ngay khi vượt [ArticleFetcher.MAX_BYTES] hoặc khi call đã bị huỷ. */
private fun readLimited(source: BufferedSource, call: Call): ByteArray {
    val buffer = Buffer()
    while (true) {
        if (call.isCanceled()) throw IOException("Canceled")
        val read = source.read(buffer, CHUNK_BYTES)
        if (read == -1L) break
        if (buffer.size > ArticleFetcher.MAX_BYTES) throw ArticleFetchException(ArticleFetchFailure.TOO_LARGE)
    }
    return buffer.readByteArray()
}

private fun httpFailure(code: Int): ArticleFetchException {
    val failure = when (code) {
        401, 403 -> ArticleFetchFailure.HTTP_FORBIDDEN
        404, 410 -> ArticleFetchFailure.HTTP_NOT_FOUND
        in 500..599 -> ArticleFetchFailure.HTTP_SERVER_ERROR
        else -> ArticleFetchFailure.HTTP_OTHER
    }
    return ArticleFetchException(failure, code)
}
