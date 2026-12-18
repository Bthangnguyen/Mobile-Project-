package com.lttbdd.socialagent.data.source

import com.lttbdd.socialagent.core.ai.ContentAgent
import com.lttbdd.socialagent.core.model.AgentEvent
import com.lttbdd.socialagent.core.model.AgentStep
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.RewriteInstruction
import com.lttbdd.socialagent.core.model.TopicBrief
import com.lttbdd.socialagent.data.ai.ChannelFailureReason
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceAttachingContentAgentTest {

    private class RecordingAgent : ContentAgent {
        val generated = mutableListOf<TopicBrief>()
        val regenerated = mutableListOf<Pair<TopicBrief, ChannelType>>()

        override fun generate(brief: TopicBrief): Flow<AgentEvent> {
            generated += brief
            return flowOf(AgentEvent.BriefReady("ok"))
        }

        override fun regenerate(brief: TopicBrief, channel: ChannelType): Flow<AgentEvent> {
            regenerated += brief to channel
            return flowOf(AgentEvent.BriefReady("ok"))
        }

        override suspend fun rewriteParagraph(draft: Draft, paragraph: String, instruction: RewriteInstruction) =
            "rewritten"

        override suspend fun regenerateImage(draft: Draft) = "image://1"
    }

    private val sourceBriefId = SourceBriefIds.newId()

    /** Brief nhập bằng URL như sau khi đi qua Bundle điều hướng: không còn bài nguồn, id mang dấu cần bài nguồn. */
    private val briefFromBundle = TopicBrief(
        id = sourceBriefId,
        topic = "AI agent",
        goal = "Chia sẻ",
        audience = "Dev",
        tone = "friendly",
        language = ContentLanguage.VI,
        channels = setOf(ChannelType.LINKEDIN, ChannelType.FACEBOOK),
    )

    /** Brief nhập topic bằng chữ: id UUID thường. */
    private val textBrief = briefFromBundle.copy(id = "0f8fad5b-d9cb-469f-a165-70867728950e")

    @Test
    fun `generate và regenerate gắn lại bài nguồn theo brief id`() = runTest {
        val sources = FakeSourceArticleRepository()
        val article = sampleSourceArticle()
        sources.save(sourceBriefId, article)
        val delegate = RecordingAgent()
        val agent = SourceAttachingContentAgent(delegate, sources)

        assertEquals(listOf(AgentEvent.BriefReady("ok")), agent.generate(briefFromBundle).toList())
        agent.regenerate(briefFromBundle, ChannelType.LINKEDIN).toList()

        assertEquals(article, delegate.generated.single().source)
        assertEquals(article, delegate.regenerated.single().first.source)
        assertEquals(ChannelType.LINKEDIN, delegate.regenerated.single().second)
    }

    @Test
    fun `brief nhập bằng chữ chạy bình thường, không tra bài nguồn`() = runTest {
        val sources = FakeSourceArticleRepository()
        val delegate = RecordingAgent()

        SourceAttachingContentAgent(delegate, sources).generate(textBrief).toList()

        assertSame(textBrief, delegate.generated.single())
        assertNull(delegate.generated.single().source)
        assertTrue(sources.foundKeys.isEmpty())
    }

    @Test
    fun `brief từ URL mà mất bài nguồn thì không chạy agent và báo lỗi cho từng kênh`() = runTest {
        val delegate = RecordingAgent()

        val events = SourceAttachingContentAgent(delegate, FakeSourceArticleRepository()).generate(briefFromBundle)
            .toList()

        assertTrue("Không được gọi delegate.generate()", delegate.generated.isEmpty())
        assertEquals(
            listOf(
                AgentEvent.ChannelFailed(
                    ChannelType.FACEBOOK,
                    AgentStep.OUTLINE,
                    ChannelFailureReason.SOURCE_ARTICLE_MISSING,
                ),
                AgentEvent.ChannelFailed(
                    ChannelType.LINKEDIN,
                    AgentStep.OUTLINE,
                    ChannelFailureReason.SOURCE_ARTICLE_MISSING,
                ),
            ),
            events,
        )
    }

    @Test
    fun `chạy lại một kênh khi mất bài nguồn thì không chạy agent và chỉ báo lỗi kênh đó`() = runTest {
        val delegate = RecordingAgent()

        val events = SourceAttachingContentAgent(delegate, FakeSourceArticleRepository())
            .regenerate(briefFromBundle, ChannelType.LINKEDIN)
            .toList()

        assertTrue("Không được gọi delegate.regenerate()", delegate.regenerated.isEmpty())
        assertEquals(
            listOf(
                AgentEvent.ChannelFailed(
                    ChannelType.LINKEDIN,
                    AgentStep.OUTLINE,
                    ChannelFailureReason.SOURCE_ARTICLE_MISSING,
                ),
            ),
            events,
        )
    }

    @Test
    fun `đọc bài nguồn lỗi cũng coi là mất bài nguồn`() = runTest {
        val sources = FakeSourceArticleRepository().apply { findError = IOException("disk") }
        val delegate = RecordingAgent()

        val events = SourceAttachingContentAgent(delegate, sources).generate(briefFromBundle).toList()

        assertTrue(delegate.generated.isEmpty())
        assertTrue(
            events.all {
                it is AgentEvent.ChannelFailed && it.reason == ChannelFailureReason.SOURCE_ARTICLE_MISSING
            },
        )
        assertEquals(2, events.size)
    }

    @Test
    fun `brief đã có bài nguồn thì không tra lại`() = runTest {
        val sources = FakeSourceArticleRepository()
        sources.save(sourceBriefId, sampleSourceArticle(title = "Bài cũ trong kho"))
        val withSource = briefFromBundle.copy(source = sampleSourceArticle(title = "Bài đang dùng"))
        val delegate = RecordingAgent()

        SourceAttachingContentAgent(delegate, sources).generate(withSource).toList()

        assertEquals("Bài đang dùng", delegate.generated.single().source?.title)
        assertTrue(sources.foundKeys.isEmpty())
    }

    @Test
    fun `id brief từ URL hợp lệ với khoá kho bài nguồn và khác id UUID thường`() {
        // Cùng quy tắc khoá với FileSourceArticleStore (KEY_PATTERN là private).
        assertTrue(Regex("[A-Za-z0-9_-]{1,64}").matches(sourceBriefId))
        assertTrue(SourceBriefIds.requiresSource(sourceBriefId))
        assertFalse(SourceBriefIds.requiresSource(textBrief.id))
        assertFalse(sourceBriefId == SourceBriefIds.newId())
    }

    @Test
    fun `viết lại đoạn và sinh lại ảnh chuyển thẳng cho agent bên trong`() = runTest {
        val agent = SourceAttachingContentAgent(RecordingAgent(), FakeSourceArticleRepository())
        val draft = Draft(id = "d1", topicId = sourceBriefId, channel = ChannelType.FACEBOOK, text = "Bài")

        assertEquals("rewritten", agent.rewriteParagraph(draft, "Bài", RewriteInstruction.SHORTER))
        assertEquals("image://1", agent.regenerateImage(draft))
    }
}
