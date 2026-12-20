package com.lttbdd.socialagent.data.suggestion

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/** Kiểm tra mạng trước khi tạo gợi ý topic (#61): cần Internet đã được Android xác thực. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SuggestionNetworkTest {

    private val connectivity = ApplicationProvider.getApplicationContext<Context>()
        .getSystemService(ConnectivityManager::class.java)

    @Test
    fun `validated internet counts as online`() {
        useCapabilities(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_VALIDATED)

        assertTrue(connectivity.hasValidatedInternet())
    }

    @Test
    fun `wifi behind a captive portal is not online`() {
        // Wi-Fi có captive portal: có INTERNET nhưng chưa VALIDATED.
        useCapabilities(NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)

        assertFalse(connectivity.hasValidatedInternet())
    }

    @Test
    fun `network without internet capability is not online`() {
        useCapabilities(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

        assertFalse(connectivity.hasValidatedInternet())
    }

    @Test
    fun `no active network is not online`() {
        val noCapabilities: NetworkCapabilities? = null

        assertFalse(noCapabilities.isValidatedInternet())
    }

    private fun useCapabilities(vararg capabilities: Int) {
        val networkCapabilities = ShadowNetworkCapabilities.newInstance()
        capabilities.forEach { shadowOf(networkCapabilities).addCapability(it) }
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, networkCapabilities)
    }
}
