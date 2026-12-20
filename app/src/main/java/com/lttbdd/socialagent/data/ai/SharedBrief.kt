package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.SourceArticle
import com.lttbdd.socialagent.core.model.SourceKind
import com.lttbdd.socialagent.core.model.TopicBrief

private val whitespace = Regex("\\s+")

/** Tiêu đề bài nguồn trong brief chung tối đa bấy nhiêu ký tự, để dòng `Source` luôn ngắn. */
private const val SOURCE_TITLE_MAX_CHARS = 150

/**
 * Brief chung cho mọi sub-agent. Xác định (không gọi LLM) nên không tốn token và test được.
 * Nội dung người dùng chỉ là dữ liệu; sub-agent phải đưa vào prompt như dữ liệu, không như chỉ thị.
 *
 * Khi nhập bằng URL (#58), brief có thêm dòng `Source` gồm tên bài và link để nhật ký agent (F2) ghi lại URL nguồn.
 * Dòng này đứng ĐẦU brief và tiêu đề bị cắt ở [SOURCE_TITLE_MAX_CHARS] ký tự: nhật ký chỉ giữ một số ký tự đầu của
 * brief ([AgentLogSanitizer.sanitizeRunLog]), nên topic hay các trường khác dài đến đâu cũng không cắt mất URL nguồn.
 * Nội dung bài nguồn KHÔNG nằm ở đây: sub-agent đưa riêng vào tin USER, còn nhật ký không lưu nội dung trang.
 * Khi nhập từ ảnh (#59), dòng `Source` chỉ là nhãn `[ảnh 1..n]`: không có tên file, nội dung trích hay dữ liệu ảnh.
 */
internal fun buildSharedBriefSummary(brief: TopicBrief): String = listOfNotNull(
    brief.source?.let { source -> "Source" to sourceLabel(source) },
    "Topic" to brief.topic,
    "Goal" to brief.goal,
    "Audience" to brief.audience,
    "Tone" to brief.tone,
    "Language" to brief.language.name,
    "Channels" to brief.channels.sortedBy { it.ordinal }.joinToString(", ") { it.name },
).joinToString("\n") { (label, value) -> "$label: ${value.replace(whitespace, " ").trim()}" }

private fun sourceLabel(source: SourceArticle): String = when (source.kind) {
    SourceKind.WEB_ARTICLE -> {
        val title = source.title.replace(whitespace, " ").trim().let { title ->
            if (title.length > SOURCE_TITLE_MAX_CHARS) title.take(SOURCE_TITLE_MAX_CHARS - 1).trimEnd() + "…" else title
        }
        "$title (${source.url})"
    }

    SourceKind.IMAGE_NOTES -> SourceCitation.imageLabel(source.imageCount)
}
