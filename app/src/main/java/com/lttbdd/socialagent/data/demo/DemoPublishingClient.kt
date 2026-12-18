package com.lttbdd.socialagent.data.demo

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.PublishResult
import com.lttbdd.socialagent.core.model.ReconcileResult
import com.lttbdd.socialagent.core.publishing.PublishErrorReason
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.fake.FakeSocialChannelClient
import com.lttbdd.socialagent.data.publishing.PublishKeyFactory
import com.lttbdd.socialagent.data.publishing.PublishKeyBinding
import com.lttbdd.socialagent.data.publishing.boundToPublishKey
import com.lttbdd.socialagent.data.social.PublishDestinations
import com.lttbdd.socialagent.data.social.PublishJournal
import java.util.UUID

internal const val DEMO_PUBLISH_KEY_PREFIX = "demo:v1:"

/** Chốt chế độ lúc xếp hàng; worker không đọc lại công tắc Demo để chọn client. */
internal class DemoPublishKeyFactory(
    private val demo: DemoModeStore,
    private val destinations: PublishDestinations,
) : PublishKeyFactory {
    override suspend fun create(channel: ChannelType): String? =
        if (demo.isEnabledForPublishing()) "$DEMO_PUBLISH_KEY_PREFIX${UUID.randomUUID()}" else destinations.newKey(channel)

    override fun requiresDestinationConfirmation(key: String): Boolean =
        !key.startsWith("v1:") && !key.startsWith(DEMO_PUBLISH_KEY_PREFIX)
}

/** Tác vụ Demo luôn vào fake kể cả khi người dùng đã tắt Demo hoặc khởi động lại app. */
internal class DemoPublishingClient(
    private val real: SocialChannelClient,
    private val journal: PublishJournal,
    private val fake: SocialChannelClient = FakeSocialChannelClient(real.type),
) : SocialChannelClient by real, PublishKeyBinding {
    override fun forPublishKey(key: String): SocialChannelClient {
        if (!key.startsWith(DEMO_PUBLISH_KEY_PREFIX)) return real.boundToPublishKey(key)
        return object : SocialChannelClient by this {
            override suspend fun findPublishedPost(draft: Draft, sinceMillis: Long): ReconcileResult {
                val receipt = journal.receiptForReconciliation(type, key)
                return if (receipt?.remotePostId != null && receipt.url != null) {
                    ReconcileResult.Found(receipt.remotePostId, receipt.url)
                } else ReconcileResult.NotFound
            }
        }
    }

    override suspend fun publish(draft: Draft, idempotencyKey: String): PublishResult {
        if (!idempotencyKey.startsWith(DEMO_PUBLISH_KEY_PREFIX)) return real.publish(draft, idempotencyKey)
        if (!draft.approved || draft.channel != type) {
            return PublishResult.PermanentError(PublishErrorReason.CONTENT_REJECTED)
        }
        return journal.publish(type, idempotencyKey) { fake.publish(draft, idempotencyKey) }
    }
}
