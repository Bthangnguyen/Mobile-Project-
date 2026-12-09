package com.lttbdd.socialagent.feature.compose

import android.content.Intent
import android.speech.RecognizerIntent
import com.lttbdd.socialagent.core.model.ContentLanguage

/**
 * Tiện ích thuần cho luồng nhập chủ đề bằng giọng nói (Issue #57):
 * ánh xạ ngôn ngữ, dựng Intent nhận dạng giọng nói hệ thống và hợp nhất văn bản vào ô Chủ đề.
 */
object VoiceTopicInput {

    const val LOCALE_VI = "vi-VN"
    const val LOCALE_EN = "en-US"

    /** Ánh xạ [ContentLanguage] của biểu mẫu sang mã ngôn ngữ BCP-47 cho [RecognizerIntent]. */
    fun languageTagFor(language: ContentLanguage): String = when (language) {
        ContentLanguage.VI -> LOCALE_VI
        ContentLanguage.EN -> LOCALE_EN
    }

    /**
     * Tạo [Intent] gọi dịch vụ nhận dạng giọng nói mặc định của hệ thống.
     *
     * App không tự ghi âm, lưu trữ hay gửi bản ghi âm lên server riêng/LLM; việc xử lý âm thanh
     * do dịch vụ nhận dạng hệ thống đảm nhiệm. Đặt [RecognizerIntent.EXTRA_PREFER_OFFLINE] = `true`
     * để ưu tiên nhận dạng ngoại tuyến khi thiết bị có sẵn gói ngôn ngữ (theo tài liệu Android,
     * dịch vụ hệ thống vẫn có thể bỏ qua cờ này theo cấu hình/chính sách của hệ điều hành).
     */
    fun createRecognizerIntent(language: ContentLanguage, prompt: String): Intent {
        val languageTag = languageTagFor(language)
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
        }
    }

    /** Chọn kết quả nhận dạng đầu tiên không rỗng và đã cắt khoảng trắng thừa. */
    fun extractBestTranscript(results: List<String>?): String? = results
        ?.firstOrNull { it.isNotBlank() }
        ?.trim()

    /**
     * Hợp nhất kết quả giọng nói vào nội dung Chủ đề hiện tại:
     * - Nếu [transcript] rỗng/chỉ có khoảng trắng: giữ nguyên [currentTopic].
     * - Nếu [currentTopic] rỗng/chỉ có khoảng trắng: điền trực tiếp [transcript] đã trim.
     * - Nếu [currentTopic] đã có nội dung: nối thêm bằng đúng một dấu cách để không ghi đè dữ liệu người dùng.
     */
    fun mergeTopicText(currentTopic: String, transcript: String?): String {
        val cleanedTranscript = transcript?.trim().orEmpty()
        if (cleanedTranscript.isEmpty()) return currentTopic

        val trimmedCurrent = currentTopic.trimEnd()
        return if (trimmedCurrent.isBlank()) {
            cleanedTranscript
        } else {
            "$trimmedCurrent $cleanedTranscript"
        }
    }
}
