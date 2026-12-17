package com.lttbdd.socialagent.data.source

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SourceUrlTest {

    @Test
    fun `chấp nhận link http và https, bỏ khoảng trắng hai đầu`() {
        assertEquals("https://example.com/bai-viet", SourceUrl.parse("  https://example.com/bai-viet  ").toString())
        assertNotNull(SourceUrl.parse("http://example.com"))
        assertNotNull(SourceUrl.parse("HTTPS://Example.com/a?b=1#c"))
    }

    @Test
    fun `từ chối scheme khác http, https`() {
        listOf(
            "ftp://example.com/file",
            "file:///sdcard/a.html",
            "javascript:alert(1)",
            "content://com.example/doc",
            "intent://scan/#Intent;end",
            "mailto:a@example.com",
        ).forEach { input -> assertNull(input, SourceUrl.parse(input)) }
    }

    @Test
    fun `từ chối chuỗi sai định dạng`() {
        listOf(
            "",
            "   ",
            "example.com/bai-viet",
            "https://",
            "https://exa mple.com",
            "https://example.com/a b",
            "không phải link",
        ).forEach { input -> assertNull(input, SourceUrl.parse(input)) }
    }

    @Test
    fun `withoutFragment bỏ phần neo nhưng giữ query`() {
        val url = "https://example.com/a?b=1#phan-2".toHttpUrl()
        assertEquals("https://example.com/a?b=1", SourceUrl.withoutFragment(url).toString())
    }
}
