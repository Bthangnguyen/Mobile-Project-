package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostMetrics
import java.math.BigDecimal
import java.math.RoundingMode

enum class MetricsFailure { NETWORK, RATE_LIMIT, TEMPORARILY_BLOCKED, AUTH, PERMISSION, NOT_FOUND, INVALID_RESPONSE, ACCOUNT, STORAGE, UNSUPPORTED }

/** Chỉ mang mã an toàn; không đưa response/token vào message hoặc cause. */
class MetricsException(val failure: MetricsFailure) : Exception(failure.name)

enum class InteractionKind { REACTIONS, LIKES }
enum class MetricsScope { LIFETIME, ORGANIC_ROLLING_YEAR }

/** Dữ liệu chi tiết riêng #46. Không thay hợp đồng PostMetrics/Room của #47 và #48. */
data class PostMetricReading(
    val channel: ChannelType,
    val remotePostId: String,
    val interactions: Long?,
    val comments: Long?,
    val shares: Long?,
    val impressions: Long?,
    val capturedAtMillis: Long,
    val interactionKind: InteractionKind = InteractionKind.REACTIONS,
    val scope: MetricsScope = MetricsScope.LIFETIME,
) {
    /** Số like organic có điều chỉnh âm: giữ nguyên để hiển thị, không tính tỉ lệ chuẩn của app. */
    val hasOrganicLikeAdjustment: Boolean
        get() = channel == ChannelType.LINKEDIN && interactionKind == InteractionKind.LIKES &&
            scope == MetricsScope.ORGANIC_ROLLING_YEAR && interactions != null && interactions < 0

    /**
     * Tỉ lệ chuẩn hóa của app: (reactions hoặc likes + comments + shares) / impressions × 100.
     * Không gồm clicks; không phải trường engagement do LinkedIn cung cấp.
     * Thiếu counter, có điều chỉnh âm hoặc impressions không dương thì không tính.
     */
    val engagementPercent: BigDecimal?
        get() {
            val counts = listOf(interactions, comments, shares)
            if (counts.any { it == null || it < 0 } || impressions == null || impressions <= 0) return null
            return counts.fold(BigDecimal.ZERO) { sum, count -> sum + BigDecimal.valueOf(count!!) }
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(impressions), 2, RoundingMode.HALF_UP)
        }

    /** Chỉ trả snapshot mà consumer cũ có thể đọc an toàn, kể cả getter cộng Int trong core. */
    fun toCompatibleSnapshot(): PostMetrics? {
        val counts = listOf(interactions, comments, shares)
        if (counts.any { it == null || it !in 0..Int.MAX_VALUE.toLong() }) return null
        if (impressions != null && impressions !in 0..Int.MAX_VALUE.toLong()) return null
        if (counts.sumOf { it!! } > Int.MAX_VALUE) return null
        // Room hiện không lưu scope/nhãn: không trộn organic rolling-year hoặc likes với snapshot reactions.
        if (scope != MetricsScope.LIFETIME || interactionKind != InteractionKind.REACTIONS) return null
        return PostMetrics(channel, remotePostId, interactions!!.toInt(), comments!!.toInt(), shares!!.toInt(),
            impressions?.toInt(), capturedAtMillis)
    }

    companion object {
        fun fromSnapshot(value: PostMetrics) = PostMetricReading(
            value.channel, value.remotePostId, value.likes.toLong(), value.comments.toLong(), value.shares.toLong(),
            value.impressions?.toLong(), value.capturedAtMillis,
        )
    }
}

/**
 * fetchMetrics không thể trả dữ liệu thiếu qua model cũ. #46 có thể xem phần dữ liệu hợp lệ;
 * worker #47 xử lý như lỗi của bài hiện tại, không lưu 0/sentinel và không kết luận cả kênh unsupported.
 */
class IncompletePostMetrics(val reading: PostMetricReading) : Exception("metrics_incomplete")
