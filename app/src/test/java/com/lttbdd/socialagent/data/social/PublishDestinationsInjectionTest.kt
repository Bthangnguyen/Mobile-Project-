package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.repository.ChannelRepositoryImpl
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import javax.inject.Provider

/**
 * `SocialAgentApp` inject hàng đợi (và các client đăng bài) ngay khi khởi động. Tạo [ChannelRepositoryImpl]
 * lúc đó sẽ mở Android Keystore quá sớm, nên [PublishDestinations] chỉ được lấy repository khi cần tài khoản.
 */
class PublishDestinationsInjectionTest {
    private class KeystoreOpened : RuntimeException()

    @Test
    fun repositoryIsOnlyCreatedWhenADestinationIsNeeded() {
        var created = 0
        val destinations = PublishDestinations(
            Provider<ChannelRepositoryImpl> {
                created++
                throw KeystoreOpened()
            },
        )
        assertEquals(0, created)

        assertThrows(KeystoreOpened::class.java) {
            runBlocking { destinations.newKey(ChannelType.FACEBOOK) }
        }
        assertEquals(1, created)
    }
}
