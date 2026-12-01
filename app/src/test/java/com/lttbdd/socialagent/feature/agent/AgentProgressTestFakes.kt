package com.lttbdd.socialagent.feature.agent

import com.lttbdd.socialagent.core.ai.ContentAgent
import com.lttbdd.socialagent.core.model.AgentEvent
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.RewriteInstruction
import com.lttbdd.socialagent.core.model.TopicBrief
import com.lttbdd.socialagent.data.review.DraftApprovalGuard
import com.lttbdd.socialagent.data.review.DraftApprovalResult
import com.lttbdd.socialagent.data.review.DraftContentUpdateResult
import com.lttbdd.socialagent.data.review.DraftReviewRepository
import com.lttbdd.socialagent.data.review.DraftRevokeResult
import com.lttbdd.socialagent.data.review.PublishGateResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onCompletion

/** Fake dùng chung cho test màn tiến độ agent (#29, #30). Không gọi API/LLM thật. */

internal fun sampleBrief(channels: Set<ChannelType>, id: String = "brief-1") = TopicBrief(
    id = id,
    topic = "Ra mắt tính năng AI mới",
    goal = "Tăng tương tác",
    audience = "Lập trình viên",
    tone = "professional",
    language = ContentLanguage.VI,
    channels = channels,
)

internal fun sampleDraft(channel: ChannelType, text: String, briefId: String = "brief-1") = Draft(
    id = "$briefId-${channel.name.lowercase()}",
    topicId = briefId,
    channel = channel,
    text = text,
)

/** [ContentAgent] giả: điều khiển được Flow trả về và ghi nhận các lần gọi [regenerate]. */
internal class ControllableContentAgent(
    private val generateFlow: (TopicBrief) -> Flow<AgentEvent>,
    private val regenerateFlow: (TopicBrief, ChannelType) -> Flow<AgentEvent> = { _, _ -> emptyFlow() },
) : ContentAgent {
    val regenerateCalls = mutableListOf<Pair<TopicBrief, ChannelType>>()

    override fun generate(brief: TopicBrief): Flow<AgentEvent> = generateFlow(brief)

    override fun regenerate(brief: TopicBrief, channel: ChannelType): Flow<AgentEvent> {
        regenerateCalls += brief to channel
        return regenerateFlow(brief, channel)
    }

    override suspend fun rewriteParagraph(
        draft: Draft,
        paragraph: String,
        instruction: RewriteInstruction,
    ): String = paragraph

    override suspend fun regenerateImage(draft: Draft): String = ""
}

/** Ghi nhận việc collector huỷ Flow, tương đương request LLM đang stream bị huỷ. */
internal class CancellationProbe {
    var cancelled: Boolean = false
        private set

    fun <T> track(flow: Flow<T>): Flow<T> = flow.onCompletion { cause ->
        if (cause is CancellationException) cancelled = true
    }
}

/**
 * [DraftReviewRepository] giả bám theo hành vi của `RoomDraftReviewRepository` ở phần lưu bản nháp agent:
 * luôn ép `approved = false` và từ chối ghi đè bản nháp đã duyệt (#121).
 */
internal class FakeDraftReviewRepository : DraftReviewRepository {
    private val draftsFlow = MutableStateFlow<List<Draft>>(emptyList())
    val savedDrafts: List<Draft> get() = draftsFlow.value
    var saveCallCount: Int = 0
    var failOnSave: Boolean = false

    /** Lưu thất bại cho riêng các ID này để kiểm tra lỗi lưu của một kênh. */
    var failSaveForDraftIds: Set<String> = emptySet()

    /** Nếu khác `null`, mỗi lần lưu chờ cổng này mở để giả lập ghi Room chậm. */
    var saveGate: CompletableDeferred<Unit>? = null

    fun seedExisting(draft: Draft) {
        draftsFlow.value = draftsFlow.value.filterNot { it.id == draft.id } + draft
    }

    fun replaceWithUserEditedAndApproved(draft: Draft) {
        draftsFlow.value = draftsFlow.value.filterNot { it.id == draft.id } + draft
    }

    override fun observeDrafts(): Flow<List<Draft>> = draftsFlow

    override suspend fun saveAgentDraft(draft: Draft): Result<Draft> {
        saveCallCount++
        saveGate?.await()
        if (failOnSave || draft.id in failSaveForDraftIds) {
            return Result.failure(IllegalStateException("Disk full"))
        }
        if (draftsFlow.value.any { it.id == draft.id && it.approved }) {
            return Result.failure(IllegalStateException("Không thể ghi đè bản nháp đã duyệt"))
        }
        val sanitized = DraftApprovalGuard.sanitizeAgentDraft(draft)
        draftsFlow.value = draftsFlow.value.filterNot { it.id == sanitized.id } + sanitized
        return Result.success(sanitized)
    }

    override suspend fun updateDraftContent(draftId: String, newText: String): DraftContentUpdateResult =
        DraftContentUpdateResult.NotFound

    override suspend fun updateImageAltText(draftId: String, altText: String?): DraftContentUpdateResult =
        DraftContentUpdateResult.NotFound

    override suspend fun approveDraft(draftId: String, expectedText: String): DraftApprovalResult =
        DraftApprovalResult.NotFound

    override suspend fun revokeApproval(draftId: String): DraftRevokeResult = DraftRevokeResult.NotFound

    override suspend fun requestPublish(draftId: String): PublishGateResult = PublishGateResult.NotFound
}
