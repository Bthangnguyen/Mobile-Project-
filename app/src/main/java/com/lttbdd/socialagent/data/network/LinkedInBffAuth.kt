package com.lttbdd.socialagent.data.network

import java.net.URLEncoder

/**
 * Tham số của luồng LinkedIn Standard OAuth 2.0 qua BFF (không có client_secret trong app).
 * Nguồn: docs/research-social-api.md (Luồng B), RFC 6749, RFC 7636, RFC 8252.
 *
 * App mở trang đăng nhập LinkedIn với `redirect_uri` là endpoint của BFF; BFF giữ `client_secret`,
 * đổi code lấy token rồi chuyển hướng về app bằng [APP_REDIRECT_URI] kèm `exchange_code` dùng một lần.
 */
object LinkedInBffAuth {

    const val AUTHORIZATION_ENDPOINT = "https://www.linkedin.com/oauth/v2/authorization"

    /**
     * Quyền đăng nhập và đăng bài. Quyền đọc bình luận Member cần LinkedIn cấp riêng;
     * cấu hình LINKEDIN_COMMENT_READ_SCOPES bổ sung yêu cầu OAuth sau khi app được duyệt.
     * Đồng bộ vẫn kiểm tra scope thật trong token và bàn giao thủ công khi thiếu quyền.
     */
    const val SCOPE = "openid profile w_member_social"

    /** Địa chỉ BFF chuyển hướng trình duyệt về app; phải trùng `APP_REDIRECT_URI` ở máy chủ và intent-filter trong Manifest. */
    const val APP_REDIRECT_URI = "com.lttbdd.socialagent://oauth/linkedin/callback"

    private const val START_PATH = "/auth/linkedin/start"
    private const val CALLBACK_PATH = "/auth/linkedin/callback"
    private const val TOKEN_PATH = "/auth/linkedin/token"

    /** Chuẩn hóa địa chỉ BFF: bỏ khoảng trắng và dấu `/` cuối. */
    fun normalizeBaseUrl(raw: String): String = raw.trim().trimEnd('/')

    /** BFF chỉ được dùng qua HTTPS (token đi qua đường này). */
    fun isValidBaseUrl(raw: String): Boolean {
        val url = normalizeBaseUrl(raw)
        return url.startsWith("https://") && url.length > "https://".length && !url.contains(' ')
    }

    fun startUrl(baseUrl: String): String = normalizeBaseUrl(baseUrl) + START_PATH

    fun tokenUrl(baseUrl: String): String = normalizeBaseUrl(baseUrl) + TOKEN_PATH

    /** Redirect URI đăng ký ở LinkedIn Developer Portal và gửi trong request đăng nhập. */
    fun bffRedirectUri(baseUrl: String): String = normalizeBaseUrl(baseUrl) + CALLBACK_PATH

    /** Danh sách được cấu hình chỉ là yêu cầu OAuth, không chứng minh token đã được cấp quyền. */
    fun requestedScope(readScopes: String, metricsScopes: String = ""): String {
        val scopes = parseScopes(readScopes)
        require(scopes.all { it in READ_SCOPES }) { "Unsupported LinkedIn comment read scope" }
        val metrics = parseScopes(metricsScopes)
        require(metrics.all { it in setOf("r_member_postAnalytics", "rw_organization_admin") }) { "Unsupported LinkedIn metrics scope" }
        return (listOf(SCOPE) + scopes.sorted() + metrics.sorted()).distinct().joinToString(" ")
    }

    fun needsReadReconnect(accountId: String, granted: String?, configured: String): Boolean {
        val required = if (accountId.startsWith("urn:li:organization")) {
            "r_organization_social_feed"
        } else "r_member_social_feed"
        return required in parseScopes(configured) && required !in parseScopes(granted)
    }

    /** Chỉ hướng dẫn reconnect khi quản trị đã cấu hình quyền analytics phù hợp actor. */
    fun needsMetricsReconnect(accountId: String, granted: String?, configured: String): Boolean {
        val required = if (accountId.startsWith("urn:li:organization:")) "rw_organization_admin" else "r_member_postAnalytics"
        return required in parseScopes(configured) && required !in parseScopes(granted)
    }

    private fun parseScopes(raw: String?) = raw.orEmpty().split(Regex("[,\\s]+"))
        .filter(String::isNotBlank).toSet()

    private val READ_SCOPES = setOf("r_member_social_feed", "r_organization_social_feed")

    fun authorizationUrl(
        clientId: String,
        baseUrl: String,
        state: String,
        readScopes: String = "",
        metricsScopes: String = "",
    ): String = AUTHORIZATION_ENDPOINT + "?" + listOf(
        "response_type" to "code",
        "client_id" to clientId,
        "redirect_uri" to bffRedirectUri(baseUrl),
        "scope" to requestedScope(readScopes, metricsScopes),
        "state" to state,
    ).joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
}
