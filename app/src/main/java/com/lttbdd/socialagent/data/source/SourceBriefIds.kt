package com.lttbdd.socialagent.data.source

import java.util.UUID

/**
 * Id của brief nhập bằng URL (Issue #58) mang dấu "cần bài nguồn".
 *
 * Nội dung bài nguồn không đi qua `Bundle` điều hướng (lưu ở [SourceArticleRepository] theo `brief.id`), nên khi
 * agent chạy cần biết brief này có bắt buộc có bài nguồn hay không, kể cả sau khi tiến trình bị thu hồi rồi khôi phục.
 * `brief.id` vốn đã đi qua `Bundle`, `SavedStateHandle` và lượt chạy lại một kênh, nên dấu được đặt ngay trong id:
 * không cần đổi `TopicBrief` trong `core/` hay khoá `Bundle` của màn tiến độ.
 *
 * Id dạng `src-<uuid>` (40 ký tự) vẫn hợp lệ với khoá của [FileSourceArticleStore] (`[A-Za-z0-9_-]{1,64}`).
 * UUID thường không bao giờ bắt đầu bằng `src-` (chỉ gồm chữ số hệ 16 và dấu `-`).
 */
object SourceBriefIds {
    private const val PREFIX = "src-"

    /** Id mới cho brief có bài nguồn. */
    fun newId(): String = PREFIX + UUID.randomUUID().toString()

    /** `true` nếu brief [briefId] được tạo từ URL: agent không được chạy khi thiếu bài nguồn. */
    fun requiresSource(briefId: String): Boolean = briefId.startsWith(PREFIX)
}
