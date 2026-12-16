package com.lttbdd.socialagent.data.ai

import com.lttbdd.socialagent.core.model.LlmProvider
import com.lttbdd.socialagent.core.model.LlmTask

/**
 * Model gợi ý cho một nhà cung cấp; chỉ là cấu hình đề xuất, không bảo đảm tài khoản có quyền dùng.
 * [readsImages]: model nhận được ảnh đầu vào để đọc và trả lời bằng chữ (#141), theo tài liệu nhà cung cấp.
 */
data class ModelOption(val id: String, val tasks: Set<LlmTask>, val readsImages: Boolean = false)

/** Model có đọc được ảnh gửi kèm request hay không (#141). */
enum class ImageInputSupport {
    SUPPORTED,

    /** Model trong danh mục mà tài liệu nhà cung cấp cho biết không đọc ảnh: không gửi request chắc chắn lỗi. */
    UNSUPPORTED,

    /** Model người dùng tự nhập, ngoài danh mục: vẫn cho thử, nhà cung cấp từ chối thì báo lỗi như bình thường. */
    UNKNOWN,
}

/** Kết quả kiểm tra một cặp provider + model ID cho một loại việc. */
enum class ModelValidation {
    VALID,
    EMPTY,
    TOO_LONG,
    INVALID_FORMAT,
    UNSUPPORTED_PROVIDER,
    INCOMPATIBLE_WITH_TASK,
}

/** Cảnh báo (không chặn) cho model ID ngoài danh mục: tên không giống loại model mà việc này cần. */
enum class ModelWarning { POSSIBLY_INCOMPATIBLE_WITH_TASK }

/**
 * Danh mục model gợi ý và mặc định theo loại việc (docs/research-llm.md mục 3.2).
 *
 * Người dùng có thể nhập model ID tùy chọn nên danh mục không phải danh sách đóng. Model có trong danh mục
 * dùng khai báo sẵn nên bị chặn khi sai loại việc. Model ngoài danh mục chỉ bị cảnh báo theo quy ước đặt tên
 * ([warning]) vì không đủ dữ liệu để khẳng định, nên vẫn cho lưu. Riêng tác vụ sinh ảnh OpenAI
 * chỉ nhận model GPT Image mà adapter có thể gửi yêu cầu.
 */
object LlmModelCatalog {
    const val MAX_MODEL_ID_LENGTH = 128

    private val textTasks = setOf(LlmTask.WRITE_POST, LlmTask.CLASSIFY_COMMENT)
    private val imageTasks = setOf(LlmTask.GENERATE_IMAGE)

    /** OpenAI cho phép `:` và `/` (ví dụ model tinh chỉnh `ft:gpt-...:org::id`). */
    private val generalModelIdPattern = Regex("[A-Za-z0-9._:/-]+")

    /** Gemini ghép ID vào đường dẫn URL nên chỉ nhận ký tự an toàn sau khi bỏ tiền tố `models/`. */
    private val geminiModelIdPattern = Regex("[A-Za-z0-9._-]+")
    private val imageModelMarkers = listOf("image", "imagen")

    /** Các provider đã có adapter gọi thật (#52). */
    val supportedProviders: List<LlmProvider> = listOf(LlmProvider.GEMINI, LlmProvider.OPENAI)

    /**
     * Cờ [ModelOption.readsImages] đối chiếu trang model chính thức ngày 14/12/2026: Gemini 2.5 Flash và
     * Flash-Lite nhận text, image, video, audio, PDF; GPT-6 Luna và GPT-6.1 Terra nhận text và image.
     * Model sinh ảnh chỉ dùng cho [LlmTask.GENERATE_IMAGE] nên không đánh dấu đọc ảnh.
     */
    private val options: Map<LlmProvider, List<ModelOption>> = mapOf(
        LlmProvider.GEMINI to listOf(
            ModelOption("gemini-2.5-flash", textTasks, readsImages = true),
            ModelOption("gemini-2.5-flash-lite", textTasks, readsImages = true),
            ModelOption("gemini-3.1-flash-lite-image", imageTasks),
        ),
        LlmProvider.OPENAI to listOf(
            ModelOption("gpt-6-luna", textTasks, readsImages = true),
            ModelOption("gpt-6.1-terra", setOf(LlmTask.WRITE_POST), readsImages = true),
            ModelOption("gpt-image-1", imageTasks),
        ),
    )

