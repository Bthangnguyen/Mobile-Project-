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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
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
    private val preference = MutableFallbackPreference(enabled = true)
    private val recorder = RecordingUsage()
    private val openAiTransport = FakeSseTransport()
    private val gemini = FakeAdapter(LlmProvider.GEMINI, reply = "gemini", usage = TokenUsage(10, 2, Double.NaN))
    private val openAi = FakeAdapter(LlmProvider.OPENAI, reply = "QUESTION", usage = TokenUsage(30, 1, Double.NaN))
    private val keys = ApiKeySource { syntheticKey() }
    private val adapters = setOf<ProviderAdapter>(gemini, openAi)

    private val client = FallbackLlmClient(
        configurations = main,
        selector = CatalogFallbackProviderSelector(availability),
        router = { source -> RoutingLlmClient(source, keys, adapters, recorder) },
        preference = preference,
    )

    /** Router dùng [OpenAiClient] thật với SSE giả cho OpenAI, adapter giả cho Gemini. */
    private val clientWithRealOpenAi = FallbackLlmClient(
        configurations = main,
        selector = CatalogFallbackProviderSelector(availability),
        router = { source -> RoutingLlmClient(source, keys, setOf(gemini, OpenAiClient(openAiTransport)), recorder) },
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
        openAi.reply = """{"category":"QUESTION"}"""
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

    @Test
    fun `backup never goes back to the provider that just failed when the selection changes mid-call`() = runTest {
        gemini.failure = LlmFailure.SERVER
        // Trong lúc Gemini đang xử lý, người dùng đổi model chính sang OpenAI.
        gemini.onCall = { main.set(LlmTask.WRITE_POST, openAiModel(LlmTask.WRITE_POST)) }

        val chunks = client.streamChat(chatRequest()).toList()

        assertEquals("QUESTION", chunks.joinToString("") { it.delta })
        assertEquals("Không gọi lại Gemini vừa lỗi", 1, gemini.calls)
        assertEquals(1, openAi.calls)
        assertEquals(openAiModel(LlmTask.WRITE_POST), recorder.records.single().configuration)
    }

    @Test
    fun `OpenAI rejecting the prompt is not sent to the backup provider`() = runTest {
        main.set(LlmTask.WRITE_POST, LlmModelConfiguration(LlmProvider.OPENAI, "gpt-6-luna"))
        for (
            code in listOf(
                "invalid_prompt",
                "image_content_policy_violation",
                "bio_policy",
                "misalignment_policy_violation",
                "context_length_exceeded",
                "something_new",
            )
        ) {
            openAiTransport.frames = listOf(
                """{"type":"response.failed","response":{"error":{"code":"$code"}}}""",
            )

            try {
                clientWithRealOpenAi.streamChat(chatRequest()).toList()
                throw AssertionError("Phải báo lỗi với $code")
            } catch (error: LlmException) {
                assertTrue(code, error.failure !in FallbackLlmClient.FALLBACK_FAILURES)
            }
        }
        assertEquals("Prompt bị từ chối hoặc mã lỗi lạ không được gửi sang Gemini", 0, gemini.calls)
        assertTrue(recorder.records.isEmpty())
    }

    @Test
    fun `a provider-side OpenAI failure still switches to the backup provider`() = runTest {
        main.set(LlmTask.WRITE_POST, LlmModelConfiguration(LlmProvider.OPENAI, "gpt-6-luna"))
        openAiTransport.frames = listOf("""{"type":"response.failed","response":{"error":{"code":"server_error"}}}""")

        val chunks = clientWithRealOpenAi.streamChat(chatRequest()).toList()

        assertEquals("gemini", chunks.joinToString("") { it.delta })
        assertEquals(1, gemini.calls)
    }

    @Test
    fun `pre-stream HTTP 403 with policy violation code is blocked and never switches to backup`() = runTest {
        main.set(LlmTask.WRITE_POST, LlmModelConfiguration(LlmProvider.OPENAI, "gpt-6-luna"))
        val transport = failingHttpTransport(
            status = 403,
            body = """{"error":{"code":"misalignment_policy_violation","message":"blocked"}}""",
        )
        val routed = FallbackLlmClient(
            configurations = main,
            selector = CatalogFallbackProviderSelector(availability),
            router = { source -> RoutingLlmClient(source, keys, setOf(gemini, OpenAiClient(transport)), recorder) },
            preference = preference,
        )

        expectFailure(LlmFailure.CONTENT_BLOCKED) { routed.streamChat(chatRequest()).toList() }
        assertEquals("HTTP 403 do chặn chính sách không được gửi sang Gemini", 0, gemini.calls)
        assertTrue(recorder.records.isEmpty())
    }

    @Test
    fun `pre-stream HTTP 403 without policy code still maps to PERMISSION and switches to backup`() = runTest {
        main.set(LlmTask.WRITE_POST, LlmModelConfiguration(LlmProvider.OPENAI, "gpt-6-luna"))
        val transport = failingHttpTransport(
            status = 403,
            body = """{"error":{"code":"permission_denied","message":"forbidden"}}""",
        )
        val routed = FallbackLlmClient(
            configurations = main,
            selector = CatalogFallbackProviderSelector(availability),
            router = { source -> RoutingLlmClient(source, keys, setOf(gemini, OpenAiClient(transport)), recorder) },
            preference = preference,
        )

        val chunks = routed.streamChat(chatRequest()).toList()

        assertEquals("gemini", chunks.joinToString("") { it.delta })
        assertEquals(1, gemini.calls)
    }

    /** Transport thật (`OkHttpSseTransport`) với `EventSource.Factory` giả trả phản hồi HTTP lỗi trước khi mở stream. */
    private fun failingHttpTransport(status: Int, body: String): SseTransport {
        val factory = EventSource.Factory { request: Request, listener: EventSourceListener ->
            val source = object : EventSource {
                override fun request(): Request = request
                override fun cancel() = Unit
            }
            val response = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("Error")
                .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
            listener.onFailure(source, null, response)
            source
        }
        return OkHttpSseTransport(factory)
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
        var reply: String,
        private val usage: TokenUsage,
    ) : ProviderAdapter {
        var calls = 0
        var failure: LlmFailure? = null
        var onCall: () -> Unit = {}

        override fun streamChat(
            request: ChatRequest,
            configuration: LlmModelConfiguration,
            apiKey: String,
        ): Flow<ChatChunk> = flow {
            calls++
            onCall()
            failure?.let { throw LlmException(it) }
            emit(ChatChunk(reply))
            emit(ChatChunk("", usage))
        }
    }
}
