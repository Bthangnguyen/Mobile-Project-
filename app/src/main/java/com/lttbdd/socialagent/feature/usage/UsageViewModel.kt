package com.lttbdd.socialagent.feature.usage

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.data.ai.LlmPricing
import com.lttbdd.socialagent.data.usage.BudgetGuard
import com.lttbdd.socialagent.data.usage.BudgetInput
import com.lttbdd.socialagent.data.usage.BudgetLimits
import com.lttbdd.socialagent.data.usage.BudgetStore
import com.lttbdd.socialagent.data.usage.UsageDashboard
import com.lttbdd.socialagent.data.usage.UsageRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Xem lịch sử theo từng ngày trong tháng này hay theo từng tháng. */
enum class UsageHistoryMode { DAY, MONTH }

enum class UsageMessage { CLEARED, CLEAR_FAILED, BUDGET_SAVED, BUDGET_SAVE_FAILED }

data class UsageUiState(
    /** Ngày đối chiếu bảng giá (ISO `yyyy-MM-dd`), hiển thị cạnh chi phí ước tính. */
    val pricingVersion: String = LlmPricing.VERSION,
    val loading: Boolean = true,
    val loadFailed: Boolean = false,
    val dashboard: UsageDashboard? = null,
    val mode: UsageHistoryMode = UsageHistoryMode.DAY,
    val clearing: Boolean = false,
    /** Trần đã lưu (#71); `null` khi chưa đọc xong. */
    val budget: BudgetLimits? = null,
    val savingBudget: Boolean = false,
    /** Ô trần ngày / tháng có giá trị không hợp lệ ở lần lưu gần nhất. */
    val dailyInputInvalid: Boolean = false,
    val monthlyInputInvalid: Boolean = false,
    /** Thông báo hiện một lần; Fragment gọi [UsageViewModel.onMessageShown] ngay sau khi hiện. */
    val message: UsageMessage? = null,
) {
    /** Mức dùng hôm nay so với trần ngày; `null` khi không đặt trần hoặc chưa có thống kê. */
    val todayBudget: BudgetStatus?
        get() = dashboard?.let { BudgetStatus.of(it.today, budget?.dailyMicros) }

    /** Mức dùng tháng này so với trần tháng; `null` khi không đặt trần hoặc chưa có thống kê. */
    val monthBudget: BudgetStatus?
        get() = dashboard?.let { BudgetStatus.of(it.thisMonth, budget?.monthlyMicros) }
}

/**
 * Màn "Token & chi phí" (F8, #74): đọc thống kê, cho xóa, và đặt trần ngân sách ngày/tháng (#71).
 * Việc chặn lệnh gọi khi chạm trần nằm ở `BudgetLlmClient`, màn này chỉ lưu trần và hiển thị mức dùng.
 */
@HiltViewModel
class UsageViewModel @Inject constructor(
    private val repository: UsageRepository,
    private val budgetStore: BudgetStore,
) : ViewModel() {
    private val _uiState = MutableStateFlow(UsageUiState())
    val uiState: StateFlow<UsageUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            budgetStore.observe()
                // Store đã tự coi lỗi đọc tệp là không giới hạn; lỗi khác thì giữ trạng thái không giới hạn trên màn.
                .catch { emit(BudgetLimits()) }
                .collect { limits -> _uiState.update { it.copy(budget = limits) } }
        }
    }

    /**
     * Gọi mỗi lần màn hình hiện lại. Collect lại từ đầu để "hôm nay"/"tháng này" được tính lại
     * nếu đã qua nửa đêm; dữ liệu cũ vẫn hiển thị trong lúc chờ.
     */
    fun refresh() {
        loadJob?.cancel()
        _uiState.update { it.copy(loading = it.dashboard == null, loadFailed = false) }
        loadJob = viewModelScope.launch {
            repository.dashboard()
                .catch { _uiState.update { it.copy(loading = false, loadFailed = true) } }
                .collect { dashboard ->
                    _uiState.update { it.copy(loading = false, loadFailed = false, dashboard = dashboard) }
                }
        }
    }

    fun onModeSelected(mode: UsageHistoryMode) {
        _uiState.update { it.copy(mode = mode) }
    }

    /** Xóa toàn bộ thống kê; Fragment đã hỏi xác nhận trước khi gọi. */
    fun clear() {
        if (_uiState.value.clearing) return
        _uiState.update { it.copy(clearing = true, message = null) }
        viewModelScope.launch {
            val message = try {
                repository.clear()
                UsageMessage.CLEARED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                UsageMessage.CLEAR_FAILED
            }
            _uiState.update { it.copy(clearing = false, message = message) }
        }
    }

    /**
     * Lưu trần ngày và tháng (USD) người dùng nhập. Ô trống là không giới hạn.
     * Có ô không hợp lệ thì không lưu gì và đánh dấu ô đó.
     */
    fun saveBudget(dailyText: String, monthlyText: String) {
        if (_uiState.value.savingBudget) return
        val daily = BudgetGuard.parseLimitUsd(dailyText)
        val monthly = BudgetGuard.parseLimitUsd(monthlyText)
        val dailyInvalid = daily is BudgetInput.Invalid
        val monthlyInvalid = monthly is BudgetInput.Invalid
        _uiState.update { it.copy(dailyInputInvalid = dailyInvalid, monthlyInputInvalid = monthlyInvalid) }
        if (dailyInvalid || monthlyInvalid) return

        val limits = BudgetLimits(dailyMicros = daily.microsOrNull(), monthlyMicros = monthly.microsOrNull())
        _uiState.update { it.copy(savingBudget = true, message = null) }
        viewModelScope.launch {
            val message = try {
                budgetStore.save(limits)
                UsageMessage.BUDGET_SAVED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                UsageMessage.BUDGET_SAVE_FAILED
            }
            _uiState.update { it.copy(savingBudget = false, message = message) }
        }
    }

    /** Thông báo đã hiện: bỏ khỏi state để xoay màn hình hay quay lại màn không hiện lại lần nữa. */
    fun onMessageShown() {
        _uiState.update { it.copy(message = null) }
    }

    private fun BudgetInput.microsOrNull(): Long? = (this as? BudgetInput.Limit)?.micros
}
