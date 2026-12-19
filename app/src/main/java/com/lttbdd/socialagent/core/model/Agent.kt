package com.lttbdd.socialagent.core.model

enum class ContentLanguage { VI, EN }

/** Topic + brief người dùng nhập ở F3. */
data class TopicBrief(
    val id: String,
    val topic: String,
    val goal: String,
    val audience: String,
    val tone: String,
    val language: ContentLanguage,
    val channels: Set<ChannelType>,
    /** Bài nguồn khi người dùng nhập bằng URL (#58); `null` khi nhập topic bằng chữ hoặc giọng nói. */
    val source: SourceArticle? = null,
)

/**
 * Bài viết nguồn người dùng nhập bằng URL (F3, Issue #58). Agent dùng làm tư liệu và ghi nguồn trong bài.
 *
 * Nội dung trang là dữ liệu KHÔNG tin cậy: chỉ được đưa vào tin USER của prompt, không bao giờ làm chỉ thị.
 * Bài có thể dài nên không truyền qua `Bundle` điều hướng; bên dùng lưu theo `TopicBrief.id`.
 */
data class SourceArticle(
    /** Link dùng để ghi nguồn: thẻ `canonical` (cùng site) hoặc URL sau chuyển hướng. */
    val url: String,
    /** Tên bài. */
    val title: String,
    /** Tên trang (`og:site_name`) hoặc domain. */
    val siteName: String,
    /** Nội dung chính đã trích, các đoạn cách nhau bằng một dòng trống. */
    val text: String,
) {
    /** Không in nội dung trang khi log hoặc debug: chỉ in link, tên và độ dài. */
    override fun toString(): String =
        "SourceArticle(url=$url, title=$title, siteName=$siteName, textLength=${text.length})"
}

/** Các bước của một sub-agent (F2), theo đúng thứ tự trong đề. */
enum class AgentStep { OUTLINE, DRAFT, SELF_REVIEW, IMAGE_PROMPT, IMAGE, PACKAGE }

/** Sự kiện agent phát ra để UI hiển thị tiến độ và stream nội dung. */
sealed interface AgentEvent {
    /** Orchestrator đã lập xong brief chung. */
    data class BriefReady(val summary: String) : AgentEvent

    data class StepStarted(val channel: ChannelType, val step: AgentStep) : AgentEvent

    /** Một đoạn chữ vừa được sinh ra (stream). */
    data class TextDelta(val channel: ChannelType, val step: AgentStep, val delta: String) : AgentEvent

    data class StepFinished(val channel: ChannelType, val step: AgentStep, val usage: TokenUsage) : AgentEvent

    /** Kênh đã hoàn tất. [historyWriteFailed] báo bản nháp đã lưu nhưng thiếu phiên bản lịch sử. */
    data class ChannelDone(val draft: Draft, val historyWriteFailed: Boolean = false) : AgentEvent

    /** Sub-agent của kênh này lỗi. Các kênh khác vẫn chạy tiếp. */
    data class ChannelFailed(val channel: ChannelType, val step: AgentStep, val reason: String) : AgentEvent
}

/** Kiểu viết lại một đoạn ở F4. */
enum class RewriteInstruction { SHORTER, LONGER, MORE_FORMAL, MORE_CASUAL, NEW_HOOK }
