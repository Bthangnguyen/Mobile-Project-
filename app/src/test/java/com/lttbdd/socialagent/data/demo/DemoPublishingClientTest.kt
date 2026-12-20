package com.lttbdd.socialagent.data.demo

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.PublishResult
import com.lttbdd.socialagent.core.model.ReconcileResult
import com.lttbdd.socialagent.core.publishing.PublishErrorReason
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.fake.FakeSocialChannelClient
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.social.MemoryPublishReceiptStore
import com.lttbdd.socialagent.data.social.PublishDestinations
import com.lttbdd.socialagent.data.social.PublishJournal
import com.lttbdd.socialagent.data.social.PublishingAccounts
import com.lttbdd.socialagent.data.publishing.PublishKeyBinding
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DemoPublishingClientTest {
    @Test
    fun reconciliationUsesTaskModeAndExactKeyInsteadOfCurrentDemoToggle() = runTest {
        val keys = mutableListOf<String>()
        val real = object : SocialChannelClient by CountingClient(ChannelType.FACEBOOK), PublishKeyBinding {
            override fun forPublishKey(key: String): SocialChannelClient {
                keys += key
                return object : SocialChannelClient by this {
                    override suspend fun findPublishedPost(draft: Draft, sinceMillis: Long) =
                        ReconcileResult.Found("live-post", "https://example.com/live-post")
                }
            }
        }
        val journal = PublishJournal()
        val client = DemoPublishingClient(real, journal)
        val draft = Draft("draft", "topic", real.type, "Demo", approved = true)
        val demoKey = "demo:v1:test-task"
        val result = client.publish(draft, demoKey) as PublishResult.Success
        val restarted = DemoPublishingClient(real, journal)
        assertEquals(ReconcileResult.Found(result.remotePostId, result.url),
            restarted.forPublishKey(demoKey).findPublishedPost(draft, 0))
        assertEquals(ReconcileResult.NotFound,
            restarted.forPublishKey("demo:v1:other-task").findPublishedPost(draft, 0))
        assertTrue(keys.isEmpty())
        assertEquals(ReconcileResult.Found("live-post", "https://example.com/live-post"),
            client.forPublishKey("v1:real-task:account").findPublishedPost(draft, 0))
        assertEquals(listOf("v1:real-task:account"), keys)
    }

    private class DemoStore : DemoModeStore {
        val enabled = MutableStateFlow(true)
        override fun observe() = enabled
        override suspend fun setEnabled(enabled: Boolean) { this.enabled.value = enabled }
    }

    @Test
    fun demoDoesNotReadRealTokensAndStaysFakeAfterToggleAndRestart() = runTest {
        for (type in ChannelType.entries) {
            val demo = DemoStore()
            val destinations = PublishDestinations(PublishingAccounts { error("Demo không đọc token thật") })
            val factory = DemoPublishKeyFactory(demo, destinations)
            val key = requireNotNull(factory.create(type))
            val receipts = MemoryPublishReceiptStore()
            val real = CountingClient(type)
            val draft = Draft("draft", "topic", type, "Demo đã duyệt", approved = true)
            demo.setEnabled(false)
            val result = DemoPublishingClient(real, PublishJournal(receipts)).publish(draft, key)
            assertTrue(result is PublishResult.Success)
            val restarted = DemoPublishingClient(real, PublishJournal(receipts))
            assertEquals(result, restarted.publish(draft, key))
            assertEquals(0, real.calls)
        }
    }

    @Test
    fun liveTaskKeepsItsDestinationWhenDemoIsLaterEnabled() = runTest {
        val demo = DemoStore().apply { enabled.value = false }
        val destinations = PublishDestinations(PublishingAccounts {
            listOf("member" to OAuthToken("test-only", null, "w_member_social"))
        })
        val key = requireNotNull(DemoPublishKeyFactory(demo, destinations).create(ChannelType.LINKEDIN))
        demo.setEnabled(true)
        val real = CountingClient(ChannelType.LINKEDIN)
        val draft = Draft("draft", "topic", real.type, "Đã duyệt", approved = true)

        DemoPublishingClient(real, PublishJournal()).publish(draft, key)

        assertTrue(key.startsWith("v1:"))
        assertEquals(1, real.calls)
    }

    @Test
    fun demoDoesNotPublishUnapprovedOrWrongChannelDrafts() = runTest {
        val real = CountingClient(ChannelType.FACEBOOK)
        val fake = CountingClient(real.type)
        val client = DemoPublishingClient(real, PublishJournal(), fake)
        val draft = Draft("draft", "topic", real.type, "Demo")
        val expected = PublishResult.PermanentError(PublishErrorReason.CONTENT_REJECTED)
        assertEquals(expected, client.publish(draft, "${DEMO_PUBLISH_KEY_PREFIX}unapproved"))
        assertEquals(expected, client.publish(draft.copy(approved = true, channel = ChannelType.LINKEDIN), "${DEMO_PUBLISH_KEY_PREFIX}wrong"))
        assertEquals(0, real.calls)
        assertEquals(0, fake.calls)
    }

    @Test
    fun publishingModeReadFailureDoesNotFallbackToRealAccounts() = runTest {
        val failure = java.io.IOException("Không đọc chế độ")
        val demo = object : DemoModeStore {
            override fun observe() = kotlinx.coroutines.flow.flowOf(false)
            override suspend fun setEnabled(enabled: Boolean) = Unit
            override suspend fun isEnabledForPublishing(): Boolean = throw failure
        }
        val factory = DemoPublishKeyFactory(demo, PublishDestinations(PublishingAccounts { error("Không đọc token thật") }))
        assertSame(failure, runCatching { factory.create(ChannelType.FACEBOOK) }.exceptionOrNull())
    }

    private class CountingClient(override val type: ChannelType) : SocialChannelClient by FakeSocialChannelClient(type, 0) {
        var calls = 0
        override suspend fun publish(draft: Draft, idempotencyKey: String): PublishResult {
            calls++
            return PublishResult.Success("id", "https://example.com/id")
        }
    }
}
