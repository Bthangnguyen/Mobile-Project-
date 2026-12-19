package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.Draft
import java.security.MessageDigest

/** Chỉ lưu hash để phát hiện bản nháp đã sửa sau POST; không lưu nội dung trong journal. */
internal fun Draft.publishFingerprint(): String {
    val fields = listOf(channel.name, text, imageUri.orEmpty(), imageAltText.orEmpty())
    val value = fields.joinToString("") { "${it.length}:$it" }
    return MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
