package com.lttbdd.socialagent.data.suggestion

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ContentLanguage
import kotlinx.serialization.Serializable

/**
 * Một mục xu hướng đọc từ nguồn RSS/Atom công khai (#61). [id] do app đặt (`t1`, `t2`…) để LLM tham chiếu.
 * Mục không có link mở được bị bỏ ngay khi đọc feed, nên gợi ý nào cũng mở được nguồn.
 */
data class TrendItem(
    val id: String,
    val title: String,
    /** Tiêu đề bài báo đầu tiên đi kèm mục xu hướng (nếu có), giúp AI hiểu xu hướng nói về gì. */
    val headline: String?,
    /** Link mở được (bài báo liên quan hoặc trang nguồn); chỉ `http`/`https`. */
    val link: String,
    val sourceName: String,
)

/**
 * Một bài hiệu quả của người dùng gửi kèm prompt (#61). [id] do app đặt (`p1`, `p2`…).
 * Bài không có link bài gốc mở được không được chọn làm nguồn.
 */
data class TopPost(
    val id: String,
    val channel: ChannelType,
    /** Id bài trên mạng xã hội; không gửi cho AI, chỉ dùng để nhận ra bài đã bị xoá khỏi máy (xem [OwnPostKey]). */
    val remotePostId: String,
    /** Nội dung bài (đã gọn khoảng trắng, cắt ngắn) để gửi AI và hiển thị làm nguồn. */
    val excerpt: String,
    /** Link bài gốc trên mạng xã hội; chỉ `http`/`https`. */
    val url: String,
    val likes: Int,
    val comments: Int,
    val shares: Int,
    val engagementRatePercent: Double?,
)

/** Một bài đã đăng, nhận diện bằng kênh và id bài trên mạng xã hội. */
data class OwnPostKey(val channel: ChannelType, val remotePostId: String)

/** Nguồn mà một gợi ý dựa vào. Link luôn là `http`/`https` (parser bỏ gợi ý có nguồn không mở được). */
@Serializable
sealed interface SuggestionSource {
    @Serializable
    data class OwnPost(
        val channel: ChannelType,
        val remotePostId: String,
        val excerpt: String,
        val url: String,
    ) : SuggestionSource {
        val key: OwnPostKey get() = OwnPostKey(channel, remotePostId)
    }

    @Serializable
    data class Trend(val title: String, val sourceName: String, val link: String) : SuggestionSource
}

@Serializable
data class TopicSuggestion(
    val topic: String,
    val reason: String,
    val source: SuggestionSource,
)

/** Nguồn bị thiếu ở một lượt gợi ý, để UI ghi rõ. */
@Serializable
enum class MissingSource { OWN_POSTS, TRENDS }

/** Một lượt gợi ý đã tạo, được lưu cục bộ để xem lại khi offline. */
@Serializable
data class TopicSuggestionSet(
    val suggestions: List<TopicSuggestion>,
    val createdAtMillis: Long,
    val language: ContentLanguage,
    val missingSources: Set<MissingSource> = emptySet(),
)

/** Lỗi khi tạo gợi ý; UI ánh xạ sang chuỗi, không hiển thị key, prompt hay phản hồi thô. */
enum class SuggestionFailure {
    /** Không có bài hiệu quả nào và cũng không tải được xu hướng: không gọi AI. */
    NO_SOURCES,

    /** Máy không có mạng khi bấm tạo/làm mới. */
    NO_NETWORK,
    AI_NOT_CONFIGURED,
    AI_MISSING_KEY,
    AI_AUTH,
    AI_BUDGET,
    AI_RATE_LIMIT,
    AI_NETWORK,
    AI_BLOCKED,
    AI_PROVIDER,

    /** AI trả về không phải JSON đúng mẫu hoặc không còn gợi ý hợp lệ nào. */
    INVALID_RESPONSE,
    UNKNOWN,
}

/** Không đính kèm exception gốc để không lộ prompt/response/key khi bị log. */
class SuggestionException(val failure: SuggestionFailure) : Exception(failure.name)
