package com.lttbdd.socialagent.data.source

import com.lttbdd.socialagent.core.ai.ContentAgent
import com.lttbdd.socialagent.core.model.AgentEvent
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.RewriteInstruction
import com.lttbdd.socialagent.core.model.TopicBrief
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

    /** Brief như sau khi đi qua Bundle điều hướng: không còn bài nguồn. */
    private val briefFromBundle = TopicBrief(
        id = "brief-1",
        topic = "AI agent",
        goal = "Chia sẻ",
        audience = "Dev",
        tone = "friendly",
        language = ContentLanguage.VI,
        channels = setOf(ChannelType.FACEBOOK, ChannelType.LINKEDIN),
    )

    @Test
    fun `generate và regenerate gắn lại bài nguồn theo brief id`() = runTest {
        val sources = FakeSourceArticleRepository()
        val article = sampleSourceArticle()
        sources.save("brief-1", article)
        val delegate = RecordingAgent()
        val agent = SourceAttachingContentAgent(delegate, sources)

        assertEquals(listOf(AgentEvent.BriefReady("ok")), agent.generate(briefFromBundle).toList())
        agent.regenerate(briefFromBundle, ChannelType.LINKEDIN).toList()

        assertEquals(article, delegate.generated.single().source)
        assertEquals(article, delegate.regenerated.single().first.source)
        assertEquals(ChannelType.LINKEDIN, delegate.regenerated.single().second)
    }

    @Test
    fun `không có bài nguồn đã lưu thì giữ nguyên brief`() = runTest {
        val delegate = RecordingAgent()
        SourceAttachingContentAgent(delegate, FakeSourceArticleRepository()).generate(briefFromBundle).toList()

        assertSame(briefFromBundle, delegate.generated.single())
        assertNull(delegate.generated.single().source)
    }

    @Test
    fun `brief đã có bài nguồn thì không tra lại`() = runTest {
        val sources = FakeSourceArticleRepository()
        sources.save("brief-1", sampleSourceArticle(title = "Bài cũ trong kho"))
        val withSource = briefFromBundle.copy(source = sampleSourceArticle(title = "Bài đang dùng"))
        val delegate = RecordingAgent()

        SourceAttachingContentAgent(delegate, sources).generate(withSource).toList()

        assertEquals("Bài đang dùng", delegate.generated.single().source?.title)
    }

    @Test
    fun `viết lại đoạn và sinh lại ảnh chuyển thẳng cho agent bên trong`() = runTest {
        val agent = SourceAttachingContentAgent(RecordingAgent(), FakeSourceArticleRepository())
        val draft = Draft(id = "d1", topicId = "brief-1", channel = ChannelType.FACEBOOK, text = "Bài")

        assertEquals("rewritten", agent.rewriteParagraph(draft, "Bài", RewriteInstruction.SHORTER))
        assertEquals("image://1", agent.regenerateImage(draft))
    }
}
