package com.lttbdd.socialagent.feature.compose

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Kênh truyền chủ đề/link được chia sẻ từ app khác (`MainActivity`) sang [ComposeFragment] (Issue #60).
 */
@Singleton
class SharedTopicBus @Inject constructor() {
    private val channel = Channel<String>(Channel.BUFFERED)
    val topics: Flow<String> = channel.receiveAsFlow()

    fun publish(topic: String) {
        if (topic.isNotBlank()) channel.trySend(topic)
    }
}
