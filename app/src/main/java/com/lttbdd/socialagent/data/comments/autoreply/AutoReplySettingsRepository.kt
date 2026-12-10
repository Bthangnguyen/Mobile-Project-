package com.lttbdd.socialagent.data.comments.autoreply

import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.core.model.ConnectionStatus
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

data class AutoReplySettingsSnapshot(
    val accounts: List<ChannelAccount> = emptyList(),
    val configs: List<AutoReplyConfig> = emptyList(),
    val faqs: List<ApprovedFaq> = emptyList(),
    val history: List<AutoReplyDecision> = emptyList(),
)

interface AutoReplySettings {
    fun observe(): Flow<AutoReplySettingsSnapshot>
    suspend fun save(config: AutoReplyConfig)
    suspend fun approveFaq(config: AutoReplyConfig, question: String, answer: String)
    suspend fun deleteFaq(faq: ApprovedFaq)
}

class AutoReplySettingsRepository(
    private val store: AutoReplyStore,
    private val accounts: () -> Flow<List<ChannelAccount>>,
    private val schedule: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) : AutoReplySettings {
    override fun observe(): Flow<AutoReplySettingsSnapshot> = combine(
        accounts(), store.configs(), store.faqs(), store.history(),
    ) { accounts, configs, faqs, history ->
        AutoReplySettingsSnapshot(accounts.filter { it.status == ConnectionStatus.CONNECTED }, configs, faqs, history)
    }

    override suspend fun save(config: AutoReplyConfig) {
        require(config.language in listOf("vi", "en"))
        // Tắt phải ghi ngay, không chờ khóa account đang được GET parent LinkedIn sử dụng.
        if (config.enabled) require(accounts().first().any {
            it.type == config.channel && it.accountId == config.accountId && it.status == ConnectionStatus.CONNECTED
        })
        store.saveConfig(config, now())
        if (config.enabled) schedule()
    }

    override suspend fun approveFaq(config: AutoReplyConfig, question: String, answer: String) {
        require(question.isNotBlank() && answer.isNotBlank() && question.length <= 2_000 && answer.length <= 2_000)
        store.saveFaq(ApprovedFaq(UUID.randomUUID().toString(), config.channel, config.accountId,
            question.trim(), answer.trim(), now()), config.revision)
    }

    override suspend fun deleteFaq(faq: ApprovedFaq) = store.deleteFaq(faq)
}
