package com.lttbdd.socialagent.feature.compose

import android.app.Application
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ShareLinkParserTest {

    @Test
    fun `extractTopic extracts https url and strips trailing punctuation`() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Đọc bài này nhé: https://example.com/posts/ai-2026.")
        }

        assertEquals("https://example.com/posts/ai-2026", ShareLinkParser.extractTopic(intent))
    }

    @Test
    fun `extractTopic combines subject and url when subject does not already contain it`() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Bài viết hay về Kotlin")
            putExtra(Intent.EXTRA_TEXT, "https://kotlinlang.org/docs/home.html")
        }

        assertEquals(
            "Bài viết hay về Kotlin — https://kotlinlang.org/docs/home.html",
            ShareLinkParser.extractTopic(intent),
        )
    }

    @Test
    fun `extractTopic rejects unsafe schemes and non-send intents`() {
        val jsIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "javascript:alert(1)")
        }
        assertNull(ShareLinkParser.extractTopic(jsIntent))

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            putExtra(Intent.EXTRA_TEXT, "https://example.com")
        }
        assertNull(ShareLinkParser.extractTopic(viewIntent))
    }

    @Test
    fun `extractTopic returns null for blank text`() {
        val emptyIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "   ")
        }
        assertNull(ShareLinkParser.extractTopic(emptyIntent))
    }
}
