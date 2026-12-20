package com.lttbdd.socialagent.data.source

import com.lttbdd.socialagent.core.ai.ContentAgent
import com.lttbdd.socialagent.core.model.AgentEvent
import com.lttbdd.socialagent.core.model.AgentStep
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.RewriteInstruction
import com.lttbdd.socialagent.core.model.TopicBrief
import com.lttbdd.socialagent.data.ai.ChannelFailureReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * Decorator gắn lại bài nguồn (Issue #58) vào brief trước khi chạy agent.
 *
 * Màn Tạo bài chỉ truyền các trường ngắn của brief qua `Bundle` điều hướng (tránh `TransactionTooLargeException`),
 * còn bài nguồn được lưu trong [SourceArticleRepository] theo `brief.id`. Decorator này lấy lại bài theo id
 * cho cả lượt chạy chính lẫn lượt chạy lại một kênh, nên màn tiến độ (#29) không cần biết tới bài nguồn.
 *
 * Brief tạo từ URL ([SourceBriefIds.requiresSource]) mà không tìm thấy bài (bộ nhớ tạm bị hệ thống dọn, đọc tệp lỗi)
 * thì **không** chạy agent: mỗi kênh nhận [AgentEvent.ChannelFailed] với [ChannelFailureReason.SOURCE_ARTICLE_MISSING]
 * để màn tiến độ báo rõ, thay vì âm thầm viết bài như topic thường mà không dựa trên bài nguồn và không ghi nguồn.
 */
class SourceAttachingContentAgent(
    private val delegate: ContentAgent,
    private val sources: SourceArticleRepository,
) : ContentAgent {

    override fun generate(brief: TopicBrief): Flow<AgentEvent> = flow {
        val prepared = withSource(brief)
            ?: return@flow failMissingSource(brief.channels.sortedBy { it.ordinal })
        emitAll(delegate.generate(prepared))
    }

    override fun regenerate(brief: TopicBrief, channel: ChannelType): Flow<AgentEvent> = flow {
        val prepared = withSource(brief) ?: return@flow failMissingSource(listOf(channel))
        emitAll(delegate.regenerate(prepared, channel))
    }

    override suspend fun rewriteParagraph(
        draft: Draft,
        paragraph: String,
        instruction: RewriteInstruction,
    ): String = delegate.rewriteParagraph(draft, paragraph, instruction)

    override suspend fun regenerateImage(draft: Draft): String = delegate.regenerateImage(draft)

    /** Brief đã gắn bài nguồn; `null` khi brief bắt buộc có bài nguồn nhưng không lấy lại được. */
    private suspend fun withSource(brief: TopicBrief): TopicBrief? {
        if (brief.source != null || !SourceBriefIds.requiresSource(brief.id)) return brief
        val source = try {
            sources.find(brief.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        return source?.let { brief.copy(source = it) }
    }

    private suspend fun FlowCollector<AgentEvent>.failMissingSource(channels: List<ChannelType>) {
        channels.forEach { channel ->
            emit(AgentEvent.ChannelFailed(channel, AgentStep.OUTLINE, ChannelFailureReason.SOURCE_ARTICLE_MISSING))
        }
    }
}
