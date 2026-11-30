package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.model.OAuthToken
import java.security.MessageDigest
import java.util.UUID

internal fun interface PublishingAccounts {
    suspend fun load(type: ChannelType): List<Pair<String, OAuthToken>>
}

internal class PublishDestinations(
    private val accounts: PublishingAccounts,
    private val readAccount: suspend (ChannelType, String) -> String?,
    private val bindAccount: suspend (ChannelType, String, String) -> Unit,
) {

    /** Lưu đích trước khi trả UUID; lỗi kho không được tạo bài thiếu liên kết trong hàng đợi. */
    suspend fun newKey(type: ChannelType): String? {
        val account = eligibleAccounts(type).singleOrNull() ?: return null
        val key = UUID.randomUUID().toString()
        bindAccount(type, key, account.first)
        return key
    }

    suspend fun resolve(type: ChannelType, key: String): Pair<String, OAuthToken>? {
        if (uuid.matches(key)) {
            val bound = readAccount(type, key) ?: return null
            return eligibleAccounts(type).singleOrNull()?.takeIf { it.first == bound }
        }
        // Chỉ đọc khóa v1 đã có từ #116; không sinh khóa mới hoặc đoán chủ cho UUID cũ.
        val parts = key.split(':', limit = 3)
        if (parts.size != 3 || parts[0] != "v1" || !uuid.matches(parts[1]) || !digest.matches(parts[2])) return null
        return eligibleAccounts(type).singleOrNull()?.takeIf { (id, _) ->
            fingerprint(type, parts[1], id) == parts[2]
        }
    }

    private suspend fun eligibleAccounts(type: ChannelType) = accounts.load(type).filter { (id, token) ->
        when (type) {
            ChannelType.FACEBOOK -> token.isFacebookProfile == false && pageId.matches(id)
            ChannelType.LINKEDIN -> memberUrn(id) != null
        }
    }

    private fun fingerprint(type: ChannelType, nonce: String, account: String): String =
        MessageDigest.getInstance("SHA-256").digest("${type.name}:$nonce:$account".toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        val uuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        val digest = Regex("[0-9a-f]{64}")
    }
}

internal val pageId = Regex("[0-9]+")
private val memberId = Regex("[A-Za-z0-9_-]+")

internal fun memberUrn(accountId: String): String? =
    accountId.removePrefix("urn:li:person:").takeIf(memberId::matches)?.let { "urn:li:person:$it" }
