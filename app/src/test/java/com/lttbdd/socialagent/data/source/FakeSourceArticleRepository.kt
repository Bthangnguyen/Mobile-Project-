package com.lttbdd.socialagent.data.source

import com.lttbdd.socialagent.core.model.SourceArticle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * Repository bài nguồn giả cho test (#58): không gọi mạng. Mỗi lần [read] trả kết quả do test điều khiển:
 * đặt [nextArticle]/[nextError] để trả ngay, hoặc [gate] để treo tới khi test hoàn tất (kiểm tra Loading/Huỷ).
 */
class FakeSourceArticleRepository(
    var nextArticle: SourceArticle? = null,
    var nextError: Exception? = null,
) : SourceArticleRepository {

    val readUrls = mutableListOf<String>()
    val saved = linkedMapOf<String, SourceArticle>()

    /** Khác null thì [read] chờ deferred này; test gọi `complete`/`completeExceptionally` để trả kết quả. */
    var gate: CompletableDeferred<SourceArticle>? = null

    /** Khác null thì [find] ném lỗi này (mô phỏng đọc tệp bài nguồn lỗi). */
    var findError: Exception? = null

    /** Các khoá đã được [find] tra. */
    val foundKeys = mutableListOf<String>()

    /** Số lượt [read] bị huỷ giữa chừng. */
    var cancelledReads = 0
        private set

    override suspend fun read(url: String): SourceArticle {
        readUrls += url
        gate?.let { deferred ->
            try {
                return deferred.await()
            } catch (cancelled: CancellationException) {
                cancelledReads++
                throw cancelled
            }
        }
        nextError?.let { throw it }
        return nextArticle ?: error("Test chưa đặt nextArticle")
    }

    override suspend fun save(key: String, article: SourceArticle) {
        saved[key] = article
    }

    override suspend fun find(key: String): SourceArticle? {
        foundKeys += key
        findError?.let { throw it }
        return saved[key]
    }
}

/** Bài nguồn mẫu đủ dài (> 200 ký tự), không chứa dữ liệu thật. */
fun sampleSourceArticle(
    url: String = "https://example.com/bai-viet",
    title: String = "Năm bài học khi xây AI agent",
    siteName: String = "Example Blog",
    text: String = "AI agent cần mục tiêu rõ ràng và công cụ phù hợp để làm việc hiệu quả trong thực tế.\n\n" +
        "Nhóm tác giả thử nghiệm ba tháng với nhiều quy trình khác nhau và ghi lại kết quả chi tiết.\n\n" +
        "Kết luận là con người vẫn phải duyệt bài trước khi đăng để giữ chất lượng và an toàn nội dung.",
) = SourceArticle(url = url, title = title, siteName = siteName, text = text)
