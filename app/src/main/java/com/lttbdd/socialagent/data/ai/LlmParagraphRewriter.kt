package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ChatMessage
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.ChatRole
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.core.model.RewriteInstruction

/**
 * Viết lại một đoạn văn cụ thể trong bản nháp thông qua [LlmClient] (F4, Issue #35).
 *
 * - Sử dụng [LlmTask.WRITE_POST] để tuân theo model người dùng đã cấu hình (F8) và chế độ Demo (#73).
 * - Gỡ bỏ phần vỏ thừa (code fence, câu dẫn) bằng [LlmOutputCleaner].
 * - Không bắt `CancellationException` để huỷ request LLM khi người dùng huỷ hoặc rời màn hình.
 */
internal class LlmParagraphRewriter(
    private val llm: LlmClient,
) {

    suspend fun rewrite(
        draft: Draft,
        paragraph: String,
        instruction: RewriteInstruction,
    ): String {
        val target = paragraph.trim()
        if (target.isEmpty()) {
            throw LlmException(LlmFailure.EMPTY_RESPONSE)
        }

        val request = ChatRequest(
            task = LlmTask.WRITE_POST,
            messages = listOf(
                ChatMessage(
                    role = ChatRole.SYSTEM,
                    content = buildSystemPrompt(draft.channel),
                ),
                ChatMessage(
                    role = ChatRole.USER,
                    content = buildUserPrompt(draft, target, instruction),
                ),
            ),
        )

        val raw = StringBuilder()
        llm.streamChat(request).collect { chunk ->
            if (chunk.delta.isNotEmpty()) {
                raw.append(chunk.delta)
            }
        }

        val cleaned = LlmOutputCleaner.clean(raw.toString()).trim()
        if (cleaned.isEmpty()) {
            throw LlmException(LlmFailure.EMPTY_RESPONSE)
        }
        return cleaned
    }

    private fun buildSystemPrompt(channel: ChannelType): String = buildString {
        append("You are an expert social media editor for ")
        append(channel.displayName())
        append(". Rewrite ONLY the requested paragraph while keeping the same language, ")
        append("factual accuracy, and continuity with the surrounding post. ")
        append("Return ONLY the rewritten paragraph text with no preamble, no quotes, and no markdown code fences.")
    }

    private fun buildUserPrompt(
        draft: Draft,
        paragraph: String,
        instruction: RewriteInstruction,
    ): String = buildString {
        appendLine("Channel: ${draft.channel.displayName()} (max ${draft.channel.maxChars} chars for the full post)")
        appendLine("Instruction: ${instruction.promptDirective()}")
        appendLine()
        appendLine("Full post context:")
        appendLine(draft.text.trim())
        appendLine()
        appendLine("Target paragraph to rewrite:")
        appendLine(paragraph)
        appendLine()
        append("Output only the rewritten paragraph:")
    }

    private fun ChannelType.displayName(): String = when (this) {
        ChannelType.FACEBOOK -> "Facebook Page"
        ChannelType.LINKEDIN -> "LinkedIn"
    }

    private fun RewriteInstruction.promptDirective(): String = when (this) {
        RewriteInstruction.SHORTER -> "Make this paragraph shorter and more concise while keeping its core meaning."
        RewriteInstruction.LONGER -> "Expand this paragraph with helpful detail or a concrete example while staying relevant."
        RewriteInstruction.MORE_FORMAL -> "Make the tone more formal, polished, and professional."
        RewriteInstruction.MORE_CASUAL -> "Make the tone more casual, approachable, and conversational."
        RewriteInstruction.NEW_HOOK -> "Rewrite with a fresh, engaging opening hook that immediately grabs reader attention."
    }
}
