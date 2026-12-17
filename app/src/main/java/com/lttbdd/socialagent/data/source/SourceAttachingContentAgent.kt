package com.lttbdd.socialagent.data.source

import com.lttbdd.socialagent.core.ai.ContentAgent
import com.lttbdd.socialagent.core.model.AgentEvent
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.RewriteInstruction
import com.lttbdd.socialagent.core.model.TopicBrief
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * Decorator gắn lại bài nguồn (Issue #58) vào brief trước khi chạy agent.
 *
 * Màn Tạo bài chỉ truyền các trường ngắn của brief qua `Bundle` điều hướng (tránh `TransactionTooLargeException`),
 * còn bài nguồn được lưu trong [SourceArticleRepository] theo `brief.id`. Decorator này lấy lại bài theo id
 * cho cả lượt chạy chính lẫn lượt chạy lại một kênh, nên màn tiến độ (#29) không cần biết tới bài nguồn.
 */
class SourceAttachingContentAgent(
    private val delegate: ContentAgent,
    private val sources: SourceArticleRepository,
) : ContentAgent {

    override fun generate(brief: TopicBrief): Flow<AgentEvent> = flow {
        emitAll(delegate.generate(withSource(brief)))
    }

    override fun regenerate(brief: TopicBrief, channel: ChannelType): Flow<AgentEvent> = flow {
        emitAll(delegate.regenerate(withSource(brief), channel))
    }

    override suspend fun rewriteParagraph(
        draft: Draft,
        paragraph: String,
        instruction: RewriteInstruction,
    ): String = delegate.rewriteParagraph(draft, paragraph, instruction)

    override suspend fun regenerateImage(draft: Draft): String = delegate.regenerateImage(draft)

    private suspend fun withSource(brief: TopicBrief): TopicBrief {
        if (brief.source != null) return brief
        val source = sources.find(brief.id) ?: return brief
        return brief.copy(source = source)
    }
}
