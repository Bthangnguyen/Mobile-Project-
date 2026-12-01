package com.lttbdd.socialagent.feature.usage

import com.lttbdd.socialagent.data.usage.BudgetGuard
import com.lttbdd.socialagent.data.usage.UsageTotals

/** Mức hiển thị của một trần (#71). */
enum class BudgetLevel { UNDER, WARNING, REACHED }

/**
 * Mức đã dùng so với trần của một kỳ, chỉ tính phần **đã biết giá** như `BudgetGuard`.
 *
 * [unknownCostCalls] > 0 thì màn hình ghi rõ trần chỉ áp dụng cho phần đã biết giá.
 */
data class BudgetStatus(
    val usedMicros: Long,
    val limitMicros: Long,
    val level: BudgetLevel,
    val unknownCostCalls: Int,
) {
    companion object {
        /** `null` khi kỳ đó không đặt trần. [extraUsedMicros] là phần chi cùng kỳ được giữ lại sau khi xóa thống kê. */
        fun of(totals: UsageTotals, limitMicros: Long?, extraUsedMicros: Long = 0L): BudgetStatus? {
            if (limitMicros == null) return null
            val used = totals.knownCostMicros + extraUsedMicros.coerceAtLeast(0L)
            val level = when {
                used >= limitMicros -> BudgetLevel.REACHED
                // So bằng phép nhân để không mất chính xác khi chia số nguyên.
                used * 100 >= limitMicros * BudgetGuard.WARNING_PERCENT -> BudgetLevel.WARNING
                else -> BudgetLevel.UNDER
            }
            return BudgetStatus(used, limitMicros, level, totals.unknownCostCalls)
        }
    }
}
