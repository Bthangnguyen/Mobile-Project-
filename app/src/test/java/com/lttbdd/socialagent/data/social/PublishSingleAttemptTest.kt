package com.lttbdd.socialagent.data.social

import com.sun.net.httpserver.HttpServer
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class PublishSingleAttemptTest {
    @Test
    fun putImageBodyDoesNotRepeatActualRequestOn503WithRetryAfterZero() {
        val received = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/upload") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val count = received.incrementAndGet()
            exchange.responseHeaders.add("Retry-After", "0")
            exchange.responseHeaders.add("Connection", "close")
            exchange.sendResponseHeaders(if (count == 1) 503 else 200, -1)
            exchange.close()
        }
        server.start()
        val client = publishOkHttpClient()
        try {
            val request = Request.Builder()
                .url("http://127.0.0.1:${server.address.port}/upload")
                .put("image-bytes".toRequestBody().singleAttempt())
                .build()
            client.newCall(request).execute().use { assertEquals(503, it.code) }
            assertEquals(1, received.get())
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            server.stop(0)
        }
    }
}
