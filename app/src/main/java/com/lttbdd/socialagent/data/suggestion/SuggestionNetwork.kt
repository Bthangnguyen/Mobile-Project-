package com.lttbdd.socialagent.data.suggestion

import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Mạng đang dùng có Internet đã được Android xác thực hay không (gợi ý topic, #61). */
internal fun ConnectivityManager.hasValidatedInternet(): Boolean =
    getNetworkCapabilities(activeNetwork).isValidatedInternet()

/**
 * Cần cả `NET_CAPABILITY_INTERNET` và `NET_CAPABILITY_VALIDATED`: Wi-Fi có captive portal hoặc chưa đăng nhập
 * vẫn báo INTERNET nhưng chưa VALIDATED, khi đó tải xu hướng và gọi AI đều thất bại. Báo mất mạng ngay thì
 * người dùng thấy đúng nguyên nhân và gợi ý cũ được giữ.
 */
internal fun NetworkCapabilities?.isValidatedInternet(): Boolean =
    this != null &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
