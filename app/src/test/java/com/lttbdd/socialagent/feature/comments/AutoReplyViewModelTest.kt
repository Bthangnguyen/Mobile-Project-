package com.lttbdd.socialagent.feature.comments

import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.data.comments.autoreply.ApprovedFaq
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyConfig
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplySettings
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplySettingsSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AutoReplyViewModelTest {
    private val settings = FakeSettings()
    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun defaultOffAndSelectionUsesSeparateAccountConfiguration() = runTest {
        val vm = AutoReplyViewModel(settings)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        assertFalse(vm.uiState.value.config!!.enabled)
        vm.setEnabled(true)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.config!!.enabled)
        vm.select(1)
        assertFalse(vm.uiState.value.config!!.enabled)
        assertEquals("other", vm.uiState.value.config!!.accountId)
    }

    @Test fun faqNeedsExplicitApprovalAndNonblankFields() = runTest {
        val vm = AutoReplyViewModel(settings)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.approveFaq("Question?", "Answer", false)
        assertTrue(vm.uiState.value.error)
        vm.approveFaq(" ", "Answer", true)
        assertEquals(0, settings.approvals)
        vm.approveFaq("Question?", "Answer", true)
        advanceUntilIdle()
        assertEquals(1, settings.approvals)
        assertTrue(vm.uiState.value.faqSaved)
    }

    @Test fun busyBlocksDuplicateActionAndErrorKeepsConfiguration() = runTest {
        val vm = AutoReplyViewModel(settings)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        settings.gate = CompletableDeferred()
        vm.setEnabled(true)
        runCurrent()
        assertTrue(vm.uiState.value.busy)
        vm.setEnabled(true)
        assertEquals(1, settings.saves)
        settings.error = true
        settings.gate!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.error)
        assertFalse(vm.uiState.value.config!!.enabled)
    }

    private class FakeSettings : AutoReplySettings {
        private val account = ChannelAccount(ChannelType.FACEBOOK, "123", "Page", ConnectionStatus.CONNECTED, emptySet())
        val data = MutableStateFlow(AutoReplySettingsSnapshot(accounts = listOf(account, account.copy(accountId = "other"))))
        var saves = 0
        var approvals = 0
        var error = false
        var gate: CompletableDeferred<Unit>? = null
        override fun observe() = data
        override suspend fun save(config: AutoReplyConfig) {
            saves++
            gate?.await()
            if (error) error("failure")
            data.value = data.value.copy(configs = data.value.configs.filterNot {
                it.channel == config.channel && it.accountId == config.accountId
            } + config)
        }
        override suspend fun approveFaq(config: AutoReplyConfig, question: String, answer: String) { approvals++ }
        override suspend fun deleteFaq(faq: ApprovedFaq) = Unit
    }
}
