package com.lttbdd.socialagent.data.source

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Kiểm tra URL người dùng nhập ở chế độ Nhập từ URL (Issue #58). Hàm thuần, không gửi request. */
object SourceUrl {

    /**
     * Trả về URL đã chuẩn hóa nếu [input] là link `http`/`https` hợp lệ có host, ngược lại `null`.
     * Không tự thêm scheme: chuỗi như `example.com/bai-viet` bị coi là sai định dạng.
     */
    fun parse(input: String): HttpUrl? {
        val trimmed = input.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        val url = trimmed.toHttpUrlOrNull() ?: return null
        return url.takeIf { it.host.isNotBlank() }
    }

    /** Bỏ phần `#fragment` để link ghi nguồn gọn và ổn định. */
    fun withoutFragment(url: HttpUrl): HttpUrl = url.newBuilder().fragment(null).build()
}
