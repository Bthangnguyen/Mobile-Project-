package com.lttbdd.socialagent.data.fake

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.PublishResult
import com.lttbdd.socialagent.core.model.ReconcileResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class FakeSocialChannelClientTest {

    private var nowMillis = 10_000L
    private val client = FakeSocialChannelClient(ChannelType.FACEBOOK, latencyMillis = 0, clock = { nowMillis })
    private val draft = Draft(id = "d1", topicId = "t1", channel = ChannelType.FACEBOOK, text = "Hello")

    @Test
    fun `publish twice with same key does not create duplicate post`() = runTest {
        val first = client.publish(draft, idempotencyKey = "key-1")
        val second = client.publish(draft, idempotencyKey = "key-1")

        assertEquals(first, second)
        assertEquals(1, client.publishedCount)
    }

    @Test
    fun `publish with different keys creates separate posts`() = runTest {
        val first = client.publish(draft, idempotencyKey = "key-1")
        val second = client.publish(draft, idempotencyKey = "key-2")

        assertNotEquals(first, second)
        assertEquals(2, client.publishedCount)
    }

    // ---------- #94: đối soát ----------

    @Test
    fun `published draft is found with the same remote id and link`() = runTest {
        val published = client.publish(draft, idempotencyKey = "key-1") as PublishResult.Success

        assertEquals(
            ReconcileResult.Found(published.remotePostId, published.url),
            client.findPublishedPost(draft, sinceMillis = 0),
        )
    }

    @Test
    fun `draft that was never published is not found`() = runTest {
        client.publish(draft, idempotencyKey = "key-1")

        assertEquals(
            ReconcileResult.NotFound,
            client.findPublishedPost(draft.copy(id = "d2"), sinceMillis = 0),
        )
    }

    @Test
    fun `post published before the search window is not found`() = runTest {
        client.publish(draft, idempotencyKey = "key-1")

        assertEquals(
            ReconcileResult.NotFound,
            client.findPublishedPost(draft, sinceMillis = nowMillis + 1),
        )
    }

    @Test
    fun `post published exactly at the start of the search window is found`() = runTest {
        val published = client.publish(draft, idempotencyKey = "key-1") as PublishResult.Success

        assertEquals(
            ReconcileResult.Found(published.remotePostId, published.url),
            client.findPublishedPost(draft, sinceMillis = nowMillis),
        )
    }

    @Test
    fun `replaying the same key keeps the original publish time`() = runTest {
        val published = client.publish(draft, idempotencyKey = "key-1") as PublishResult.Success
        nowMillis += 60_000
        client.publish(draft, idempotencyKey = "key-1")

        assertEquals(
            ReconcileResult.Found(published.remotePostId, published.url),
            client.findPublishedPost(draft, sinceMillis = nowMillis - 60_000),
        )
    }

    @Test
    fun `reconcile never creates a post`() = runTest {
        client.findPublishedPost(draft, sinceMillis = 0)

        assertEquals(0, client.publishedCount)
    }
}
