package com.lttbdd.socialagent.data.publishing

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.data.repository.ChannelRepositoryImpl
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

private val Context.publishBindings: DataStore<Preferences> by preferencesDataStore(
    name = "linkedin_publish_bindings_v1",
)

/**
 * Metadata UUID → tài khoản, không chứa token; giữ tên kho/key LinkedIn cũ để tương thích #42.
 * Binding Facebook dùng namespace riêng trong cùng kho; không thay schema Room.
 */
@Singleton
class LinkedInPublishBindings internal constructor(
    private val store: DataStore<Preferences>,
    private val connected: suspend () -> List<ChannelAccount>,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        channels: ChannelRepositoryImpl,
    ) : this(context.publishBindings, { channels.getConnectedChannels().first() })

    /** Pipeline hiện chỉ có kênh, chưa có bộ chọn tài khoản: chỉ gắn khi đích là duy nhất. */
    suspend fun selectedAccountId(): String? = candidates().singleOrNull()?.accountId

    suspend fun capture(key: String, accountId: String?) {
        if (accountId != null) capture(ChannelType.LINKEDIN, key, accountId)
    }

    suspend fun capture(channel: ChannelType, key: String, accountId: String) {
        store.edit { preferences ->
            val field = bindingKey(channel, key)
            val existing = preferences[field]
            check(existing == null || existing == accountId) { "publish_binding_conflict" }
            preferences[field] = accountId
        }
    }

    suspend fun accountId(key: String): String? = accountId(ChannelType.LINKEDIN, key)

    suspend fun accountId(channel: ChannelType, key: String): String? = store.data.first()[bindingKey(channel, key)]

    private fun bindingKey(channel: ChannelType, key: String) = stringPreferencesKey(
        if (channel == ChannelType.LINKEDIN) key else "FACEBOOK:$key",
    )

    /** Chặn đổi tài khoản giữa lúc xếp hàng và đăng; không tự gắn lại UUID cũ. */
    suspend fun isCurrent(key: String): Boolean {
        val bound = accountId(key) ?: return false
        return candidates().singleOrNull()?.accountId == bound
    }

    private suspend fun candidates() = connected().filter {
        it.type == ChannelType.LINKEDIN && it.status == ConnectionStatus.CONNECTED &&
            !it.accountId.startsWith("urn:li:organization")
    }
}
