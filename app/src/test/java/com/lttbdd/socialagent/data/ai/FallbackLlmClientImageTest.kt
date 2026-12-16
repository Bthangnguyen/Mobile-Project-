package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.LlmProvider
import com.lttbdd.socialagent.core.model.LlmTask
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #141: request có ảnh chỉ chuyển sang model dự phòng đọc được ảnh; không thì giữ lỗi gốc. */
class FallbackLlmClientImageTest {
    private val primary = LlmModelConfiguration(LlmProvider.GEMINI, "gemini-2.5-flash")
    private var backup = LlmModelConfiguration(LlmProvider.OPENAI, "gpt-6-luna")
    private val backupCalls = mutableListOf<ChatRequest>()

    /** Router chính luôn lỗi phía nhà cung cấp (đủ điều kiện fallback); router phụ trả lời "backup". */
    private val client = FallbackLlmClient(
        configurations = { primary },
        selector = { _, _ -> backup },
        router = { source -> SingleRouteClient(source) },
        preference = EnabledPreference,
    )

    @Test
    fun `image request switches to a backup model that reads images`() = runTest {
        assertEquals(listOf("backup"), client.streamChat(imageRequest()).toList().map { it.delta })
        assertEquals(imageRequest(), backupCalls.single())
    }

    @Test
    fun `image request keeps the original error when the backup cannot read images`() = runTest {
        for (model in listOf("gpt-image-1", "my-custom-model")) {
            backup = LlmModelConfiguration(LlmProvider.OPENAI, model)
            expectFailure(LlmFailure.SERVER) { client.streamChat(imageRequest()).toList() }
        }

        assertTrue(backupCalls.isEmpty())
    }

    @Test
    fun `text request still switches to any backup as before`() = runTest {
        backup = LlmModelConfiguration(LlmProvider.OPENAI, "my-custom-model")

        assertEquals(listOf("backup"), client.streamChat(chatRequest()).toList().map { it.delta })
    }

    private inner class SingleRouteClient(private val source: LlmConfigurationSource) : LlmClient {
        override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
            if (source.configurationFor(request.task) == primary) throw LlmException(LlmFailure.SERVER)
            backupCalls += request
            emit(ChatChunk("backup"))
        }

        override suspend fun classifyComment(comment: Comment): CommentCategory = error("Không dùng trong test")

        override suspend fun draftReply(comment: Comment, postText: String): String = error("Không dùng trong test")
    }

    private object EnabledPreference : FallbackPreferenceStore {
        override fun observe(): Flow<Boolean> = flowOf(true)

        override suspend fun setEnabled(enabled: Boolean) = Unit
    }
}
