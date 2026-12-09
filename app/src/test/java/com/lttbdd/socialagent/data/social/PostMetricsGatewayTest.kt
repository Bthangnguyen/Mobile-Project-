package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class PostMetricsGatewayTest {
    private var requests = 0
    private fun gateway(store: MetricsTestStore, duringRequest: () -> Unit = {}) = PostMetricsGateway(store.posts, store.destinations,
        PublishHttp(OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            assertEquals("Bearer fake-token", chain.request().header("Authorization"))
            duringRequest()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fake")
                .body("""{"id":"7_42","from":{"id":"7"},"reactions":{"summary":{"total_count":1}},"comments":{"summary":{"total_count":2}},"shares":{"count":3}}""".toResponseBody("application/json".toMediaType())).build()
        }.build(), { 1234 }))

    private suspend fun rejects(reason: MetricsFailure, body: suspend () -> Unit) {
        try { body(); fail("Expected rejection") } catch (e: MetricsException) { assertEquals(reason, e.failure) }
    }

    @Test fun usesPublishingOwnerAndRealGet() = runTest {
        val store = MetricsTestStore(); store.prepare()
        val result = gateway(store).fetch(ChannelType.FACEBOOK, "7_42")
        assertEquals(1, requests)
        assertEquals(1, result.likes)
        assertEquals(2, result.comments)
        assertEquals(3, result.shares)
    }

    @Test fun disconnectedOrWrongAccountNeverCallsApi() = runTest {
        val store = MetricsTestStore(); store.prepare()
        store.accounts = listOf("8" to store.accounts.single().second)
        rejects(MetricsFailure.ACCOUNT) { gateway(store).fetch(ChannelType.FACEBOOK, "7_42") }
        assertEquals(0, requests)
    }

    @Test fun ambiguousPostOrDemoNeverCallsApi() = runTest {
        val store = MetricsTestStore(); val post = store.prepare()
        store.rows = listOf(post, post.copy(id = "other"))
        rejects(MetricsFailure.ACCOUNT) { gateway(store).fetch(ChannelType.FACEBOOK, "7_42") }
        store.rows = listOf(post.copy(idempotencyKey = "demo:v1:fake"))
        rejects(MetricsFailure.ACCOUNT) { gateway(store).fetch(ChannelType.FACEBOOK, "7_42") }
        assertEquals(0, requests)
    }

    @Test fun expiredTokenOrRemovedPermissionDoesNotCallApi() = runTest {
        val store = MetricsTestStore(); store.prepare()
        val owner = store.accounts.single()
        store.accounts = listOf(owner.first to owner.second.copy(expiresAt = 0))
        rejects(MetricsFailure.AUTH) { gateway(store).fetch(ChannelType.FACEBOOK, "7_42") }
        store.accounts = listOf(owner.first to owner.second.copy(scope = "pages_manage_posts"))
        rejects(MetricsFailure.PERMISSION) { gateway(store).fetch(ChannelType.FACEBOOK, "7_42") }
        assertEquals(0, requests)
    }

    @Test fun accountChangedDuringRequestCannotReturnSnapshot() = runTest {
        val store = MetricsTestStore(); store.prepare()
        rejects(MetricsFailure.ACCOUNT) { gateway(store) { store.accounts = emptyList() }.fetch(ChannelType.FACEBOOK, "7_42") }
        assertEquals(1, requests)
    }
}
