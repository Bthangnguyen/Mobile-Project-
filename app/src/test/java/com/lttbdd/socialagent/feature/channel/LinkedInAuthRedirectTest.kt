package com.lttbdd.socialagent.feature.channel

import com.lttbdd.socialagent.data.network.LinkedInBffAuth
import com.lttbdd.socialagent.feature.channel.LinkedInAuthRedirect.FailureReason
import com.lttbdd.socialagent.feature.channel.LinkedInAuthRedirect.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test cho bộ phân tích redirect của deep link BFF chuyển về sau đăng nhập LinkedIn.
 * Không gọi mạng, không dùng client id hay code thật.
 */
class LinkedInAuthRedirectTest {

    private val state = "state-abc"
    private val base = LinkedInBffAuth.APP_REDIRECT_URI

    @Test
    fun `tra ve code khi state khop`() {
        val url = "$base?exchange_code=AQT123&state=$state"

        assertEquals(Result.Code("AQT123"), LinkedInAuthRedirect.parse(url, base, state))
    }

    @Test
    fun `giai ma code da percent-encode`() {
        val url = "$base?exchange_code=AQ%2FT%3D123&state=$state"

        assertEquals(Result.Code("AQ/T=123"), LinkedInAuthRedirect.parse(url, base, state))
    }

    @Test
    fun `nhan ma trong fragment tu BFF va van yeu cau state dung`() {
        val url = "$base#exchange_code=AQ%2FT%3D123&state=$state"

        assertEquals(Result.Code("AQ/T=123"), LinkedInAuthRedirect.parse(url, base, state))
        assertEquals(
            Result.Failure(FailureReason.STATE_MISMATCH),
            LinkedInAuthRedirect.parse(url, base, "state-khac"),
        )
        assertEquals(
            Result.Failure(FailureReason.STATE_MISMATCH),
            LinkedInAuthRedirect.parse("$base#exchange_code=AQT123", base, state),
        )
    }

    @Test
    fun `huy va loi trong fragment khong bo qua kiem tra state`() {
        listOf(
            "access_denied" to Result.Cancelled,
            "exchange_failed" to Result.Failure(FailureReason.OAUTH_ERROR),
        ).forEach { (error, expected) ->
            val url = "$base#error=$error&state=$state"

            assertEquals(expected, LinkedInAuthRedirect.parse(url, base, state))
            assertEquals(
                Result.Failure(FailureReason.STATE_MISMATCH),
                LinkedInAuthRedirect.parse(url, base, "state-khac"),
            )
        }
    }

    @Test
    fun `state sai thi that bai STATE_MISMATCH va khong tra code`() {
        val url = "$base?exchange_code=AQT123&state=ke-tan-cong"

        assertEquals(Result.Failure(FailureReason.STATE_MISMATCH), LinkedInAuthRedirect.parse(url, base, state))
    }

    @Test
    fun `thieu state trong redirect thi that bai STATE_MISMATCH`() {
        val url = "$base?exchange_code=AQT123"

        assertEquals(Result.Failure(FailureReason.STATE_MISMATCH), LinkedInAuthRedirect.parse(url, base, state))
    }

    @Test
    fun `expectedState rong thi khong bao gio nhan code`() {
        val url = "$base?exchange_code=AQT123&state="

        assertEquals(Result.Failure(FailureReason.STATE_MISMATCH), LinkedInAuthRedirect.parse(url, base, ""))
    }

    @Test
    fun `state khop nhung thieu code thi that bai MISSING_CODE`() {
        val url = "$base?state=$state"

        assertEquals(Result.Failure(FailureReason.MISSING_CODE), LinkedInAuthRedirect.parse(url, base, state))
    }

    @Test
    fun `code rong thi that bai MISSING_CODE`() {
        val url = "$base?exchange_code=&state=$state"

        assertEquals(Result.Failure(FailureReason.MISSING_CODE), LinkedInAuthRedirect.parse(url, base, state))
    }

    @Test
    fun `huy dang nhap hoac huy cap quyen duoc nhan dien la Cancelled khi state khop`() {
        listOf("user_cancelled_login", "user_cancelled_authorize", "access_denied").forEach { error ->
            val url = "$base?error=$error&error_description=x&state=$state"

            assertEquals(error, Result.Cancelled, LinkedInAuthRedirect.parse(url, base, state))
        }
    }

