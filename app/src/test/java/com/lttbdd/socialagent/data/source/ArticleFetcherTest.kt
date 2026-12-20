package com.lttbdd.socialagent.data.source

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Test [ArticleFetcher] bằng Interceptor giả (giống các test HTTP khác của dự án): không gọi mạng thật.
 * Interceptor trả response ngay trong chuỗi xử lý của OkHttp nên không mở kết nối nào.
 */
class ArticleFetcherTest {

    private val html = "text/html; charset=utf-8".toMediaType()
    private val requests = mutableListOf<Request>()

    /** Call đang chạy trong Interceptor giả (cùng thread với handler), để test kiểm tra huỷ và timeout của call. */
    private val currentCall = ThreadLocal<Call>()

    private fun client(handler: (Request) -> Response): OkHttpClient =
        ArticleFetcher.defaultClient().newBuilder()
            .addInterceptor(
                Interceptor { chain ->
                    val request = chain.request()
                    synchronized(requests) { requests += request }
                    currentCall.set(chain.call())
                    try {
                        handler(request)
                    } finally {
                        currentCall.remove()
                    }
                },
            )
            .build()

    private fun fetcher(
        isOnline: () -> Boolean = { true },
        totalTimeoutMillis: Long = ArticleFetcher.TIMEOUT_MILLIS,
        handler: (Request) -> Response,
    ) = ArticleFetcher(
        client = client(handler),
        isOnline = isOnline,
        totalTimeoutMillis = totalTimeoutMillis,
    )

    private fun Request.respond(
        code: Int = 200,
        body: ResponseBody = SampleHtml.newsArticle().toResponseBody(html),
        headers: Map<String, String> = emptyMap(),
    ): Response = Response.Builder()
        .request(this)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("HTTP $code")
        .apply { headers.forEach { (name, value) -> header(name, value) } }
        .body(body)
        .build()

    private fun Request.redirect(location: String, code: Int = 302) =
        respond(code = code, body = "".toResponseBody(html), headers = mapOf("Location" to location))

    private suspend fun expectFailure(failure: ArticleFetchFailure, block: suspend () -> Unit): ArticleFetchException {
        try {
            block()
        } catch (caught: ArticleFetchException) {
            assertEquals(failure, caught.failure)
            return caught
        }
        throw AssertionError("Expected ArticleFetchException($failure)")
    }

    @Test
    fun `client mặc định - timeout 15 giây, tự xử lý chuyển hướng, không cookie`() {
        val client = ArticleFetcher.defaultClient()
        assertEquals(15_000, client.callTimeoutMillis)
        assertEquals(false, client.followRedirects)
        assertEquals(false, client.followSslRedirects)
        assertTrue(client.cookieJar === CookieJar.NO_COOKIES)
        assertNull(client.cache)
        assertTrue("Phải kiểm tra IP sau khi phân giải DNS", client.dns is PublicOnlyDns)
        assertEquals("Luôn kết nối trực tiếp, không qua proxy", Proxy.NO_PROXY, client.proxy)
    }

    /** ProxySelector giả trỏ tới một proxy HTTP cục bộ, đếm số lần OkHttp hỏi proxy. */
    private class RecordingProxySelector(private val proxyPort: Int) : ProxySelector() {
        val selected = AtomicInteger(0)

