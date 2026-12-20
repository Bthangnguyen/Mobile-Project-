package com.lttbdd.socialagent.data.imageinput

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChatImage
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.data.ai.ImageInputSupport
import com.lttbdd.socialagent.data.ai.LlmConfigurationSource
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import com.lttbdd.socialagent.data.ai.LlmModelCatalog
import kotlinx.coroutines.CancellationException

/**
 * Đọc chữ trong ảnh bằng LLM đang cấu hình cho việc viết bài (Issue #59), qua [LlmClient] của app
 * (đã gồm ghi usage #74, trần chi phí #71, chế độ Demo và nhà cung cấp phụ #72).
 *
 * Ảnh chỉ đi tới nhà cung cấp LLM người dùng đã cấu hình (Quy tắc 5). Không ghi log prompt, ảnh hay kết quả.
 */
class ImageNotesReader(
    private val llm: LlmClient,
    private val configurations: LlmConfigurationSource,
) {

    /**
     * Báo [ImageNotesFailure.MODEL_UNSUPPORTED] khi danh mục khẳng định model viết bài đang chọn không đọc được ảnh,
     * để không gửi request chắc chắn lỗi. Model ngoài danh mục vẫn cho thử; chưa có cấu hình thì để lượt gọi
     * báo lỗi cấu hình như mọi chỗ khác.
     */
    suspend fun ensureModelReadsImages() {
        val configuration = try {
            configurations.configurationFor(LlmTask.WRITE_POST)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return
        if (LlmModelCatalog.imageInputSupport(configuration.provider, configuration.model) ==
            ImageInputSupport.UNSUPPORTED
        ) {
            throw ImageNotesException(ImageNotesFailure.MODEL_UNSUPPORTED)
        }
    }

    /** Một lượt gọi LLM cho tất cả [images], rồi kiểm tra kết quả bằng [ImageNotesParser]. Hủy coroutine = hủy request. */
    suspend fun read(images: List<ChatImage>): ImageNotes {
        val text = StringBuilder()
        try {
            llm.streamChat(ImageNotesPrompt.request(images)).collect { chunk -> text.append(chunk.delta) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: LlmException) {
            throw ImageNotesException(failureOf(error.failure))
        } catch (_: Exception) {
            // Không giữ exception gốc: thông báo của transport có thể chứa URL hoặc key.
            throw ImageNotesException(ImageNotesFailure.UNKNOWN)
        }
        return ImageNotesParser.parse(text.toString())
    }

    companion object {
        fun failureOf(failure: LlmFailure): ImageNotesFailure = when (failure) {
            LlmFailure.MISSING_CONFIGURATION, LlmFailure.UNSUPPORTED_PROVIDER -> ImageNotesFailure.AI_NOT_CONFIGURED
            // RoutingLlmClient báo UNSUPPORTED_TASK khi model biết chắc không đọc được ảnh (#141).
            LlmFailure.UNSUPPORTED_TASK -> ImageNotesFailure.MODEL_UNSUPPORTED
            LlmFailure.MISSING_API_KEY -> ImageNotesFailure.AI_MISSING_KEY
            LlmFailure.AUTHENTICATION, LlmFailure.PERMISSION -> ImageNotesFailure.AI_AUTH
            LlmFailure.BUDGET_EXCEEDED,
            LlmFailure.BUDGET_DAILY_EXCEEDED,
            LlmFailure.BUDGET_MONTHLY_EXCEEDED,
            LlmFailure.BUDGET_UNAVAILABLE,
            -> ImageNotesFailure.AI_BUDGET
            LlmFailure.RATE_LIMIT -> ImageNotesFailure.AI_RATE_LIMIT
            LlmFailure.NETWORK, LlmFailure.TIMEOUT -> ImageNotesFailure.AI_NETWORK
            LlmFailure.CONTENT_BLOCKED -> ImageNotesFailure.AI_BLOCKED
            LlmFailure.SERVER,
            LlmFailure.HTTP,
            LlmFailure.PROVIDER,
            LlmFailure.INCOMPLETE_RESPONSE,
            LlmFailure.UNCLASSIFIED,
            -> ImageNotesFailure.AI_PROVIDER
            LlmFailure.INVALID_RESPONSE, LlmFailure.EMPTY_RESPONSE -> ImageNotesFailure.INVALID_RESPONSE
            // Mã mới thêm sau này (hoặc INVALID_REQUEST) rơi về lỗi chung, không làm hỏng biên dịch.
            else -> ImageNotesFailure.UNKNOWN
        }
    }
}
