package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.LlmProvider
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.core.model.TokenUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #72 ↔ #74: cả router chính và router phụ cùng nhận [LlmUsageRecorder] (như `LlmModule`), nên lượt chuyển sang
 * nhà cung cấp phụ được ghi đúng provider/model thực tế đã dùng, và lượt chính lỗi không bị ghi.
 * Dựng bằng hai [RoutingLlmClient] thật và adapter giả; không gọi mạng, không dùng key thật.
 */
class FallbackUsageRecordingTest {
    private val main = InMemoryLlmConfiguration().apply {
        set(LlmTask.WRITE_POST, LlmModelConfiguration(LlmProvider.GEMINI, "gemini-2.5-flash"))
        set(LlmTask.CLASSIFY_COMMENT, LlmModelConfiguration(LlmProvider.GEMINI, "gemini-2.5-flash-lite"))
    }
    private val availability = FakeKeyAvailability(LlmProvider.GEMINI, LlmProvider.OPENAI)
    private val fallbackConfigurations = FallbackConfigurationSource(main, availability)
    private val preference = MutableFallbackPreference(enabled = true)
    private val recorder = RecordingUsage()
    private val gemini = FakeAdapter(LlmProvider.GEMINI, reply = "gemini", usage = TokenUsage(10, 2, Double.NaN))
    private val openAi = FakeAdapter(LlmProvider.OPENAI, reply = "QUESTION", usage = TokenUsage(30, 1, Double.NaN))
    private val keys = ApiKeySource { syntheticKey() }
    private val adapters = setOf<ProviderAdapter>(gemini, openAi)

    private val client = FallbackLlmClient(
        primary = RoutingLlmClient(main, keys, adapters, recorder),
        fallback = RoutingLlmClient(fallbackConfigurations, keys, adapters, recorder),
        fallbackConfigurations = fallbackConfigurations,
        preference = preference,
    )

    private val comment = Comment("c1", ChannelType.FACEBOOK, "p1", "An", "Giá bao nhiêu?", 0)

    private fun openAiModel(task: LlmTask) =
        LlmModelConfiguration(LlmProvider.OPENAI, LlmModelCatalog.firstSuggestion(LlmProvider.OPENAI, task)!!)

    @Test
    fun `a stream that switched is recorded once with the backup provider and its model`() = runTest {
        gemini.failure = LlmFailure.SERVER

        val chunks = client.streamChat(chatRequest()).toList()

        assertEquals("QUESTION", chunks.joinToString("") { it.delta })
        val record = recorder.records.single()
        assertEquals(LlmTask.WRITE_POST, record.task)
        assertEquals(openAiModel(LlmTask.WRITE_POST), record.configuration)
        assertEquals(30, record.usage.inputTokens)
        assertEquals(1, gemini.calls)
        assertEquals(1, openAi.calls)
    }

    @Test
    fun `a call that does not switch is recorded with the main provider and the backup is untouched`() = runTest {
        client.streamChat(chatRequest()).toList()

        val record = recorder.records.single()
        assertEquals(LlmModelConfiguration(LlmProvider.GEMINI, "gemini-2.5-flash"), record.configuration)
        assertEquals(10, record.usage.inputTokens)
        assertEquals(0, openAi.calls)
    }

    @Test
    fun `classifying a comment that switched is recorded under its own task with the backup model`() = runTest {
        gemini.failure = LlmFailure.RATE_LIMIT

        assertEquals(CommentCategory.QUESTION, client.classifyComment(comment))

        val record = recorder.records.single()
        assertEquals(LlmTask.CLASSIFY_COMMENT, record.task)
        assertEquals(openAiModel(LlmTask.CLASSIFY_COMMENT), record.configuration)
    }

    @Test
    fun `nothing is recorded when the main provider fails and the switch is off`() = runTest {
        preference.enabled.value = false
        gemini.failure = LlmFailure.SERVER

        expectFailure(LlmFailure.SERVER) { client.streamChat(chatRequest()).toList() }

        assertTrue(recorder.records.isEmpty())
        assertEquals(0, openAi.calls)
    }

    private data class Recorded(val task: LlmTask, val configuration: LlmModelConfiguration, val usage: TokenUsage)

    private class RecordingUsage : LlmUsageRecorder {
        val records = mutableListOf<Recorded>()

        override suspend fun record(task: LlmTask, configuration: LlmModelConfiguration, usage: TokenUsage) {
            records += Recorded(task, configuration, usage)
        }
    }

    private class MutableFallbackPreference(enabled: Boolean) : FallbackPreferenceStore {
        val enabled = MutableStateFlow(enabled)

        override fun observe(): Flow<Boolean> = enabled

        override suspend fun setEnabled(enabled: Boolean) {
            this.enabled.value = enabled
        }
    }

    /** Adapter giả: lỗi trước chunk đầu khi [failure] được đặt, ngược lại trả [reply] kèm usage cuối. */
    private class FakeAdapter(
        override val provider: LlmProvider,
        private val reply: String,
        private val usage: TokenUsage,
    ) : ProviderAdapter {
        var calls = 0
        var failure: LlmFailure? = null

        override fun streamChat(
            request: ChatRequest,
            configuration: LlmModelConfiguration,
            apiKey: String,
        ): Flow<ChatChunk> = flow {
            calls++
            failure?.let { throw LlmException(it) }
            emit(ChatChunk(reply))
            emit(ChatChunk("", usage))
        }
    }
}
