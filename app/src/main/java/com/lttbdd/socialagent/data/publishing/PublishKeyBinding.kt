package com.lttbdd.socialagent.data.publishing

import com.lttbdd.socialagent.core.social.SocialChannelClient

/** Gắn khóa lần đăng ở tầng data; giữ nguyên hợp đồng đối soát trong core/. */
internal interface PublishKeyBinding {
    fun forPublishKey(key: String): SocialChannelClient
}

internal fun SocialChannelClient.boundToPublishKey(key: String): SocialChannelClient =
    (this as? PublishKeyBinding)?.forPublishKey(key) ?: this
