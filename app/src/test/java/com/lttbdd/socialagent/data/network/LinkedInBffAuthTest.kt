package com.lttbdd.socialagent.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkedInBffAuthTest {

    private val base = "https://bff.example.com"

    @Test
    fun readOnlyConfigurationReconnectsForReadButNeverPromisesReply() {
        val read = "r_member_social_feed"
        assertTrue(LinkedInBffAuth.needsReadReconnect("member", null, read))
        assertFalse(LinkedInBffAuth.needsReplyReconnect("member", null, read, ""))
        assertFalse(LinkedInBffAuth.needsReadReconnect("member", read, read))
        assertFalse(LinkedInBffAuth.needsReplyReconnect("member", read, read, ""))
        assertFalse(LinkedInBffAuth.needsReplyReconnect("member", "w_member_social_feed", read, ""))
    }

    @Test
    fun replyReconnectRequiresACompleteConfiguredPairAndMissingActualRights() {
        assertFalse(LinkedInBffAuth.needsReplyReconnect("member", null, "", ""))
        assertTrue(LinkedInBffAuth.needsReplyReconnect("member", null, "", "w_member_social_feed"))
        assertTrue(LinkedInBffAuth.needsReplyReconnect("member", "r_member_social_feed", "", "w_member_social_feed"))
        assertFalse(LinkedInBffAuth.needsReplyReconnect("member", "r_member_social_feed w_member_social_feed", "", "w_member_social_feed"))
        assertFalse(LinkedInBffAuth.needsReplyReconnect("urn:li:organization:1", null, "", "w_member_social_feed"))
    }

    @Test
    fun approvedWriteScopeAlsoRequestsTheMatchingReadScope() {
        val requested = LinkedInBffAuth.requestedScope("", "w_member_social_feed")
        assertEquals("openid profile w_member_social r_member_social_feed w_member_social_feed", requested)
        val url = LinkedInBffAuth.authorizationUrl("client", base, "state", writeScopes = "w_member_social_feed")
        assertTrue(url.contains("r_member_social_feed"))
        assertTrue(url.contains("w_member_social_feed"))
        assertFalse(LinkedInBffAuth.requestedScope("").contains("w_member_social_feed"))
    }

    @Test
    fun reconnectRequiresTheConfiguredReadAndWriteRightsForThatAccount() {
        assertTrue(LinkedInBffAuth.needsCommentReconnect("member", "openid profile w_member_social", "", "w_member_social_feed"))
        assertTrue(LinkedInBffAuth.needsCommentReconnect("member", "w_member_social_feed", "", "w_member_social_feed"))
        assertFalse(LinkedInBffAuth.needsCommentReconnect("member", "r_member_social_feed w_member_social_feed", "", "w_member_social_feed"))
        assertFalse(LinkedInBffAuth.needsCommentReconnect("member", null, "", ""))
        assertFalse(LinkedInBffAuth.needsCommentReconnect("urn:li:organization:1", null, "", "w_member_social_feed"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun organizationWriteScopeIsRejectedByMemberOAuthFlow() {
        LinkedInBffAuth.requestedScope("", "w_organization_social_feed")
    }

    @Test(expected = IllegalArgumentException::class)
    fun organizationReadScopeIsRejectedByMemberOAuthFlow() {
        LinkedInBffAuth.requestedScope("r_organization_social_feed")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownOrReadScopeInWriteConfiguration() {
        LinkedInBffAuth.requestedScope("", "r_member_social_feed")
    }

    @Test
    fun approvedReadScopesAreOptionalAndOnlyRequestedInOAuth() {
        val defaultUrl = LinkedInBffAuth.authorizationUrl("client", base, "state")
        assertFalse(defaultUrl.contains("r_member_social_feed"))
        val url = LinkedInBffAuth.authorizationUrl("client", base, "state", "r_member_social_feed")
        assertTrue(url.contains("r_member_social_feed"))
        assertFalse(url.contains("r_organization_social_feed"))
        assertTrue(LinkedInBffAuth.needsReadReconnect("member", "openid w_member_social", "r_member_social_feed"))
        assertFalse(LinkedInBffAuth.needsReadReconnect("member", "r_member_social_feed", "r_member_social_feed"))
        assertFalse(LinkedInBffAuth.needsReadReconnect("member", null, ""))
        assertFalse(LinkedInBffAuth.needsReadReconnect("urn:li:organization:1", null, "r_member_social_feed"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownConfiguredReadScope() {
        LinkedInBffAuth.authorizationUrl("client", base, "state", "unapproved_typo")
    }

    @Test
    fun `URL dang nhap dung endpoint Standard OAuth va redirect ve BFF`() {
        val url = LinkedInBffAuth.authorizationUrl("client_that", base, "state_abc")

        assertTrue(url.startsWith("https://www.linkedin.com/oauth/v2/authorization?"))
        assertTrue(url.contains("response_type=code"))
        assertTrue(url.contains("client_id=client_that"))
        assertTrue(url.contains("state=state_abc"))
        assertTrue(url.contains("redirect_uri=https%3A%2F%2Fbff.example.com%2Fauth%2Flinkedin%2Fcallback"))
        assertTrue(url.contains("scope=openid+profile+w_member_social"))
    }

    @Test
    fun `URL dang nhap khong chua secret va khong dung native-pkce`() {
        val url = LinkedInBffAuth.authorizationUrl("client_that", base, "s")

        assertFalse(url.contains("secret"))
        assertFalse(url.contains("native-pkce"))
        assertFalse(url.contains("code_challenge"))
    }

    @Test
    fun `dia chi BFF duoc chuan hoa bo dau gach cheo cuoi va khoang trang`() {
        assertEquals("https://bff.example.com", LinkedInBffAuth.normalizeBaseUrl("  https://bff.example.com/// "))
        assertEquals("https://bff.example.com/auth/linkedin/start", LinkedInBffAuth.startUrl("https://bff.example.com/"))
        assertEquals("https://bff.example.com/auth/linkedin/token", LinkedInBffAuth.tokenUrl(" https://bff.example.com "))
        assertEquals(
            "https://bff.example.com/auth/linkedin/callback",
            LinkedInBffAuth.bffRedirectUri("https://bff.example.com/"),
        )
    }

    @Test
    fun `chi chap nhan BFF qua HTTPS`() {
        assertTrue(LinkedInBffAuth.isValidBaseUrl("https://bff.example.com"))
        assertTrue(LinkedInBffAuth.isValidBaseUrl(" https://bff.example.com/ "))
        assertFalse(LinkedInBffAuth.isValidBaseUrl("http://bff.example.com"))
        assertFalse(LinkedInBffAuth.isValidBaseUrl("https://"))
        assertFalse(LinkedInBffAuth.isValidBaseUrl(""))
        assertFalse(LinkedInBffAuth.isValidBaseUrl("SOCIAL_AGENT_LINKEDIN_BFF_URL"))
        assertFalse(LinkedInBffAuth.isValidBaseUrl("https://bff example.com"))
    }

    @Test
    fun `redirect ve app dung HTTPS App Link rieng voi callback BFF`() {
        assertEquals(
            "https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback",
            LinkedInBffAuth.APP_REDIRECT_URI,
        )
        assertEquals(
            "https://social-agent-linkedin-bff.onrender.com/auth/linkedin/callback",
            LinkedInBffAuth.bffRedirectUri("https://social-agent-linkedin-bff.onrender.com"),
        )
        assertFalse(LinkedInBffAuth.APP_REDIRECT_URI == LinkedInBffAuth.bffRedirectUri(base))
    }
}
