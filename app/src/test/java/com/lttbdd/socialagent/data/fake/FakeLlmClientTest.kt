package com.lttbdd.socialagent.data.fake

import com.lttbdd.socialagent.core.model.AgentEvent
import com.lttbdd.socialagent.core.model.AgentStep
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ChatMessage
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.ChatRole
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.core.model.TopicBrief
import com.lttbdd.socialagent.data.ai.ChannelRunContext
import com.lttbdd.socialagent.data.ai.ChannelWritingRules
import com.lttbdd.socialagent.data.ai.ImageAltText
import com.lttbdd.socialagent.data.ai.LlmChannelSubAgent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit test cho [FakeLlmClient] theo Issue #127 (không gọi API thật). */
class FakeLlmClientTest {

    private val client = FakeLlmClient(chunkDelayMillis = 0)

    private val vietnameseDiacriticPattern = Regex(
        """[ăâđêôơưĂÂĐÊÔƠƯáàảãạấầẩẫậắằẳẵặéèẻẽẹếềểễệíìỉĩịóòỏõọốồổỗộớờởỡợúùủũụứừửữựýỳỷỹỵ]""",
    )

    @Test
    fun `streamChat khong phat TokenUsage gia o moi mau ke ca mau cuoi`() = runTest {
        val requests = listOf(
            request(system = "Write in Vietnamese.", user = "Ra mắt sản phẩm mới"),
            request(system = "Write in English.", user = "New product launch"),
            request(system = "Task: plan ONE post. Return only the outline. Write in English.", user = "Topic"),
            request(system = "Task: write alt text for the image. Write in Vietnamese.", user = "Desk photo"),
        )

        for (req in requests) {
            val chunks = client.streamChat(req).toList()
            assertTrue("Phải phát ít nhất một mẩu nội dung", chunks.isNotEmpty())
            assertTrue("Mọi mẩu phải có usage = null", chunks.all { it.usage == null })
            assertNull("Mẩu cuối phải có usage = null", chunks.last().usage)
        }
    }

    @Test
    fun `streamChat tra noi dung tieng Viet tu nhien khi request yeu cau VI`() = runTest {
        val chunks = client.streamChat(
            request(
                system = "Channel rules for Facebook Page:\n- Write in Vietnamese.",
                user = """{"brief":"Ra mắt tính năng mới"}""",
            ),
        ).toList()
        val text = chunks.joinToString("") { it.delta }

        assertTrue("Nội dung VI phải có dấu tiếng Việt", vietnameseDiacriticPattern.containsMatchIn(text))
        assertFalse("Không chứa câu debug cũ", text.contains("để dựng giao diện", ignoreCase = true))
        assertFalse("Không chứa tên Fake LLM", text.contains("Fake LLM", ignoreCase = true))
        assertTrue(
            "Nội dung mẫu phải đạt quy tắc Facebook",
            ChannelWritingRules.of(ChannelType.FACEBOOK).check(text).isEmpty(),
        )
        assertTrue(
            "Nội dung mẫu phải đạt quy tắc LinkedIn",
            ChannelWritingRules.of(ChannelType.LINKEDIN).check(text).isEmpty(),
        )
    }

    @Test
    fun `streamChat tra noi dung tieng Anh tu nhien khi request yeu cau EN`() = runTest {
        val chunks = client.streamChat(
            request(
                system = "Channel rules for LinkedIn:\n- Write in English.",
                user = """{"brief":"Launching our new workflow"}""",
            ),
        ).toList()
        val text = chunks.joinToString("") { it.delta }

        assertFalse("Nội dung EN không được chứa dấu tiếng Việt", vietnameseDiacriticPattern.containsMatchIn(text))
        assertTrue("Nội dung EN phải đủ dài và tự nhiên", text.length >= 120)
        assertTrue(
            "Nội dung mẫu EN phải đạt quy tắc Facebook",
            ChannelWritingRules.of(ChannelType.FACEBOOK).check(text).isEmpty(),
        )
        assertTrue(
            "Nội dung mẫu EN phải đạt quy tắc LinkedIn",
            ChannelWritingRules.of(ChannelType.LINKEDIN).check(text).isEmpty(),
        )
    }

    @Test
    fun `streamChat suy ngon ngu tu tin nhan USER khi SYSTEM khong ghi ro`() = runTest {
        val enText = client.streamChat(
            ChatRequest(
                task = LlmTask.WRITE_POST,
                messages = listOf(ChatMessage(ChatRole.USER, "Write a short launch update for LinkedIn")),
            ),
        ).toList().joinToString("") { it.delta }
        assertFalse(vietnameseDiacriticPattern.containsMatchIn(enText))

        val viText = client.streamChat(
            ChatRequest(
                task = LlmTask.WRITE_POST,
                messages = listOf(ChatMessage(ChatRole.USER, "Viết bài giới thiệu quy trình làm việc mới")),
            ),
        ).toList().joinToString("") { it.delta }
        assertTrue(vietnameseDiacriticPattern.containsMatchIn(viText))
    }

