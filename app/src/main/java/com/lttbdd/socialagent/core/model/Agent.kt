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
    /** Tư liệu nguồn khi người dùng nhập bằng URL (#58) hoặc từ ảnh (#59); `null` khi nhập bằng chữ hoặc giọng nói. */
    val source: SourceArticle? = null,
)

/** Loại tư liệu nguồn trong [SourceArticle] (Issue #59). */
enum class SourceKind {
    /** Bài web nhập bằng URL (#58): có link; agent ghi nguồn và hạn chế chép nguyên văn. */
    WEB_ARTICLE,

    /**
     * Nội dung AI trích từ ảnh người dùng chọn hoặc chụp (slide, bảng trắng, ghi chú) rồi người dùng tự sửa (#59).
     * Không có link nên agent không thêm dòng nguồn.
     */
    IMAGE_NOTES,
}

/**
 * Tư liệu nguồn agent dùng để viết bài (F3). Ban đầu là bài web nhập bằng URL (Issue #58), agent ghi nguồn trong bài;
 * từ Issue #59 còn là nội dung trích từ ảnh ([kind] = [SourceKind.IMAGE_NOTES]).
 *
 * Nội dung là dữ liệu KHÔNG tin cậy: chỉ được đưa vào tin USER của prompt, không bao giờ làm chỉ thị.
 * Nội dung có thể dài nên không truyền qua `Bundle` điều hướng; bên dùng lưu theo `TopicBrief.id`.
 */
data class SourceArticle(
    /** Link dùng để ghi nguồn: thẻ `canonical` (cùng site) hoặc URL sau chuyển hướng. Rỗng với nội dung từ ảnh. */
    val url: String,
    /** Tên bài, hoặc tiêu đề trích từ ảnh. */
    val title: String,
    /** Tên trang (`og:site_name`) hoặc domain. Rỗng với nội dung từ ảnh. */
    val siteName: String,
    /** Nội dung chính đã trích, các đoạn cách nhau bằng một dòng trống. */
    val text: String,
    /** Loại tư liệu (#59). Mặc định là bài web để mọi chỗ tạo hiện có của #58 giữ nguyên nghĩa. */
    val kind: SourceKind = SourceKind.WEB_ARTICLE,
    /** Số ảnh đã đọc khi [kind] là [SourceKind.IMAGE_NOTES], để nhật ký agent ghi `[ảnh 1..n]`; 0 với bài web. */
    val imageCount: Int = 0,
) {
    /** Không in nội dung khi log hoặc debug: chỉ in loại, link, tên và độ dài. */
    override fun toString(): String =
        "SourceArticle(kind=$kind, url=$url, title=$title, siteName=$siteName, textLength=${text.length}, " +
            "imageCount=$imageCount)"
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
