package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.LlmTask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** Chọn nhà cung cấp phụ cho một lượt gọi, dựa trên cấu hình mà lượt chính **thực sự** đã dùng (#72). */
fun interface FallbackProviderSelector {
    /** `null` khi không có nhà cung cấp phụ phù hợp. */
    suspend fun backupFor(task: LlmTask, primary: LlmModelConfiguration): LlmModelConfiguration?
}

/**
 * Nhà cung cấp phụ: provider được hỗ trợ KHÁC provider của lượt chính, đã có key, dùng model gợi ý đầu tiên
 * của provider đó cho loại việc.
 */
class CatalogFallbackProviderSelector(
    private val keys: ProviderKeyAvailability,
) : FallbackProviderSelector {

    override suspend fun backupFor(task: LlmTask, primary: LlmModelConfiguration): LlmModelConfiguration? {
        for (provider in LlmModelCatalog.supportedProviders) {
            if (provider == primary.provider || !keys.isConfigured(provider)) continue
            val model = LlmModelCatalog.firstSuggestion(provider, task) ?: continue
            return LlmModelConfiguration(provider, model)
        }
        return null
    }
}

/**
 * Tự chuyển sang nhà cung cấp phụ khi nhà cung cấp chính lỗi (F8 [N], #72). Chỉ chạy khi người dùng bật.
 *
 * - Mỗi lượt gọi đọc cấu hình chính **một lần** ([configurations]) rồi dùng đúng cấu hình đó cho router chính;
 *   nhà cung cấp phụ được chọn theo cấu hình này. Người dùng đổi lựa chọn trong lúc lượt chính đang chạy thì
 *   lượt phụ vẫn không gọi lại nhà cung cấp vừa lỗi, và router phụ không đọc lại cấu hình.
 * - [router] dựng router cho một nguồn cấu hình cố định (trong DI là `RoutingLlmClient` với key, adapter, usage).
 * - Chỉ chuyển với lỗi phía nhà cung cấp ([FALLBACK_FAILURES]); lỗi do request/cấu hình, nội dung bị chặn,
 *   mất mạng trên thiết bị hay người dùng hủy đều giữ nguyên.
 * - Stream chỉ chuyển khi CHƯA nhận chunk nào, để không ghép nội dung của hai nhà cung cấp.
 * - Mỗi lệnh gọi chuyển tối đa một lần; nhà cung cấp phụ lỗi thì báo lỗi của nhà cung cấp phụ.
 * - Không áp dụng cho sinh ảnh. Không log key, prompt hay nội dung.
 * - Request có ảnh (#141) chỉ chuyển khi model phụ đọc được ảnh.
 */
class FallbackLlmClient(
    private val configurations: LlmConfigurationSource,
    private val selector: FallbackProviderSelector,
    private val router: (LlmConfigurationSource) -> LlmClient,
    private val preference: FallbackPreferenceStore,
) : LlmClient {

    override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
        val primary = snapshot(request.task)
        var emitted = false
        try {
            router(fixed(primary)).streamChat(request).collect { chunk ->
                emitted = true
                emit(chunk)
            }
        } catch (error: LlmException) {
            if (emitted) throw error
            val backup = backupFor(request.task, primary, error)
                ?.takeIf { !request.hasImages() || readsImages(it) }
                ?: throw error
            emitAll(router(fixed(backup)).streamChat(request))
        }
    }

    /**
     * #141: request có ảnh chỉ chuyển sang model dự phòng mà danh mục khẳng định đọc được ảnh; không thì giữ lỗi
     * gốc, để người dùng thấy lỗi thật của nhà cung cấp chính thay vì lỗi "model không đọc được ảnh" của model phụ.
     */
    private fun readsImages(configuration: LlmModelConfiguration): Boolean =
        LlmModelCatalog.imageInputSupport(configuration.provider, configuration.model) == ImageInputSupport.SUPPORTED

    override suspend fun classifyComment(comment: Comment): CommentCategory =
        withFallback(LlmTask.CLASSIFY_COMMENT) { it.classifyComment(comment) }

    override suspend fun draftReply(comment: Comment, postText: String): String =
        withFallback(LlmTask.WRITE_POST) { it.draftReply(comment, postText) }

    private suspend fun <T> withFallback(task: LlmTask, call: suspend (LlmClient) -> T): T {
        val primary = snapshot(task)
        return try {
            call(router(fixed(primary)))
        } catch (error: LlmException) {
            val backup = backupFor(task, primary, error) ?: throw error
            call(router(fixed(backup)))
        }
    }

    /** Lỗi đọc cấu hình được router chính báo thành `MISSING_CONFIGURATION` như khi không có fallback. */
    private suspend fun snapshot(task: LlmTask): LlmModelConfiguration? = try {
        configurations.configurationFor(task)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** Cấu hình phụ khi lỗi đủ điều kiện chuyển; `null` thì giữ nguyên lỗi của lượt chính. */
    private suspend fun backupFor(
        task: LlmTask,
        primary: LlmModelConfiguration?,
        error: LlmException,
    ): LlmModelConfiguration? {
        if (primary == null || task == LlmTask.GENERATE_IMAGE || error.failure !in FALLBACK_FAILURES) return null
        if (!preference.isEnabled()) return null
        return selector.backupFor(task, primary)
    }

    private fun fixed(configuration: LlmModelConfiguration?) = LlmConfigurationSource { configuration }

    companion object {
        /**
         * Lỗi đã xác định rõ thuộc phía nhà cung cấp chính (khớp AC #72): nhà cung cấp khác có thể vẫn trả lời được.
         * Lỗi lạ/chưa phân loại ([LlmFailure.UNCLASSIFIED]) không nằm trong danh sách này để tránh gửi lại prompt bị chặn.
         */
        val FALLBACK_FAILURES: Set<LlmFailure> = setOf(
            LlmFailure.SERVER,
            LlmFailure.RATE_LIMIT,
            LlmFailure.TIMEOUT,
            LlmFailure.AUTHENTICATION,
            LlmFailure.PERMISSION,
            LlmFailure.PROVIDER,
        )
    }
}
