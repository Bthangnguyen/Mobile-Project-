package com.lttbdd.socialagent.data.fake

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.ChatRole
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * LLM giả cho chế độ Demo (F8 nâng cao, Issue #73 và #127): không cần API key, không gọi mạng.
 *
 * - [streamChat] luôn phát `usage = null` ở mọi mẩu để không tạo token giả: thống kê token/chi phí (#74)
 *   không ghi bản ghi Demo, còn nhật ký agent (#31) chỉ ghi `TokenUsage.ZERO` (`$0.00`).
 * - Nội dung mẫu suy ra ngôn ngữ VI/EN từ [ChatRequest] và tuân thủ quy tắc kênh của #27 (không Markdown,
 *   không vượt giới hạn ký tự/hashtag, đủ dài để dựng thử Dàn ý, Bản nháp, Tự rà, Viết lại đoạn).
 * - Request có ảnh (Nhập từ ảnh, #59) nhận JSON mẫu đúng dạng `{title, keyPoints}`; nội dung tự nói rõ là mẫu,
 *   không giả vờ đã đọc ảnh của người dùng.
 * - [classifyComment] phân loại xác định đủ 5 nhóm [CommentCategory] (kể cả `NEGATIVE` và `SPAM`) dùng
 *   ranh giới từ để tránh gắn nhầm từ trung tính như "kinh tế" hay "thực tế".
 * - Ghi chú phối hợp với #45 (tự trả lời comment): khi đang bật chế độ Demo (`DemoModeStore.isEnabled()`),
 *   luồng tự trả lời KHÔNG được gửi phản hồi thật lên kênh mạng xã hội.
 */
class FakeLlmClient(private val chunkDelayMillis: Long = 50) : LlmClient {

    override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
        val text = sampleTextFor(request)
        chunkTokenPattern.findAll(text).forEach { match ->
            delay(chunkDelayMillis)
            emit(ChatChunk(delta = match.value, usage = null))
        }
    }

    /**
     * Phân loại comment xác định theo từ khoá đã chuẩn hoá NFC + chữ thường và có ranh giới từ.
     *
     * Thứ tự ưu tiên đặt an toàn lên trước (`SPAM` → `NEGATIVE` → `QUESTION` → `PRAISE` → `FEEDBACK`)
     * để comment tiêu cực hoặc spam có chứa dấu `?` hay từ khen vẫn không bị nhận nhầm thành nhóm an toàn.
     * Phối hợp với #45: chế độ tự trả lời không gửi trả lời thật lên kênh khi đang bật Demo.
     */
    override suspend fun classifyComment(comment: Comment): CommentCategory {
        val normalized = normalize(comment.text)
        return when {
            spamPatterns.any { it.containsMatchIn(normalized) } -> CommentCategory.SPAM
            negativePatterns.any { it.containsMatchIn(normalized) } -> CommentCategory.NEGATIVE
            questionPatterns.any { it.containsMatchIn(normalized) } -> CommentCategory.QUESTION
            praisePatterns.any { it.containsMatchIn(normalized) } -> CommentCategory.PRAISE
            else -> CommentCategory.FEEDBACK
        }
    }

    /**
     * Gợi ý câu trả lời mẫu tự nhiên theo ngôn ngữ của comment (nếu mơ hồ thì suy theo nội dung bài gốc).
     * Phối hợp với #45: chỉ dùng để dựng bản nháp xem thử, không tự gửi lên kênh thật khi đang Demo.
     */
    override suspend fun draftReply(comment: Comment, postText: String): String {
        val language = detectNaturalLanguage(comment.text) ?: detectNaturalLanguage(postText) ?: DemoLanguage.VI
        val author = comment.authorName.trim()
        return when (language) {
            DemoLanguage.VI -> if (author.isNotEmpty()) {
                "Cảm ơn $author đã để lại bình luận! Chúng tôi đã ghi nhận ý kiến của bạn và sẽ phản hồi chi tiết sớm nhất."
            } else {
                "Cảm ơn bạn đã để lại bình luận! Chúng tôi đã ghi nhận ý kiến của bạn và sẽ phản hồi chi tiết sớm nhất."
            }

            DemoLanguage.EN -> if (author.isNotEmpty()) {
                "Thank you for your comment, $author! We appreciate you reaching out and will follow up with more details soon."
            } else {
                "Thank you for your comment! We appreciate you reaching out and will follow up with more details soon."
            }
        }
    }

    private fun sampleTextFor(request: ChatRequest): String {
        if (request.messages.any { it.images.isNotEmpty() }) return IMAGE_NOTES_SAMPLE
        val systemText = normalize(
            request.messages
                .filter { it.role == ChatRole.SYSTEM }
                .joinToString("\n") { it.content },
        )
        val language = detectLanguage(request, systemText)
        return when {
            systemText.contains("write alt text") -> when (language) {
                DemoLanguage.VI -> SAMPLE_ALT_TEXT_VI
                DemoLanguage.EN -> SAMPLE_ALT_TEXT_EN
            }

            systemText.contains("describe one image") -> SAMPLE_IMAGE_DESCRIPTION_EN
            systemText.contains("return only the outline") || systemText.contains("plan one post") -> when (language) {
                DemoLanguage.VI -> SAMPLE_OUTLINE_VI
                DemoLanguage.EN -> SAMPLE_OUTLINE_EN
            }

            systemText.contains("rewrite only the requested paragraph") -> when (detectRewriteLanguage(request, systemText)) {
                DemoLanguage.VI -> SAMPLE_REWRITTEN_PARAGRAPH_VI
                DemoLanguage.EN -> SAMPLE_REWRITTEN_PARAGRAPH_EN
            }

            else -> when (language) {
                DemoLanguage.VI -> SAMPLE_POST_VI
                DemoLanguage.EN -> SAMPLE_POST_EN
            }
        }
    }

    private fun detectLanguage(request: ChatRequest, normalizedSystem: String): DemoLanguage {
        val systemDirective = detectDirectiveLanguage(normalizedSystem)
        if (systemDirective != null) return systemDirective

        val userText = normalize(
            request.messages
                .filter { it.role == ChatRole.USER }
                .joinToString("\n") { it.content },
        )
        val contentForFallback = userText.ifBlank {
            normalize(request.messages.joinToString("\n") { it.content })
        }
        return detectNaturalLanguage(contentForFallback) ?: DemoLanguage.VI
    }

    /**
     * Suy ra ngôn ngữ cho yêu cầu viết lại đoạn (`LlmParagraphRewriter`):
     * ưu tiên chỉ thị trong tin `SYSTEM`, sau đó nhận diện từ trường `targetParagraph`
     * và `fullPostContext` trong JSON của tin `USER` để không bị ảnh hưởng bởi khung prompt tiếng Anh.
     */
    private fun detectRewriteLanguage(request: ChatRequest, normalizedSystem: String): DemoLanguage {
        val systemDirective = detectDirectiveLanguage(normalizedSystem)
        if (systemDirective != null) return systemDirective

        val rawUserText = request.messages
            .filter { it.role == ChatRole.USER }
            .joinToString("\n") { it.content }
        val targetParagraph = extractJsonStringField(rawUserText, "targetParagraph")
        if (!targetParagraph.isNullOrBlank()) {
            detectNaturalLanguage(targetParagraph)?.let { return it }
        }
        val fullPostContext = extractJsonStringField(rawUserText, "fullPostContext")
        if (!fullPostContext.isNullOrBlank()) {
            detectNaturalLanguage(fullPostContext)?.let { return it }
        }
        return detectLanguage(request, normalizedSystem)
    }

    private fun extractJsonStringField(rawText: String, fieldName: String): String? {
        val jsonStart = rawText.indexOf('{')
        val jsonEnd = rawText.lastIndexOf('}')
        if (jsonStart < 0 || jsonEnd <= jsonStart) return null
        return runCatching {
            val element = Json.parseToJsonElement(rawText.substring(jsonStart, jsonEnd + 1))
            element.jsonObject[fieldName]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }

    private fun detectDirectiveLanguage(normalizedText: String): DemoLanguage? {
        if (normalizedText.isBlank()) return null
        val lastEn = englishDirectivePatterns.mapNotNull { it.findAll(normalizedText).lastOrNull()?.range?.last }.maxOrNull()
        val lastVi = vietnameseDirectivePatterns.mapNotNull { it.findAll(normalizedText).lastOrNull()?.range?.last }.maxOrNull()
        return when {
            lastEn != null && lastVi != null -> if (lastEn > lastVi) DemoLanguage.EN else DemoLanguage.VI
            lastEn != null -> DemoLanguage.EN
            lastVi != null -> DemoLanguage.VI
            else -> null
        }
    }

    /**
     * Nhận diện ngôn ngữ tự nhiên (VI/EN) khi có dấu hiệu đủ rõ ràng; trả `null` nếu nội dung
     * quá ngắn hoặc mơ hồ (ví dụ "OK", "Hi", biểu tượng cảm xúc) để caller fallback theo ngữ cảnh khác.
     */
    private fun detectNaturalLanguage(text: String): DemoLanguage? {
        val normalized = normalize(text)
        if (normalized.isBlank()) return null
        if (vietnameseDiacriticPattern.containsMatchIn(normalized)) return DemoLanguage.VI
        if (vietnameseCommonWordPattern.containsMatchIn(normalized)) return DemoLanguage.VI
        if (englishCommonWordPattern.containsMatchIn(normalized)) return DemoLanguage.EN
        val hasMultipleLatinWords = latinWordPattern.findAll(normalized).take(2).count() >= 2
        if (hasMultipleLatinWords && englishMorphologyPattern.containsMatchIn(normalized)) return DemoLanguage.EN
        return null
    }

    private fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFC).lowercase(Locale.ROOT)

    private enum class DemoLanguage { VI, EN }

    private companion object {
        val chunkTokenPattern = Regex("""\S+\s*""")

        val vietnameseDiacriticPattern = Regex(
            """[ăâđêôơưáàảãạấầẩẫậắằẳẵặéèẻẽẹếềểễệíìỉĩịóòỏõọốồổỗộớờởỡợúùủũụứừửữựýỳỷỹỵ]""",
        )

        val vietnameseCommonWordPattern = wordBoundaryPattern(
            "xin chao",
            "cam on",
            "bai viet",
            "san pham",
            "dich vu",
            "ung ho",
            "hay qua",
            "tot qua",
            "rat hay",
            "rat tot",
            "tuyet voi",
            "cho hoi",
            "bao nhieu",
            "lam sao",
            "khi nao",
            "nhu the nao",
            "huu ich",
            "gop y",
            "tinh nang",
            "chia se",
            "binh luan",
            "cap nhat",
            "huong dan",
            "tu van",
            "khach hang",
            "chi tiet",
            "te qua",
            "qua te",
            "that vong",
            "hoan tien",
            "khong dung duoc",
            "dang bai",
            "noi dung",
            "tuong tac",
            "de hieu",
            "chuc mung",
            "duoc khong",
            "co khong",
            "on khong",
            "gia sao",
            "cam thay",
            "dep qua",
            "qua dep",
            "khong",
            "nhung",
            "nguoi",
            "duoc",
            "chua",
            "cung",
            "trong",
            "nhieu",
            "thich",
            "chung",
            "nhanh",
            "chuan",
            "tuyet",
            "ngon",
            "nhom",
            "ngay",
            "nhe",
            "nha",
            "vay",
            "sao",
            "giup",
            "biet",
            "muon",
            "phai",
            "xem",
            "thay",
            "cach",
            "vui",
            "buon",
            "dep",
        )

        val englishCommonWordPattern = wordBoundaryPattern(
            "this",
            "these",
            "those",
            "with",
            "from",
            "about",
            "your",
            "our",
            "their",
            "they",
            "them",
            "you",
            "we",
            "are",
            "was",
            "were",
            "have",
            "has",
            "had",
            "will",
            "would",
            "could",
            "should",
            "does",
            "did",
            "don't",
            "doesn't",
            "can't",
            "won't",
            "isn't",
            "aren't",
            "very",
            "more",
            "most",
            "some",
            "every",
            "also",
            "just",
            "only",
            "here",
            "there",
            "where",
            "when",
            "what",
            "which",
            "why",
            "how",
            "who",
            "and",
            "for",
            "of",
            "if",
            "into",
            "over",
            "under",
            "between",
            "without",
            "because",
            "before",
            "after",
            "while",
            "until",
            "is",
            "english",
            "thank",
            "thanks",
            "thank you",
            "please",
            "great",
            "awesome",
            "amazing",
            "excellent",
            "wonderful",
            "fantastic",
            "brilliant",
            "helpful",
            "useful",
            "practical",
            "interesting",
            "love it",
            "love this",
            "good job",
            "nice post",
            "well done",
            "looking forward",
            "agree",
            "appreciate",
            "write",
            "launch",
            "launching",
            "announcement",
            "workflow",
            "details",
            "question",
            "terrible",
            "horrible",
            "awful",
            "worst",
            "broken",
            "refund",
            "disappointed",
            "useless",
            "sorry",
            "new",
            "looks",
            "clean",
            "how to",
            "it is",
            "want to",
            "need to",
        )

        val latinWordPattern = Regex("""(?<![\p{L}\p{N}])[a-z]+(?![\p{L}\p{N}])""")

        val englishMorphologyPattern = Regex(
            """(?<![\p{L}\p{N}])[a-z]{3,}(?:tion|sion|ment|ness|able|ible|ful|less|ous|ive|ing|ally)(?![\p{L}\p{N}])""",
        )

        val englishDirectivePatterns = listOf(
            Regex("""\b(?:write(?:\s+the\s+description)?\s+in|reply\s+language\s*:|language\s*[:=])\s*(?:english|en)\b"""),
            Regex(""""language"\s*:\s*"en""""),
            Regex("""\bin\s+english\b"""),
            wordBoundaryPattern("tiếng anh", "tieng anh"),
        )

        val vietnameseDirectivePatterns = listOf(
            Regex("""\b(?:write(?:\s+the\s+description)?\s+in|reply\s+language\s*:|language\s*[:=])\s*(?:vietnamese|vi)\b"""),
            Regex(""""language"\s*:\s*"vi""""),
            Regex("""\bin\s+vietnamese\b"""),
            wordBoundaryPattern("tiếng việt", "tieng viet"),
        )

        val spamPatterns = listOf(
            Regex("""(?:https?://|www\.|bit\.ly/|tinyurl\.com/|t\.me/|zalo\.me/)"""),
            wordBoundaryPattern(
                "spam",
                "scam",
                "phishing",
                "crypto",
                "airdrop",
                "casino",
                "betting",
                "click here",
                "free money",
                "earn money",
                "make money",
                "dm me",
                "inbox me",
                "buy followers",
                "promo code",
                "lừa đảo",
                "lua dao",
                "kiếm tiền online",
                "việc nhẹ lương cao",
                "nhấn vào link",
                "bấm vào link",
                "tặng quà miễn phí",
                "nhận thưởng ngay",
                "vay tiền nhanh",
                "cá độ",
                "tuyển cộng tác viên",
                "mua follow",
                "tăng tương tác",
                "inbox nhận quà",
            ),
        )

        val negativePatterns = listOf(
            wordBoundaryPattern(
                "tệ",
                "quá tệ",
                "rất tệ",
                "tệ quá",
                "te qua",
                "qua te",
                "rat te",
                "that vong",
                "kem qua",
                "bi loi",
                "khong hai long",
                "không hay",
                "không tốt",
                "khong hay",
                "khong tot",
                "kém",
                "thất vọng",
                "bực mình",
                "khó chịu",
                "chán",
                "vô ích",
                "phí tiền",
                "hoàn tiền",
                "lỗi",
                "hỏng",
                "không dùng được",
                "không hoạt động",
                "chậm quá",
                "rác",
                "tẩy chay",
                "dịch vụ kém",
                "terrible",
                "horrible",
                "awful",
                "worst",
                "bad",
                "poor",
                "disappointed",
                "disappointing",
                "useless",
                "broken",
                "buggy",
                "refund",
                "angry",
                "frustrated",
                "hate",
                "trash",
                "garbage",
                "waste of time",
                "waste of money",
                "doesn't work",
                "does not work",
                "not working",
                "not good",
                "not great",
            ),
        )

        val questionPatterns = listOf(
            Regex("""[?？]"""),
            wordBoundaryPattern(
                "bao nhiêu",
                "khi nào",
                "ở đâu",
                "làm sao",
                "như thế nào",
                "cho hỏi",
                "tư vấn",
                "hướng dẫn",
                "có hỗ trợ",
                "giá sao",
                "mấy giờ",
                "how to",
                "how do",
                "how much",
                "how can",
                "what is",
                "what are",
                "where is",
                "where can",
                "when will",
                "when does",
                "why does",
                "can i",
                "could you",
                "is there",
                "does it",
            ),
        )

        val praisePatterns = listOf(
            wordBoundaryPattern(
                "hay quá",
                "rất hay",
                "quá hay",
                "tuyệt vời",
                "tuyet voi",
                "xuất sắc",
                "hữu ích",
                "bổ ích",
                "cảm ơn",
                "cám ơn",
                "tốt quá",
                "rất tốt",
                "đỉnh quá",
                "chất lượng",
                "thích quá",
                "ủng hộ",
                "great",
                "awesome",
                "amazing",
                "excellent",
                "wonderful",
                "fantastic",
                "helpful",
                "useful",
                "love this",
                "love it",
                "thank you",
                "thanks",
                "well done",
                "good job",
                "nice post",
                "brilliant",
            ),
        )

        /** Tạo regex khớp trọn vẹn từng từ/cụm từ theo ranh giới ký tự chữ và số Unicode. */
        private fun wordBoundaryPattern(vararg terms: String): Regex {
            val body = terms.joinToString("|") { Regex.escape(it) }
            return Regex("""(?<![\p{L}\p{N}])(?:$body)(?![\p{L}\p{N}])""")
        }

        const val SAMPLE_OUTLINE_VI =
            "- Mở đầu: Đặt câu hỏi gợi mở về cách duy trì nhịp đăng bài đều đặn mà vẫn giữ chất lượng nội dung.\n" +
                "- Ý chính 1: Chia nhỏ chủ đề lớn thành các góc nhìn thực tế, dễ áp dụng cho người đọc.\n" +
                "- Ý chính 2: Tối ưu câu mở đầu và bố cục đoạn ngắn để tăng tỷ lệ đọc hết bài.\n" +
                "- Kêu gọi hành động: Mời độc giả chia sẻ kinh nghiệm hoặc câu hỏi ngay dưới phần bình luận."

        const val SAMPLE_OUTLINE_EN =
            "- Hook: Open with a relatable question about staying consistent on social channels without sacrificing quality.\n" +
                "- Key point 1: Break one core topic into practical takeaways tailored to each audience.\n" +
                "- Key point 2: Keep paragraphs short with a clear opening line so readers stay engaged.\n" +
                "- Call to action: Invite readers to share their workflow or questions in the comments."

        const val SAMPLE_POST_VI =
            "Xây dựng lịch nội dung đều đặn không nhất thiết phải tốn hàng giờ mỗi ngày nếu bạn có quy trình rõ ràng từ ý tưởng đến bản hoàn chỉnh.\n\n" +
                "Hãy bắt đầu bằng một thông điệp cốt lõi duy nhất, sau đó điều chỉnh giọng văn và độ dài phù hợp với từng kênh. Đoạn văn ngắn, ý rõ ràng và ví dụ gần gũi sẽ giúp người đọc dễ theo dõi và tương tác nhiều hơn.\n\n" +
                "Bạn đang ưu tiên yếu tố nào nhất khi chuẩn bị bài đăng cho tuần này? Chia sẻ cùng chúng tôi ở phần bình luận nhé.\n\n" +
                "#NoiDungSo #SocialAgent"

        const val SAMPLE_POST_EN =
            "Staying consistent with your content calendar does not have to take hours every day when you follow a clear workflow from idea to final post.\n\n" +
                "Start with one focused takeaway, then adapt the tone and structure for each channel. Short paragraphs, concrete examples, and a strong opening line make your message easier to read and discuss.\n\n" +
                "Which part of your content workflow takes the most time each week? Share your thoughts in the comments below.\n\n" +
                "#ContentStrategy #SocialAgent"

        const val SAMPLE_IMAGE_DESCRIPTION_EN =
            "A clean modern workspace bathed in warm morning light, featuring a laptop, a minimalist notebook, and a ceramic coffee mug on a wooden desk. Shallow depth of field with a calm, focused editorial mood."

        const val SAMPLE_ALT_TEXT_VI =
            "Không gian làm việc sáng sủa với máy tính xách tay, sổ tay và tách cà phê đặt gọn gàng trên bàn gỗ."

        const val SAMPLE_ALT_TEXT_EN =
            "A bright wooden desk with a laptop, notebook, and coffee cup arranged neatly in natural daylight."

        const val SAMPLE_REWRITTEN_PARAGRAPH_VI =
            "Chỉ cần một thông điệp trọng tâm kết hợp với đoạn văn ngắn gọn và ví dụ thực tế, bài đăng sẽ dễ đọc hơn và khuyến khích người xem tương tác tự nhiên."

        const val SAMPLE_REWRITTEN_PARAGRAPH_EN =
            "Focus on one clear takeaway with concise sentences and a practical example so readers can scan quickly and join the conversation."

        /** Không chứa chữ nào lấy từ ảnh: chế độ Demo không gửi ảnh cho AI (#59). */
        const val IMAGE_NOTES_SAMPLE = "{\"title\": \"Ghi chú mẫu của chế độ Demo\", \"keyPoints\": [" +
            "\"Chế độ Demo không gửi ảnh cho AI nên đây là nội dung mẫu, không phải chữ trong ảnh của bạn.\", " +
            "\"Tắt chế độ Demo và cấu hình model đọc được ảnh để đọc ảnh thật.\", " +
            "\"Chỗ AI không đọc rõ sẽ được đánh dấu [không rõ].\"]}"
    }
}