    /**
     * Mặc định theo loại việc. Sinh ảnh không có mặc định vì cần quyền model ảnh riêng và có thể tốn phí;
     * khi chưa chọn, ứng dụng dùng template ảnh offline.
     */
    private val defaults: Map<LlmTask, LlmModelConfiguration> = mapOf(
        LlmTask.WRITE_POST to LlmModelConfiguration(LlmProvider.GEMINI, "gemini-2.5-flash"),
        LlmTask.CLASSIFY_COMMENT to LlmModelConfiguration(LlmProvider.GEMINI, "gemini-2.5-flash-lite"),
    )

    fun defaultFor(task: LlmTask): LlmModelConfiguration? = defaults[task]

    /** Model gợi ý cho cặp provider + task, theo thứ tự ưu tiên. */
    fun suggestions(provider: LlmProvider, task: LlmTask): List<String> =
        options[provider].orEmpty().filter { task in it.tasks }.map { it.id }

    /** Model gợi ý đầu tiên của provider cho task, dùng khi người dùng đổi provider. */
    fun firstSuggestion(provider: LlmProvider, task: LlmTask): String? = suggestions(provider, task).firstOrNull()

    /**
     * Quy tắc định dạng model ID cho từng provider. Dùng chung cho lúc lưu ([validate]) và lúc gọi
     * (`RoutingLlmClient`) để ID đã lưu được thì chắc chắn không bị router từ chối vì định dạng.
     */
    fun isValidModelIdFormat(provider: LlmProvider, modelId: String): Boolean = when (provider) {
        LlmProvider.GEMINI -> modelId.removePrefix("models/").matches(geminiModelIdPattern)
        else -> modelId.matches(generalModelIdPattern)
    }

    fun validate(provider: LlmProvider, task: LlmTask, modelId: String): ModelValidation {
        if (provider !in supportedProviders) return ModelValidation.UNSUPPORTED_PROVIDER
        if (modelId.isEmpty()) return ModelValidation.EMPTY
        if (modelId.length > MAX_MODEL_ID_LENGTH) return ModelValidation.TOO_LONG
        if (!isValidModelIdFormat(provider, modelId)) return ModelValidation.INVALID_FORMAT
        if (provider == LlmProvider.OPENAI && task == LlmTask.GENERATE_IMAGE && !supportsOpenAiImage(modelId)) {
            return ModelValidation.INCOMPATIBLE_WITH_TASK
        }
        val known = options[provider].orEmpty().firstOrNull { it.id == modelId }
        return if (known == null || task in known.tasks) ModelValidation.VALID else ModelValidation.INCOMPATIBLE_WITH_TASK
    }

    /**
     * Adapter OpenAI chỉ gửi request dạng GPT Image (`size`, đọc `b64_json`) nên nhận mọi ID `gpt-image-*`,
     * kể cả ID snapshot. Chặn `dall-e-*` và model khác vì cần `size`/`response_format` khác mà adapter chưa gửi.
     */
    internal fun supportsOpenAiImage(model: String): Boolean = model.startsWith("gpt-image-")

    /**
     * Model có đọc được ảnh đầu vào không (#141). Chỉ khẳng định với model trong danh mục (so khớp ID chính xác
     * như [validate]); model ngoài danh mục là [ImageInputSupport.UNKNOWN] để người dùng vẫn thử được.
     */
    fun imageInputSupport(provider: LlmProvider, modelId: String): ImageInputSupport {
        val known = options[provider].orEmpty().firstOrNull { it.id == modelId } ?: return ImageInputSupport.UNKNOWN
        return if (known.readsImages) ImageInputSupport.SUPPORTED else ImageInputSupport.UNSUPPORTED
    }

    /** Chỉ áp dụng cho model hợp lệ nhưng ngoài danh mục; model trong danh mục đã được [validate] chặn nếu sai. */
    fun warning(provider: LlmProvider, task: LlmTask, modelId: String): ModelWarning? {
        if (options[provider].orEmpty().any { it.id == modelId }) return null
        val looksLikeImage = imageModelMarkers.any { modelId.contains(it, ignoreCase = true) }
        return if ((task in imageTasks) == looksLikeImage) null else ModelWarning.POSSIBLY_INCOMPATIBLE_WITH_TASK
    }
}
