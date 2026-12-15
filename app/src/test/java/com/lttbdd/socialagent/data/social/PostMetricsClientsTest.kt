package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PostMetricsClientsTest {
    private val destinations = PublishDestinations(PublishingAccounts { emptyList() })
    private val http = PublishHttp()

    @Test fun bothRealClientsInvokeTheirMetricsImplementation() = runTest {
        var called = 0
        val requestedPosts = mutableListOf<String>()
        val fb = FacebookClient(destinations, http, metrics = {
            called++
            requestedPosts += it
            PostMetrics(ChannelType.FACEBOOK, it, 0, 0, 0, null, 1234)
        }) { null }
        val li = LinkedInClient(destinations, http, readImage = { null }, metrics = {
            called++
            requestedPosts += it
            PostMetrics(ChannelType.LINKEDIN, it, 0, 0, 0, null, 1234)
        })
        assertEquals(0, fb.fetchMetrics("7_42").likes)
        assertEquals(0, li.fetchMetrics("urn:li:share:42").likes)
        assertEquals(2, called)
        assertEquals(listOf("7_42", "urn:li:share:42"), requestedPosts)
    }

    @Test fun unconfiguredRealClientsAndFollowersNeverFallThroughToFake() = runTest {
        val clients = listOf(FacebookClient(destinations, http) { null }, LinkedInClient(destinations, http, { null }))
        clients.forEach { client ->
            try { client.fetchMetrics("unused"); fail("Must not return fake metrics") } catch (e: UnsupportedOperationException) {
                assertEquals(METRICS_NOT_SUPPORTED, e.message)
            }
            try { client.fetchFollowerCount(); fail("Must not return fake followers") } catch (e: UnsupportedOperationException) {
                assertEquals(METRICS_NOT_SUPPORTED, e.message)
            }
        }
    }

    @Test fun bindingPostMetricsDoesNotEnableUnsupportedFollowerMetrics() = runTest {
        var postRequests = 0
        val fb = FacebookClient(destinations, http, metrics = {
            postRequests++
            PostMetrics(ChannelType.FACEBOOK, it, 0, 0, 0, null, 1234)
        }) { null }
        val li = LinkedInClient(destinations, http, readImage = { null }, metrics = {
            postRequests++
            PostMetrics(ChannelType.LINKEDIN, it, 0, 0, 0, null, 1234)
        })
        for (client in listOf(fb, li)) {
            try {
                client.fetchFollowerCount()
                fail("Must not return fake followers when post metrics are configured")
            } catch (e: UnsupportedOperationException) {
                assertEquals(METRICS_NOT_SUPPORTED, e.message)
            }
        }
        assertEquals(0, postRequests)
    }
}
