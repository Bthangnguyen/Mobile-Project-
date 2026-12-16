package com.lttbdd.socialagent.feature.comments

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.comments.ReplyTone
import com.lttbdd.socialagent.data.comments.autoreply.ApprovedFaq
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyConfig
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyDecision
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplySettings
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplySettingsSnapshot
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class AutoReplyUiState(
    val accounts: List<ChannelAccount> = emptyList(),
    val config: AutoReplyConfig? = null,
    val faqs: List<ApprovedFaq> = emptyList(),
    val history: List<AutoReplyDecision> = emptyList(),
    val busy: Boolean = false,
    val error: Boolean = false,
    val saved: Boolean = false,
    val faqSaved: Boolean = false,
)

@HiltViewModel
class AutoReplyViewModel @Inject constructor(private val settings: AutoReplySettings) : ViewModel() {
    private data class AccountKey(val channel: ChannelType, val id: String)
    private data class ActionState(val busy: Boolean = false, val error: Boolean = false, val saved: Boolean = false, val faqSaved: Boolean = false)
    private val selected = MutableStateFlow<AccountKey?>(null)
    private val action = MutableStateFlow(ActionState())
    private val snapshot = settings.observe().catch {
        action.value = ActionState(error = true)
        emit(AutoReplySettingsSnapshot())
    }
    val uiState: StateFlow<AutoReplyUiState> = combine(snapshot, selected, action) { snapshot, selected, action ->
        val account = snapshot.accounts.firstOrNull { it.type == selected?.channel && it.accountId == selected.id }
            ?: snapshot.accounts.firstOrNull()
        val config = account?.let { account ->
            snapshot.configs.firstOrNull { it.channel == account.type && it.accountId == account.accountId }
                ?: AutoReplyConfig(account.type, account.accountId)
        }
        AutoReplyUiState(
            snapshot.accounts, config,
            snapshot.faqs.filter { it.channel == config?.channel && it.accountId == config.accountId },
            snapshot.history.filter { it.channel == config?.channel && (it.accountId == config.accountId || it.accountId.isEmpty()) },
            action.busy, action.error, action.saved, action.faqSaved,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AutoReplyUiState())

    fun select(index: Int) {
        if (action.value.busy) return
        uiState.value.accounts.getOrNull(index)?.let { selected.value = AccountKey(it.type, it.accountId) }
        clearMessage()
    }

    fun setEnabled(enabled: Boolean, expected: AutoReplyConfig? = uiState.value.config) {
        if (expected == null || expected != uiState.value.config) return
        perform { settings.save(expected.copy(enabled = enabled)) }
    }
    fun setTone(tone: ReplyTone) = save { copy(tone = tone) }
    fun setLanguage(language: String) = save { copy(language = language) }

    private fun save(change: AutoReplyConfig.() -> AutoReplyConfig) {
        val config = uiState.value.config ?: return
        perform { settings.save(config.change()) }
    }

    fun approveFaq(question: String, answer: String, approved: Boolean) {
        if (action.value.busy) return
        val config = uiState.value.config ?: return
        if (!approved || question.isBlank() || answer.isBlank()) {
            action.value = ActionState(error = true)
            return
        }
        perform(faq = true) { settings.approveFaq(config, question, answer) }
    }

    fun deleteFaq(faq: ApprovedFaq) = perform { settings.deleteFaq(faq) }
    fun clearMessage() { if (!action.value.busy) action.value = ActionState() }

    private fun perform(faq: Boolean = false, block: suspend () -> Unit) {
        val previous = action.value
        if (previous.busy || !action.compareAndSet(previous, ActionState(busy = true))) return
        viewModelScope.launch {
            try {
                block()
                action.value = ActionState(saved = true, faqSaved = faq)
            } catch (e: CancellationException) {
                action.value = ActionState()
                throw e
            } catch (_: Exception) {
                action.value = ActionState(error = true)
            }
        }
    }
}
