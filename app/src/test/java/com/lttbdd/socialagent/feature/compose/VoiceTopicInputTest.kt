package com.lttbdd.socialagent.feature.compose

import android.app.Application
import android.speech.RecognizerIntent
import com.lttbdd.socialagent.core.model.ContentLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class VoiceTopicInputTest {

    @Test
    fun `languageTagFor maps VI to vi-VN and EN to en-US`() {
        assertEquals("vi-VN", VoiceTopicInput.languageTagFor(ContentLanguage.VI))
        assertEquals("en-US", VoiceTopicInput.languageTagFor(ContentLanguage.EN))
    }

    @Test
    fun `createRecognizerIntent sets free-form speech extras matching selected language`() {
        val viIntent = VoiceTopicInput.createRecognizerIntent(
            language = ContentLanguage.VI,
            prompt = "Hãy nói chủ đề",
        )
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, viIntent.action)
        assertEquals(
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            viIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL),
        )
        assertEquals("vi-VN", viIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertEquals("vi-VN", viIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE))
        assertTrue(viIntent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false))
        assertEquals("Hãy nói chủ đề", viIntent.getStringExtra(RecognizerIntent.EXTRA_PROMPT))

        val enIntent = VoiceTopicInput.createRecognizerIntent(
            language = ContentLanguage.EN,
            prompt = "Speak your topic",
        )
        assertEquals("en-US", enIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertEquals("en-US", enIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE))
        assertTrue(enIntent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false))
        assertEquals("Speak your topic", enIntent.getStringExtra(RecognizerIntent.EXTRA_PROMPT))
    }

    @Test
    fun `extractBestTranscript returns first non-blank trimmed entry`() {
        val results = listOf("   ", "", "  Ra mắt sản phẩm AI  ", "Phản hồi phụ")
        assertEquals("Ra mắt sản phẩm AI", VoiceTopicInput.extractBestTranscript(results))
    }

    @Test
    fun `extractBestTranscript returns null when list is null, empty, or blank`() {
        assertNull(VoiceTopicInput.extractBestTranscript(null))
        assertNull(VoiceTopicInput.extractBestTranscript(emptyList()))
        assertNull(VoiceTopicInput.extractBestTranscript(listOf("", "   ", "\n\t")))
    }

    @Test
    fun `mergeTopicText fills empty or whitespace-only topic with trimmed transcript`() {
        assertEquals("Xu hướng AI 2026", VoiceTopicInput.mergeTopicText("", "  Xu hướng AI 2026  "))
        assertEquals("Xu hướng AI 2026", VoiceTopicInput.mergeTopicText("   ", "Xu hướng AI 2026"))
    }

    @Test
    fun `mergeTopicText appends to existing topic with single space separator`() {
        assertEquals(
            "Ra mắt sản phẩm cho nhà phát triển Android",
            VoiceTopicInput.mergeTopicText("Ra mắt sản phẩm", "cho nhà phát triển Android"),
        )
        assertEquals(
            "Ra mắt sản phẩm cho nhà phát triển Android",
            VoiceTopicInput.mergeTopicText("Ra mắt sản phẩm   ", "  cho nhà phát triển Android  "),
        )
    }

    @Test
    fun `mergeTopicText keeps current topic unchanged when transcript is null or blank`() {
        assertEquals("Chủ đề ban đầu", VoiceTopicInput.mergeTopicText("Chủ đề ban đầu", null))
        assertEquals("Chủ đề ban đầu", VoiceTopicInput.mergeTopicText("Chủ đề ban đầu", ""))
        assertEquals("Chủ đề ban đầu", VoiceTopicInput.mergeTopicText("Chủ đề ban đầu", "   "))
        assertEquals("", VoiceTopicInput.mergeTopicText("", "   "))
    }
}