    @Test
    fun `huy hoac loi thieu state hay sai state thi that bai STATE_MISMATCH, khong huy duoc phien`() {
        listOf("$base?error=access_denied", "$base?error=access_denied&state=ke-tan-cong", "$base?error=server_error").forEach { url ->
            assertEquals(url, Result.Failure(FailureReason.STATE_MISMATCH), LinkedInAuthRedirect.parse(url, base, state))
        }
    }

    @Test
    fun `loi OAuth khac Cancelled thi that bai OAUTH_ERROR`() {
        val url = "$base?error=invalid_scope&state=$state"

        assertEquals(Result.Failure(FailureReason.OAUTH_ERROR), LinkedInAuthRedirect.parse(url, base, state))
    }

    @Test
    fun `loi di kem code khong bao gio tra ve code`() {
        val url = "$base?error=server_error&exchange_code=AQT123&state=$state"

        assertEquals(Result.Failure(FailureReason.OAUTH_ERROR), LinkedInAuthRedirect.parse(url, base, state))
    }

    @Test
    fun `URL khac redirect dung chua code thi bi bo qua`() {
        // Trang bat ky trong WebView co tham so code khong duoc coi la redirect.
        assertNull(LinkedInAuthRedirect.parse("https://www.linkedin.com/login?exchange_code=AQT123&state=$state", base, state))
        assertNull(LinkedInAuthRedirect.parse("https://ke-tan-cong.example/cb?exchange_code=AQT123&state=$state", base, state))
    }

    @Test
    fun `loopback cu cua Native PKCE khong con duoc coi la redirect`() {
        assertNull(LinkedInAuthRedirect.parse("http://127.0.0.1:54321/callback?exchange_code=AQT123&state=$state", base, state))
    }

    @Test
    fun `tien to gan giong nhung sai ranh gioi bi tu choi`() {
        assertFalse(LinkedInAuthRedirect.isRedirect("${base}evil?exchange_code=AQT123&state=$state", base))
        assertFalse(LinkedInAuthRedirect.isRedirect("${base}/../x?exchange_code=AQT123&state=$state", base))
        assertNull(LinkedInAuthRedirect.parse("${base}evil?exchange_code=AQT123&state=$state", base, state))
    }

    @Test
    fun `isRedirect nhan dung URL va xu ly gia tri rong`() {
        assertTrue(LinkedInAuthRedirect.isRedirect(base, base))
        assertTrue(LinkedInAuthRedirect.isRedirect("$base?exchange_code=a", base))
        assertTrue(LinkedInAuthRedirect.isRedirect("$base#exchange_code=a", base))
        assertFalse(LinkedInAuthRedirect.isRedirect(null, base))
        assertFalse(LinkedInAuthRedirect.isRedirect("", base))
        assertFalse(LinkedInAuthRedirect.isRedirect("   ", base))
    }

    @Test
    fun `tham so lap lai lay gia tri dau tien`() {
        val url = "$base?exchange_code=AQT123&exchange_code=ke-tan-cong&state=$state"

        assertEquals(Result.Code("AQT123"), LinkedInAuthRedirect.parse(url, base, state))
    }

    @Test
    fun `chi nhan HTTPS dung host cong va path cua App Link`() {
        listOf(
            base.replace("https://", "http://"),
            base.replace(".onrender.com/", ".onrender.com.attacker.example/"),
            base.replace(".onrender.com/", ".onrender.com:8443/"),
            base.replace(".onrender.com/", ".onrender.com@attacker.example/"),
            base.replace("/oauth/linkedin/app-callback", "/auth/linkedin/callback"),
            "$base/extra",
            "${base}x",
            "com.lttbdd.socialagent://oauth/linkedin/callback",
        ).forEach { uri ->
            val url = "$uri?exchange_code=AQT123&state=$state"
            assertFalse(uri, LinkedInAuthRedirect.isRedirect(url, base))
            assertNull(uri, LinkedInAuthRedirect.parse(url, base, state))
        }
        assertFalse(LinkedInAuthRedirect.isRedirect("$base?exchange_code=a", ""))
    }

    @Test
    fun `tham so khong lien quan khong thay doi ma va state`() {
        val url = "$base?source=browser&exchange_code=AQT123&state=$state&extra=x"

        assertEquals(Result.Code("AQT123"), LinkedInAuthRedirect.parse(url, base, state))
    }
}
