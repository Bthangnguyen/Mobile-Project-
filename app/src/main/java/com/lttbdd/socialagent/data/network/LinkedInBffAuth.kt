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
     * cấu hình LINKEDIN_COMMENT_READ_SCOPES / LINKEDIN_COMMENT_WRITE_SCOPES chỉ bật sau khi app được duyệt.
     * Đồng bộ vẫn kiểm tra scope thật trong token và bàn giao thủ công khi thiếu quyền.
     */
    const val SCOPE = "openid profile w_member_social"

    /** Địa chỉ BFF chuyển hướng trình duyệt về app; phải trùng `APP_REDIRECT_URI` ở máy chủ và intent-filter trong Manifest. */
    const val APP_REDIRECT_URI = "https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback"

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
    fun requestedScope(readScopes: String, writeScopes: String = "", metricsScopes: String = ""): String {
        val read = LinkedInCommentPermissions.parse(readScopes)
        val write = LinkedInCommentPermissions.parse(writeScopes)
        val metrics = parseScopes(metricsScopes)
        require(read.all { it in LinkedInCommentPermissions.readScopes }) { "Unsupported LinkedIn comment read scope" }
        require(write.all { it in LinkedInCommentPermissions.writeScopes }) { "Unsupported LinkedIn comment write scope" }
        require(metrics.all { it in setOf("r_member_postAnalytics", "rw_organization_admin") }) { "Unsupported LinkedIn metrics scope" }
        // Reply phải GET khóa comment cha trước POST, nên xin kèm quyền đọc cùng loại tài khoản.
        val pairedRead = write.map { "r_" + it.removePrefix("w_") }
        return (listOf(SCOPE) + (read + write + pairedRead + metrics).distinct().sorted()).joinToString(" ")
    }

    fun needsReadReconnect(accountId: String, granted: String?, configured: String): Boolean {
        return needsCommentReconnect(accountId, granted, configured)
    }

    /** Chỉ hướng dẫn reconnect khi quản trị đã cấu hình quyền analytics phù hợp actor. */
    fun needsMetricsReconnect(accountId: String, granted: String?, configured: String): Boolean {
        val required = if (accountId.startsWith("urn:li:organization:")) "rw_organization_admin" else "r_member_postAnalytics"
        return required in parseScopes(configured) && required !in parseScopes(granted)
    }

    private fun parseScopes(raw: String?) = raw.orEmpty().split(Regex("[,\\s]+"))
        .filter(String::isNotBlank).toSet()

    fun needsCommentReconnect(
        accountId: String,
        granted: String?,
        configuredRead: String,
        configuredWrite: String = "",
    ): Boolean {
        if (!LinkedInCommentPermissions.isMemberAccount(accountId)) return false
        val requested = LinkedInCommentPermissions.parse(requestedScope(configuredRead, configuredWrite))
        val required = requested.intersect(LinkedInCommentPermissions.requiredReplyScopes(accountId))
        return !LinkedInCommentPermissions.parse(granted).containsAll(required)
    }

    /** Chỉ hướng dẫn reconnect để Reply nếu bản build yêu cầu đủ cả quyền đọc lẫn ghi. */
    fun needsReplyReconnect(
        accountId: String,
        granted: String?,
        configuredRead: String,
        configuredWrite: String = "",
    ): Boolean {
        if (!LinkedInCommentPermissions.isMemberAccount(accountId)) return false
        val required = LinkedInCommentPermissions.requiredReplyScopes(accountId)
        val requested = LinkedInCommentPermissions.parse(requestedScope(configuredRead, configuredWrite))
        return requested.containsAll(required) && !LinkedInCommentPermissions.parse(granted).containsAll(required)
    }

    fun authorizationUrl(
        clientId: String,
        baseUrl: String,
        state: String,
        readScopes: String = "",
        writeScopes: String = "",
        metricsScopes: String = "",
    ): String = AUTHORIZATION_ENDPOINT + "?" + listOf(
        "response_type" to "code",
        "client_id" to clientId,
        "redirect_uri" to bffRedirectUri(baseUrl),
        "scope" to requestedScope(readScopes, writeScopes, metricsScopes),
        "state" to state,
    ).joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
}