        override fun select(uri: URI?): List<Proxy> {
            selected.incrementAndGet()
            return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort)))
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }

    /** DNS giả trả IP nội bộ (DNS rebinding), đếm số lần được hỏi. */
    private class RebindingDns : Dns {
        val lookups = AtomicInteger(0)

        override fun lookup(hostname: String): List<InetAddress> {
            lookups.incrementAndGet()
            return listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
        }
    }

    /** Cổng cục bộ chắc chắn đang đóng: kết nối tới sẽ bị từ chối ngay, không có máy chủ nào nhận request. */
    private fun closedLocalPort(): Int = ServerSocket(0).use { it.localPort }

    @Test
    fun `máy có proxy hệ thống thì vẫn kết nối trực tiếp và vẫn chặn tên miền trỏ về IP nội bộ`() = runTest {
        val selector = RecordingProxySelector(closedLocalPort())
        val dns = RebindingDns()
        // Giống máy người dùng cài proxy Wi-Fi: OkHttp đọc proxy từ ProxySelector nếu client không cố định proxy.
        val client = ArticleFetcher.defaultClient().newBuilder()
            .proxySelector(selector)
            .dns(PublicOnlyDns(dns))
            .build()

        expectFailure(ArticleFetchFailure.BLOCKED_ADDRESS) {
            ArticleFetcher(client).fetch("http://rebind.example.com/bai-viet")
        }
        assertEquals("Không được hỏi proxy hệ thống", 0, selector.selected.get())
        assertEquals("Tên miền đích phải đi qua PublicOnlyDns", 1, dns.lookups.get())
    }

    @Test
    fun `đối chứng - nếu bỏ chính sách không proxy thì tên miền đích không qua PublicOnlyDns`() = runTest {
        val selector = RecordingProxySelector(closedLocalPort())
        val dns = RebindingDns()
        // Bỏ Proxy.NO_PROXY: OkHttp gửi nguyên tên miền cho proxy, proxy tự phân giải nên app không kiểm tra được IP.
        val client = ArticleFetcher.defaultClient().newBuilder()
            .proxy(null)
            .proxySelector(selector)
            .dns(PublicOnlyDns(dns))
            .build()

        val error = runCatching { ArticleFetcher(client).fetch("http://rebind.example.com/bai-viet") }.exceptionOrNull()

        assertTrue(error is ArticleFetchException)
        assertTrue(selector.selected.get() >= 1)
        assertEquals("Lỗ hổng reviewer nêu: DNS của app bị bỏ qua", 0, dns.lookups.get())
    }

    @Test
    fun `link tới localhost, mạng LAN, link-local, metadata đám mây bị chặn, không gửi request`() = runTest {
        val fetcher = fetcher { it.respond() }
        listOf(
            "http://localhost:8080/admin",
            "http://127.0.0.1/",
            "http://2130706433/",
            "http://127.1/",
            "http://10.0.0.5/",
            "http://172.16.0.10/",
            "http://192.168.1.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://100.64.0.1/",
            "http://0.0.0.0/",
            "http://[::1]/",
            "http://[fd00::1]/",
            "http://[::ffff:127.0.0.1]/",
            "http://printer.local/",
        ).forEach { url ->
            val error = runCatching { fetcher.fetch(url) }.exceptionOrNull()
            assertEquals(url, ArticleFetchFailure.BLOCKED_ADDRESS, (error as? ArticleFetchException)?.failure)
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `trang công khai chuyển hướng sang địa chỉ nội bộ thì dừng, không đi tiếp`() = runTest {
        listOf(
            "http://127.0.0.1:8080/admin",
            "http://192.168.1.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://[::1]/",
            "http://router.local/",
        ).forEach { target ->
            requests.clear()
            val fetcher = fetcher { it.redirect(target) }
            val error = runCatching { fetcher.fetch("https://example.com/a") }.exceptionOrNull()
            assertEquals(target, ArticleFetchFailure.BLOCKED_ADDRESS, (error as? ArticleFetchException)?.failure)
            assertEquals(target, 1, requests.size)
        }
    }

    @Test
    fun `chuyển hướng tới link nhúng tên đăng nhập mật khẩu thì dừng`() = runTest {
        val fetcher = fetcher { it.redirect("https://user:secret@example.com/b") }
        val error = expectFailure(ArticleFetchFailure.HTTP_OTHER) { fetcher.fetch("https://example.com/a") }
        assertEquals(302, error.httpCode)
        assertEquals(1, requests.size)
    }

    @Test
    fun `tên miền công khai phân giải ra IP nội bộ thì bị chặn trước khi mở kết nối`() = runTest {
        val lookups = AtomicInteger(0)
        val rebinding = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookups.incrementAndGet()
                return listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            }
        }
        // Không dùng Interceptor giả: đi đúng đường OkHttp thật tới bước phân giải DNS rồi dừng, không mở socket.
        val client = ArticleFetcher.defaultClient().newBuilder()
            .proxy(Proxy.NO_PROXY)
            .dns(PublicOnlyDns(rebinding))
            .build()

        expectFailure(ArticleFetchFailure.BLOCKED_ADDRESS) {
            ArticleFetcher(client).fetch("https://rebind.example.com/bai-viet")
        }
        assertEquals(1, lookups.get())
    }

    @Test
    fun `đọc thành công - chỉ xin text html, không gửi cookie, trả bài đã trích`() = runTest {
        val article = fetcher { it.respond() }.fetch("https://www.example.com/bai-viet/ai-agent")

        assertEquals("AI agent đang thay đổi cách làm nội dung", article.title)
        assertEquals("https://www.example.com/bai-viet/ai-agent", article.url)
        val request = requests.single()
        assertEquals("GET", request.method)
        assertEquals("text/html", request.header("Accept"))
        assertNull(request.header("Cookie"))
    }

    @Test
    fun `URL sai hoặc không phải http https - báo lỗi ngay, không gửi request`() = runTest {
        val fetcher = fetcher { it.respond() }
        expectFailure(ArticleFetchFailure.INVALID_URL) { fetcher.fetch("example.com/bai-viet") }
        expectFailure(ArticleFetchFailure.INVALID_URL) { fetcher.fetch("ftp://example.com/a") }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `không có mạng - báo lỗi, không gửi request`() = runTest {
        expectFailure(ArticleFetchFailure.NO_NETWORK) {
            fetcher(isOnline = { false }) { it.respond() }.fetch("https://example.com/a")
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `theo tối đa 5 lần chuyển hướng, link nguồn là URL cuối cùng`() = runTest {
        val fetcher = fetcher { request ->
            val hop = request.url.queryParameter("hop")?.toInt() ?: 0
            if (hop < 5) request.redirect("/bai-viet?hop=${hop + 1}") else request.respond(body = noCanonical())
        }

        val article = fetcher.fetch("http://example.com/bai-viet")

        assertEquals(6, requests.size)
        assertEquals("http://example.com/bai-viet?hop=5", article.url)
    }

    @Test
    fun `chuyển hướng lần thứ 6 thì báo quá nhiều lần chuyển hướng`() = runTest {
        val fetcher = fetcher { request ->
            val hop = request.url.queryParameter("hop")?.toInt() ?: 0
            request.redirect("https://example.com/vong-lap?hop=${hop + 1}", code = 301)
        }
        expectFailure(ArticleFetchFailure.TOO_MANY_REDIRECTS) { fetcher.fetch("https://example.com/vong-lap") }
        assertEquals(6, requests.size)
    }

    @Test
    fun `chuyển hướng sang scheme khác http https thì dừng, không đi tiếp`() = runTest {
        val fetcher = fetcher { it.redirect("file:///data/data/app/secret.html") }
        val error = expectFailure(ArticleFetchFailure.HTTP_OTHER) { fetcher.fetch("https://example.com/a") }
        assertEquals(302, error.httpCode)
        assertEquals(1, requests.size)
    }

    @Test
    fun `lỗi HTTP 403, 404, 5xx và mã khác có thông báo riêng kèm mã`() = runTest {
        val cases = mapOf(
            401 to ArticleFetchFailure.HTTP_FORBIDDEN,
            403 to ArticleFetchFailure.HTTP_FORBIDDEN,
            404 to ArticleFetchFailure.HTTP_NOT_FOUND,
            410 to ArticleFetchFailure.HTTP_NOT_FOUND,
            500 to ArticleFetchFailure.HTTP_SERVER_ERROR,
            503 to ArticleFetchFailure.HTTP_SERVER_ERROR,
            429 to ArticleFetchFailure.HTTP_OTHER,
        )
        cases.forEach { (code, failure) ->
            val error = expectFailure(failure) {
                fetcher { it.respond(code = code, body = "lỗi".toResponseBody(html)) }.fetch("https://example.com/a")
            }
            assertEquals(code, error.httpCode)
        }
    }

    @Test
    fun `không phải text html (PDF, JSON, thiếu content type) thì báo không phải trang HTML`() = runTest {
        listOf<MediaType?>("application/pdf".toMediaType(), "application/json".toMediaType(), null).forEach { type ->
            expectFailure(ArticleFetchFailure.NOT_HTML) {
                fetcher { it.respond(body = "%PDF-1.7".toResponseBody(type)) }.fetch("https://example.com/a.pdf")
            }
        }
    }

    @Test
    fun `Content-Length vượt 2 MB thì báo quá lớn`() = runTest {
        val body = ByteArray((ArticleFetcher.MAX_BYTES + 1).toInt()).toResponseBody(html)
        expectFailure(ArticleFetchFailure.TOO_LARGE) {
            fetcher { it.respond(body = body) }.fetch("https://example.com/a")
        }
    }

    @Test
    fun `không có Content-Length thì dừng đọc ngay khi vượt 2 MB`() = runTest {
        val source = TrackingSource(totalBytes = 10L * 1024 * 1024)
        val body = object : ResponseBody() {
            override fun contentType(): MediaType = html
            override fun contentLength(): Long = -1L
            override fun source(): BufferedSource = source.buffered
        }

        expectFailure(ArticleFetchFailure.TOO_LARGE) {
            fetcher { it.respond(body = body) }.fetch("https://example.com/a")
        }

        assertTrue(
            "Đã đọc ${source.bytesServed} byte",
            source.bytesServed <= ArticleFetcher.MAX_BYTES + 64 * 1024,
        )
    }

    @Test
    fun `nội dung trích được quá ít thì báo không đọc được nội dung`() = runTest {
        expectFailure(ArticleFetchFailure.NO_CONTENT) {
            fetcher { it.respond(body = SampleHtml.paywallPage.toResponseBody(html)) }.fetch("https://example.com/a")
        }
    }

    @Test
    fun `máy chủ không phản hồi kịp thì báo hết thời gian`() = runTest {
        expectFailure(ArticleFetchFailure.TIMEOUT) {
            fetcher { throw SocketTimeoutException("timeout") }.fetch("https://example.com/a")
        }
    }

    @Test
    fun `vượt tổng thời gian cho phép thì báo hết thời gian và huỷ request`() = runTest {
        val cancelled = AtomicBoolean(false)
        val fetcher = ArticleFetcher(
            client = ArticleFetcher.defaultClient().newBuilder()
                .addInterceptor(
                    Interceptor { chain ->
                        // Chờ tới khi call bị huỷ (tối đa 5 giây) để mô phỏng máy chủ treo.
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(10)
                        cancelled.set(chain.call().isCanceled())
                        throw IOException("Canceled")
                    },
                )
                .build(),
            totalTimeoutMillis = 200,
        )

        expectFailure(ArticleFetchFailure.TIMEOUT) { fetcher.fetch("https://example.com/cham") }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!cancelled.get() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("Request phải bị huỷ khi hết thời gian", cancelled.get())
    }

    @Test
    fun `có mạng nhưng không kết nối được trang khác với mất mạng giữa chừng`() = runTest {
        expectFailure(ArticleFetchFailure.CONNECTION_FAILED) {
            fetcher { throw UnknownHostException("khong-ton-tai.example") }.fetch("https://khong-ton-tai.example/a")
        }

        val online = AtomicBoolean(true)
        val dropping = fetcher(isOnline = { online.get() }) {
            online.set(false)
            throw UnknownHostException("example.com")
        }
        expectFailure(ArticleFetchFailure.NO_NETWORK) { dropping.fetch("https://example.com/a") }
    }

    @Test
    fun `huỷ coroutine thì huỷ request đang chạy`() = runTest {
        val started = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val fetcher = ArticleFetcher(
            client = ArticleFetcher.defaultClient().newBuilder()
                .addInterceptor(
                    Interceptor { chain ->
                        started.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(10)
                        cancelled.set(chain.call().isCanceled())
                        throw IOException("Canceled")
                    },
                )
                .build(),
        )

        val job = async(start = CoroutineStart.UNDISPATCHED) { fetcher.fetch("https://example.com/a") }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        job.cancel()
        try {
            job.await()
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            // Đúng: huỷ lan tới bên gọi, không bị đổi thành lỗi đọc bài.
        }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!cancelled.get() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(cancelled.get())
    }

    @Test
    fun `đã nhận header nhưng body treo sau chuyển hướng - báo hết thời gian đúng hạn, huỷ call và đóng body`() =
        runTest {
            val body = HangingBody(html)
            val fetcher = fetcher(totalTimeoutMillis = 400) { request ->
                if (request.url.encodedPath == "/a") {
                    request.redirect("/b")
                } else {
                    body.call = requireNotNull(currentCall.get())
                    request.respond(body = body)
                }
            }

            val startedAt = System.nanoTime()
            expectFailure(ArticleFetchFailure.TIMEOUT) { fetcher.fetch("https://example.com/a") }
            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

            assertEquals(2, requests.size)
            assertTrue("Đã nhận header của trang cuối", body.readStarted.await(1, TimeUnit.SECONDS))
            // Body treo tới 10 giây; fetch phải trả lỗi gần hạn 400 ms chứ không chờ lần đọc đang chặn.
            assertTrue("Mất $elapsedMillis ms", elapsedMillis < 3_000)
            assertTrue("Call phải bị huỷ để thoát lần đọc đang chặn", body.awaitClosed())
            assertTrue(body.call!!.isCanceled())
        }

    @Test
    fun `huỷ coroutine khi đang đọc body thì huỷ call và đóng body ngay`() = runTest {
        val body = HangingBody(html)
        val fetcher = fetcher { request ->
            body.call = requireNotNull(currentCall.get())
            request.respond(body = body)
        }

        val job = async(start = CoroutineStart.UNDISPATCHED) { fetcher.fetch("https://example.com/a") }
        assertTrue(body.readStarted.await(5, TimeUnit.SECONDS))
        val startedAt = System.nanoTime()
        job.cancel()
        try {
            job.await()
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            // Đúng: huỷ lan tới bên gọi, không chờ lần đọc body đang chặn.
        }
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertTrue("Mất $elapsedMillis ms", elapsedMillis < 3_000)
        assertTrue(body.awaitClosed())
        assertTrue(body.call!!.isCanceled())
    }

    @Test
    fun `request sau chuyển hướng chỉ được dùng phần thời gian còn lại của hạn chung`() = runTest {
        val timeouts = mutableListOf<Long>()
        val fetcher = fetcher(totalTimeoutMillis = 2_000) { request ->
            synchronized(timeouts) { timeouts += requireNotNull(currentCall.get()).timeout().timeoutNanos() }
            if (request.url.encodedPath == "/a") {
                Thread.sleep(300)
                request.redirect("/b")
            } else {
                request.respond()
            }
        }

        fetcher.fetch("https://example.com/a")

        val (first, second) = timeouts.map(TimeUnit.NANOSECONDS::toMillis)
        assertTrue("Request đầu: $first ms", first in 1..2_000)
        assertTrue("Request sau chuyển hướng: $second ms", second in 1..1_700)
    }

    private fun noCanonical() =
        SampleHtml.newsArticle().replace(Regex("<link rel=\"canonical\"[^>]*>"), "").toResponseBody(html)

    /**
     * Body trả header ngay nhưng lần đọc đầu chặn tới khi call bị huỷ (tối đa 10 giây), giống socket của máy chủ
     * gửi header rồi im lặng. Call bị huỷ thì ném IOException như OkHttp khi socket bị đóng.
     */
    private class HangingBody(private val type: MediaType) : ResponseBody() {
        @Volatile
        var call: Call? = null
        val readStarted = CountDownLatch(1)
        private val closed = CountDownLatch(1)

        private val source: BufferedSource by lazy {
            object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    readStarted.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while (call?.isCanceled() != true && System.nanoTime() < deadline) Thread.sleep(10)
                    throw IOException("Canceled")
                }

                override fun timeout(): Timeout = Timeout.NONE

                override fun close() = closed.countDown()
            }.buffer()
        }

        override fun contentType(): MediaType = type
        override fun contentLength(): Long = -1L
        override fun source(): BufferedSource = source

        fun awaitClosed(): Boolean = closed.await(5, TimeUnit.SECONDS)
    }

    /** Nguồn dữ liệu "vô hạn" đếm số byte đã phát ra, để kiểm tra fetcher dừng đọc sớm. */
    private class TrackingSource(private val totalBytes: Long) : Source {
        @Volatile
        var bytesServed = 0L
            private set
        val buffered: BufferedSource by lazy { buffer() }

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (bytesServed >= totalBytes) return -1
            val count = minOf(byteCount, 8L * 1024, totalBytes - bytesServed)
            sink.write(ByteArray(count.toInt()) { 'a'.code.toByte() })
            bytesServed += count
            return count
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() = Unit
    }
}