    @Test
    fun `streamChat chay tron tru toan bo cac buoc sub-agent 27 cho VI va EN tren ca 2 kenh`() = runTest {
        for (channel in ChannelType.entries) {
            for (language in ContentLanguage.entries) {
                val subAgent = LlmChannelSubAgent(
                    llm = client,
                    rules = ChannelWritingRules.of(channel),
                )
                val brief = TopicBrief(
                    id = "demo-${channel.name}-${language.name}",
                    topic = if (language == ContentLanguage.VI) "Lịch đăng bài đều đặn" else "Consistent content calendar",
                    goal = "Engagement",
                    audience = "Creators",
                    tone = "Friendly",
                    language = language,
                    channels = setOf(channel),
                )
                val events = mutableListOf<AgentEvent>()
                subAgent.run(
                    ChannelRunContext(brief = brief, channel = channel, sharedBriefSummary = brief.topic),
                ) { events += it }

                val finishedSteps = events.filterIsInstance<AgentEvent.StepFinished>()
                assertTrue(
                    "Phải hoàn tất đủ các bước Dàn ý, Bản nháp, Tự rà",
                    finishedSteps.map { it.step }.containsAll(
                        listOf(AgentStep.OUTLINE, AgentStep.DRAFT, AgentStep.SELF_REVIEW),
                    ),
                )
                assertTrue(
                    "Không có bước nào ghi nhận token giả",
                    finishedSteps.all { it.usage.inputTokens == 0 && it.usage.outputTokens == 0 },
                )

                val done = events.filterIsInstance<AgentEvent.ChannelDone>().single()
                assertFalse("Bản nháp Demo không tự duyệt", done.draft.approved)
                assertTrue(
                    "Bản nháp sau Tự rà không vi phạm quy tắc kênh $channel",
                    ChannelWritingRules.of(channel).check(done.draft.text).isEmpty(),
                )
                if (language == ContentLanguage.VI) {
                    assertTrue(vietnameseDiacriticPattern.containsMatchIn(done.draft.text))
                } else {
                    assertFalse(vietnameseDiacriticPattern.containsMatchIn(done.draft.text))
                }
            }
        }
    }

    @Test
    fun `streamChat sinh alt text hop le cho ca VI va EN`() = runTest {
        val viAlt = client.streamChat(ImageAltText.request("A bright workspace desk", ContentLanguage.VI))
            .toList()
            .joinToString("") { it.delta }
        assertNotNull("Alt text VI phải qua bộ kiểm tra ImageAltText", ImageAltText.validate(viAlt))
        assertTrue(vietnameseDiacriticPattern.containsMatchIn(viAlt))

        val enAlt = client.streamChat(ImageAltText.request("A bright workspace desk", ContentLanguage.EN))
            .toList()
            .joinToString("") { it.delta }
        assertNotNull("Alt text EN phải qua bộ kiểm tra ImageAltText", ImageAltText.validate(enAlt))
        assertFalse(vietnameseDiacriticPattern.containsMatchIn(enAlt))
    }

    @Test
    fun `classifyComment phan loai xac dinh du 5 nhom CommentCategory`() = runTest {
        assertEquals(CommentCategory.SPAM, client.classifyComment(comment("Nhấn vào link https://example.com nhận quà miễn phí")))
        assertEquals(CommentCategory.SPAM, client.classifyComment(comment("Click here for free money and crypto airdrop!")))
        assertEquals(CommentCategory.NEGATIVE, client.classifyComment(comment("Dịch vụ quá tệ, mình rất thất vọng.")))
        assertEquals(CommentCategory.NEGATIVE, client.classifyComment(comment("Terrible product, it is broken and I want a refund.")))
        assertEquals(CommentCategory.QUESTION, client.classifyComment(comment("Sản phẩm này có bản dùng thử không?")))
        assertEquals(CommentCategory.QUESTION, client.classifyComment(comment("How to connect my LinkedIn account")))
        assertEquals(CommentCategory.PRAISE, client.classifyComment(comment("Bài viết rất hay và hữu ích, cảm ơn nhóm!")))
        assertEquals(CommentCategory.PRAISE, client.classifyComment(comment("Great post, thanks for sharing!")))
        assertEquals(CommentCategory.FEEDBACK, client.classifyComment(comment("Góp ý nhỏ: nhóm nên thêm ví dụ minh họa ở cuối bài.")))
    }

    @Test
    fun `classifyComment uu tien SPAM va NEGATIVE truoc QUESTION va PRAISE`() = runTest {
        assertEquals(
            CommentCategory.SPAM,
            client.classifyComment(comment("Bạn muốn kiếm tiền online không? Nhấn vào link nhé!")),
        )
        assertEquals(
            CommentCategory.NEGATIVE,
            client.classifyComment(comment("Sao dịch vụ tệ vậy? Cảm ơn vì đã làm mình thất vọng.")),
        )
        assertEquals(
            CommentCategory.NEGATIVE,
            client.classifyComment(comment("Why is this app so bad?")),
        )
    }

