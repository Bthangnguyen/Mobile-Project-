package com.lttbdd.socialagent.data.usage

import java.math.BigDecimal
import java.math.RoundingMode
import kotlinx.coroutines.flow.first

/** Kết quả kiểm tra trần trước một lệnh gọi LLM tốn phí. */
sealed interface BudgetCheck {
    data object Allowed : BudgetCheck

    /** Chi phí đã biết giá của [period] đã chạm hoặc vượt trần. */
    data class Exceeded(val period: UsagePeriod) : BudgetCheck
}

/**
 * Kiểm tra trần ngân sách (#71) từ thống kê của #74.
 *
 * - Chỉ so phần chi phí **đã biết giá** ([UsageTotals.knownCostMicros]). Lượt chưa rõ giá không được tính là 0 USD,
 *   nên UI nói rõ trần chỉ áp dụng cho phần đã biết giá.
 * - Ranh giới ngày/tháng do [UsageRepository.summary] tính theo múi giờ thiết bị ở mỗi lần đọc,
 *   nên sang ngày hoặc tháng mới là tự mở khóa.
 * - Kiểm tra trần ngày trước, rồi đến trần tháng.
 */
class BudgetGuard(
    private val usage: UsageRepository,
    private val store: BudgetStore,
) {
    suspend fun check(): BudgetCheck {
        val limits = store.current()
        for (period in UsagePeriod.entries) {
            val limit = limits.limitFor(period) ?: continue
            if (usage.summary(period).first().knownCostMicros >= limit) return BudgetCheck.Exceeded(period)
        }
        return BudgetCheck.Allowed
    }

    companion object {
        /** Trần lớn nhất được nhập (USD): đủ rộng cho cá nhân, tránh tràn số khi đổi sang micro-USD. */
        val MAX_LIMIT_USD: BigDecimal = BigDecimal("100000")

        /** Từ mức này trở lên thì màn hình cảnh báo sắp chạm trần. */
        const val WARNING_PERCENT = 80

        private val LIMIT_PATTERN = Regex("""\d+([.,]\d*)?|[.,]\d+""")

        /**
         * Đổi chuỗi người dùng nhập (USD) sang micro-USD.
         * Trả [BudgetInput.Unlimited] khi để trống, [BudgetInput.Invalid] khi âm, bằng 0, không phải số,
         * quá [MAX_LIMIT_USD] hoặc lẻ hơn 6 chữ số thập phân. Nhận cả dấu `,` và `.` làm dấu thập phân.
         */
        fun parseLimitUsd(input: String): BudgetInput {
            val text = input.trim()
            if (text.isEmpty()) return BudgetInput.Unlimited
            // Chỉ nhận chữ số và tối đa một dấu thập phân: chặn cả dạng `1e3`, dấu âm và dấu phân cách hàng nghìn.
            if (!LIMIT_PATTERN.matches(text)) return BudgetInput.Invalid
            val value = text.replace(',', '.').toBigDecimalOrNull() ?: return BudgetInput.Invalid
            if (value.signum() <= 0 || value > MAX_LIMIT_USD) return BudgetInput.Invalid
            val micros = try {
                value.movePointRight(6).setScale(0, RoundingMode.UNNECESSARY).longValueExact()
            } catch (_: ArithmeticException) {
                return BudgetInput.Invalid
            }
            return BudgetInput.Limit(micros)
        }

        /** Đổi micro-USD đã lưu về chuỗi số để điền lại vào ô nhập (ví dụ `1.5`), không có ký hiệu tiền tệ. */
        fun formatLimitUsd(micros: Long): String =
            BigDecimal.valueOf(micros).movePointLeft(6).stripTrailingZeros().toPlainString()
    }
}

/** Kết quả đọc một ô nhập trần. */
sealed interface BudgetInput {
    data object Unlimited : BudgetInput

    data class Limit(val micros: Long) : BudgetInput

    data object Invalid : BudgetInput
}
