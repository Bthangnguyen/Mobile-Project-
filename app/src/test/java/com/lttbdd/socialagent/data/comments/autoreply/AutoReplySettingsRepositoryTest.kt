package com.lttbdd.socialagent.data.comments.autoreply

import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ConnectionStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AutoReplySettingsRepositoryTest {
    private val store = MemoryAutoReplyStore()
    private val accounts = MutableStateFlow(listOf(ChannelAccount(ChannelType.FACEBOOK, "123", "Page", ConnectionStatus.CONNECTED, emptySet())))
    private var scheduled = 0
    private val repository = AutoReplySettingsRepository(store, { accounts }, { scheduled++ }) { 400 }

    @Test fun delayedFaqApprovalCannotRestoreDataAfterDisconnect() = runTest {
        store.clearAccount(sampleConfig.channel, sampleConfig.accountId, "disconnect")
        assertTrue(runCatching { repository.approveFaq(sampleConfig, "Question?", "Answer") }.isFailure)
        assertTrue(store.approved.value.isEmpty())
    }

    @Test fun enablingSavesAndSchedulesButDisablingDoesNotNeedAccountLock() = runTest {
        repository.save(sampleConfig)
        assertEquals(1, scheduled)
        val immediateDisable = AutoReplySettingsRepository(store, { flow { error("Must not read accounts while disabling") } }, {}) { 500 }
        immediateDisable.save(store.settings.value.single().copy(enabled = false))
        assertFalse(store.settings.value.single().enabled)
        assertEquals(1, scheduled)
    }

    @Test fun wrongAccountAndUnsupportedLanguageCannotBeEnabled() = runTest {
        assertTrue(runCatching { repository.save(sampleConfig.copy(accountId = "other")) }.isFailure)
        assertTrue(runCatching { repository.save(sampleConfig.copy(language = "unknown")) }.isFailure)
        assertEquals(0, scheduled)
    }

    @Test fun approvalStoresPerAccountAnswerAndChangingFaqInvalidatesOldConfig() = runTest {
        repository.approveFaq(sampleConfig, "  Opening time? ", " 9 am ")
        val faq = store.approved.value.single()
        assertEquals("123", faq.accountId)
        assertEquals("Opening time?", faq.question)
        assertEquals("9 am", faq.answer)
        assertTrue(store.settings.value.single().revision > sampleConfig.revision)
        repository.deleteFaq(faq)
        assertTrue(store.approved.value.isEmpty())
        assertTrue(runCatching { repository.approveFaq(sampleConfig, " ", "answer") }.isFailure)
    }

    @Test fun staleSettingsCannotReenableAfterUserDisabled() = runTest {
        repository.save(sampleConfig.copy(enabled = false))
        assertTrue(runCatching { repository.save(sampleConfig) }.isFailure)
        assertFalse(store.settings.value.single().enabled)
    }
}