    @Test
    fun `classifyComment dung ranh gioi tu de khong gan nham tu trung tinh`() = runTest {
        val neutralComments = listOf(
            "Bài phân tích kinh tế quý này trình bày rất rõ ràng.",
            "Theo thực tế triển khai ở nhóm mình thì cần thêm thời gian chuẩn bị.",
            "Mình đã xem tệp đính kèm của nhóm.",
            "Nice badge layout on the new screen.",
        )

        for (text in neutralComments) {
            val category = client.classifyComment(comment(text))
            assertFalse("Không được gắn nhầm '$text' thành NEGATIVE", category == CommentCategory.NEGATIVE)
            assertFalse("Không được gắn nhầm '$text' thành SPAM", category == CommentCategory.SPAM)
        }
    }

    @Test
    fun `classifyComment luon tra cung ket qua cho cung dau vao`() = runTest {
        val sample = comment("Dịch vụ lỗi không dùng được")
        val first = client.classifyComment(sample)
        val second = client.classifyComment(sample)
        assertEquals(CommentCategory.NEGATIVE, first)
        assertEquals(first, second)
    }

    @Test
    fun `draftReply tra cau mau tu nhien theo ngon ngu binh luan`() = runTest {
        val viReply = client.draftReply(
            comment = comment("Bài viết hữu ích quá!", authorName = "Minh"),
            postText = "Chia sẻ kinh nghiệm viết nội dung",
        )
        assertTrue(vietnameseDiacriticPattern.containsMatchIn(viReply))
        assertTrue(viReply.contains("Minh"))

        val enReply = client.draftReply(
            comment = comment("This workflow looks very practical!", authorName = "Alex"),
            postText = "Sharing our content workflow",
        )
        assertFalse(vietnameseDiacriticPattern.containsMatchIn(enReply))
        assertTrue(enReply.contains("Alex"))

        val fallbackEnReply = client.draftReply(
            comment = comment("👍👍", authorName = ""),
            postText = "English launch announcement",
        )
        assertFalse(vietnameseDiacriticPattern.containsMatchIn(fallbackEnReply))
        assertFalse(fallbackEnReply.contains("  "))
    }

    @Test
    fun `draftReply fallback theo ngon ngu bai goc khi comment ngan hoac mo ho`() = runTest {
        val ambiguousComments = listOf("OK", "Ok!", "Hi", "Nice", "10/10", "@minh")
        val viPost = "Sản phẩm mới của chúng tôi giúp lên lịch đăng bài nhanh hơn."
        val enPost = "Our new product launch is live today with smarter scheduling."

        for (text in ambiguousComments) {
            val viFallback = client.draftReply(comment = comment(text, authorName = "Minh"), postText = viPost)
            assertTrue(
                "Comment mơ hồ '$text' trên bài VI phải fallback về tiếng Việt",
                vietnameseDiacriticPattern.containsMatchIn(viFallback),
            )

            val enFallback = client.draftReply(comment = comment(text, authorName = "Alex"), postText = enPost)
            assertFalse(
                "Comment mơ hồ '$text' trên bài EN phải fallback về tiếng Anh",
                vietnameseDiacriticPattern.containsMatchIn(enFallback),
            )
        }

        val defaultViReply = client.draftReply(comment = comment("OK", authorName = ""), postText = "")
        assertTrue(
            "Khi cả comment lẫn bài gốc đều mơ hồ phải mặc định tiếng Việt",
            vietnameseDiacriticPattern.containsMatchIn(defaultViReply),
        )
    }

    @Test
    fun `draftReply nhan dien dung tieng Viet khong dau va khong ep nham sang tieng Anh`() = runTest {
        val accentlessViComments = listOf(
            "Bai viet hay qua, cam on nhom!",
            "San pham nay dung duoc khong?",
            "Gia bao nhieu vay?",
            "Cho hoi cach su dung tinh nang nay",
        )

        for (text in accentlessViComments) {
            val reply = client.draftReply(
                comment = comment(text, authorName = "An"),
                postText = "Our new product launch is live today.",
            )
            assertTrue(
                "Comment tiếng Việt không dấu '$text' phải nhận diện là tiếng Việt",
                vietnameseDiacriticPattern.containsMatchIn(reply),
            )
        }

        val shortAccentlessFallback = client.draftReply(
            comment = comment("Co len", authorName = "Lan"),
            postText = "Sản phẩm mới của chúng tôi vừa ra mắt.",
        )
        assertTrue(
            "Comment ngắn không dấu không rõ từ khoá phải fallback về bài gốc tiếng Việt",
            vietnameseDiacriticPattern.containsMatchIn(shortAccentlessFallback),
        )
    }

    private fun request(system: String, user: String): ChatRequest = ChatRequest(
        task = LlmTask.WRITE_POST,
        messages = listOf(
            ChatMessage(ChatRole.SYSTEM, system),
            ChatMessage(ChatRole.USER, user),
        ),
    )

    private fun comment(text: String, authorName: String = "Người dùng"): Comment = Comment(
        id = "c-1",
        channel = ChannelType.FACEBOOK,
        remotePostId = "post-1",
        authorName = authorName,
        text = text,
        createdAtMillis = 1_700_000_000_000L,
    )
}
