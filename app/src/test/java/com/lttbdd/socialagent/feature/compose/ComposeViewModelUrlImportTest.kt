package com.lttbdd.socialagent.feature.compose

import androidx.lifecycle.SavedStateHandle
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.SourceArticle
import com.lttbdd.socialagent.data.source.ArticleFetchException
import com.lttbdd.socialagent.data.source.ArticleFetchFailure
import com.lttbdd.socialagent.data.imageinput.FakeImageImportRepository
import com.lttbdd.socialagent.data.source.FakeSourceArticleRepository
import com.lttbdd.socialagent.data.source.SourceBriefIds
import com.lttbdd.socialagent.data.source.sampleSourceArticle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Luồng Nhập từ URL trên màn Tạo bài (Issue #58). Repository giả, không gọi mạng. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposeViewModelUrlImportTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var savedStateHandle: SavedStateHandle
    private lateinit var repository: FakeSourceArticleRepository
    private lateinit var viewModel: ComposeViewModel

    private val url = "https://example.com/bai-viet"
    private val article = sampleSourceArticle(url = "https://example.com/bai-viet-canonical")

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        savedStateHandle = SavedStateHandle()
        repository = FakeSourceArticleRepository(nextArticle = article)
        viewModel = ComposeViewModel(savedStateHandle, repository, FakeImageImportRepository())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val urlImport get() = viewModel.uiState.value.urlImport
    private val form get() = viewModel.uiState.value.formState

    private fun fillOtherFields() {
        viewModel.onGoalChanged("Chia sẻ kiến thức")
        viewModel.onAudienceChanged("Lập trình viên")
        viewModel.onToneChanged("friendly")
        viewModel.onChannelToggled(ChannelType.FACEBOOK, true)
        viewModel.onChannelToggled(ChannelType.LINKEDIN, true)
    }

    private fun TestScope.readArticle(input: String = url) {
        viewModel.onUrlImportToggled(true)
        viewModel.onUrlChanged(input)
        viewModel.onReadArticle()
        advanceUntilIdle()
    }

    @Test
    fun `URL sai định dạng hoặc không phải http https báo lỗi ngay, không gửi request`() = runTest(dispatcher) {
        viewModel.onUrlImportToggled(true)
        listOf("", "example.com/bai-viet", "ftp://example.com/a", "javascript:alert(1)").forEach { input ->
            viewModel.onUrlChanged(input)
            viewModel.onReadArticle()
            advanceUntilIdle()
            assertEquals(input, R.string.compose_url_error_invalid, urlImport.urlError)
            assertEquals(UrlImportStatus.Idle, urlImport.status)
        }
        assertTrue(repository.readUrls.isEmpty())

        viewModel.onUrlChanged("$url ")
        assertNull("Sửa URL thì bỏ lỗi cũ", urlImport.urlError)
    }

    @Test
    fun `đọc bài - đang tải rồi hiện bản xem trước, Topic được điền bằng tiêu đề, trường khác giữ nguyên`() =
        runTest(dispatcher) {
            fillOtherFields()
            viewModel.onUrlImportToggled(true)
            viewModel.onUrlChanged("  $url  ")

            viewModel.onReadArticle()
            assertEquals(UrlImportStatus.Loading, urlImport.status)
            advanceUntilIdle()

            assertEquals(listOf(url), repository.readUrls)
            val preview = urlImport.status as UrlImportStatus.Preview
            assertEquals(url, preview.requestedUrl)
            assertEquals(article.url, preview.sourceUrl)
            assertEquals(article.title, preview.title)
            assertEquals(article.siteName, preview.siteName)
            assertEquals(SourcePreviewExcerpt.of(article.text), preview.excerpt)
            assertEquals(article.title, form.topic)
            assertEquals("Chia sẻ kiến thức", form.goal)
            assertEquals("Lập trình viên", form.audience)
            assertEquals("friendly", form.tone)
            assertEquals(setOf(ChannelType.FACEBOOK, ChannelType.LINKEDIN), form.selectedChannels)
            assertTrue(form.isFormValid)
        }

    @Test
    fun `Topic người dùng tự gõ được giữ, Topic chỉ là link chia sẻ thì được thay bằng tiêu đề`() =
        runTest(dispatcher) {
            viewModel.onTopicChanged("Chủ đề tôi tự đặt")
            readArticle()
            assertEquals("Chủ đề tôi tự đặt", form.topic)

            val shared = ComposeViewModel(
                SavedStateHandle(),
                FakeSourceArticleRepository(nextArticle = article),
                FakeImageImportRepository(),
            )
            shared.onSharedTopicReceived("Bài hay — $url")
            shared.onUrlImportToggled(true)
            shared.onUrlChanged(url)
            shared.onReadArticle()
            advanceUntilIdle()
            assertEquals(article.title, shared.uiState.value.formState.topic)
        }

    /** Màn Tạo bài mới, điền Topic bằng [fill] rồi đọc [url]; trả về Topic sau khi đọc. */
    private fun TestScope.topicAfterReading(fill: ComposeViewModel.() -> Unit): String {
        val fresh = ComposeViewModel(
            SavedStateHandle(),
            FakeSourceArticleRepository(nextArticle = article),
            FakeImageImportRepository(),
        )
        fresh.fill()
        fresh.onUrlImportToggled(true)
        fresh.onUrlChanged(url)
        fresh.onReadArticle()
        advanceUntilIdle()
        assertTrue(fresh.uiState.value.urlImport.status is UrlImportStatus.Preview)
        return fresh.uiState.value.formState.topic
    }

    @Test
    fun `Topic đúng bằng link đang đọc (dán link vào ô Topic) thì được thay bằng tiêu đề`() = runTest(dispatcher) {
        assertEquals(article.title, topicAfterReading { onTopicChanged(url) })
        assertEquals(article.title, topicAfterReading { onTopicChanged("  $url \n") })
        assertEquals(article.title, topicAfterReading { onSharedTopicReceived(url) })
    }

    @Test
    fun `Topic tự gõ có chứa link kèm mô tả thì giữ nguyên, không mất nội dung người dùng`() = runTest(dispatcher) {
        val typed = "Phân tích bài viết này và nêu 3 điểm đáng chú ý: $url"
        assertEquals(typed, topicAfterReading { onTopicChanged(typed) })

        // Gõ tay đúng đoạn chữ giống nội dung chia sẻ cũng không bị coi là chia sẻ.
        assertEquals("Bài hay — $url", topicAfterReading { onTopicChanged("Bài hay — $url") })
    }

    @Test
    fun `đoạn chia sẻ đã bị người dùng sửa, hoặc không chứa link đang đọc, thì giữ nguyên`() = runTest(dispatcher) {
        val edited = "Bài hay — $url. Tóm tắt giúp mình phần kết luận"
        assertEquals(
            edited,
            topicAfterReading {
                onSharedTopicReceived("Bài hay — $url")
                onTopicChanged(edited)
            },
        )

        // Chia sẻ một đoạn văn (không phải link của bài đang đọc) là nội dung người dùng chọn, không được thay.
        val sharedText = "Ghi chú: AI agent cần người duyệt bài"
        assertEquals(sharedText, topicAfterReading { onSharedTopicReceived(sharedText) })
        assertEquals(
            "Xem https://example.com/bai-khac",
            topicAfterReading { onSharedTopicReceived("Xem https://example.com/bai-khac") },
        )
    }

    @Test
    fun `đọc bài khác thì thay tiêu đề đã điền tự động lần trước`() = runTest(dispatcher) {
        readArticle()
        assertEquals(article.title, form.topic)

        repository.nextArticle = sampleSourceArticle(title = "Bài thứ hai")
        viewModel.onUrlChanged("https://example.com/bai-2")
        viewModel.onReadArticle()
        advanceUntilIdle()

        assertEquals("Bài thứ hai", form.topic)
    }

    @Test
    fun `lỗi đọc bài hiện đúng lý do, giữ dữ liệu form, thử lại thì đọc được`() = runTest(dispatcher) {
        fillOtherFields()
        viewModel.onTopicChanged("Topic đã nhập")
        repository.nextError = ArticleFetchException(ArticleFetchFailure.HTTP_NOT_FOUND, 404)

        readArticle()

        assertEquals(UrlImportStatus.Error(ArticleFetchFailure.HTTP_NOT_FOUND, 404), urlImport.status)
        assertEquals("Topic đã nhập", form.topic)
        assertEquals("Chia sẻ kiến thức", form.goal)
        assertEquals(url, urlImport.url)

        repository.nextError = null
        viewModel.onReadArticle()
        advanceUntilIdle()

        assertTrue(urlImport.status is UrlImportStatus.Preview)
        assertEquals(listOf(url, url), repository.readUrls)
    }

    @Test
    fun `lỗi không lường trước được đổi thành lỗi chung, không crash`() = runTest(dispatcher) {
        repository.nextError = IllegalStateException("chi tiết nội bộ")
        readArticle()
        assertEquals(UrlImportStatus.Error(ArticleFetchFailure.UNKNOWN), urlImport.status)
    }

    @Test
    fun `huỷ khi đang đọc thì dừng request, về trạng thái chờ và giữ URL`() = runTest(dispatcher) {
        val gate = CompletableDeferred<SourceArticle>()
        repository.gate = gate
        readArticle()
        assertTrue(urlImport.isLoading)

        viewModel.onCancelReadArticle()
        advanceUntilIdle()

        assertEquals(UrlImportStatus.Idle, urlImport.status)
        assertEquals(1, repository.cancelledReads)
        assertEquals(url, urlImport.url)
        gate.complete(article)
        advanceUntilIdle()
        assertEquals("Kết quả đến muộn không được hiện", UrlImportStatus.Idle, urlImport.status)
    }

    @Test
    fun `đang đọc thì không cho đọc lặp và không cho bấm Tiếp tục`() = runTest(dispatcher) {
        fillOtherFields()
        viewModel.onTopicChanged("Topic")
        repository.gate = CompletableDeferred()
        readArticle()

        viewModel.onReadArticle()
        viewModel.onSubmit()
        advanceUntilIdle()

        assertEquals(1, repository.readUrls.size)
        assertFalse(viewModel.uiState.value.isSubmitting)
        assertNull(viewModel.uiState.value.submittedBrief)
    }

    @Test
    fun `tắt Nhập từ URL khi đang đọc thì huỷ lượt đọc`() = runTest(dispatcher) {
        repository.gate = CompletableDeferred()
        readArticle()

        viewModel.onUrlImportToggled(false)
        advanceUntilIdle()

        assertFalse(urlImport.isEnabled)
        assertEquals(UrlImportStatus.Idle, urlImport.status)
        assertEquals(1, repository.cancelledReads)
    }

    @Test
    fun `sửa URL sau khi đã xem trước thì bỏ bản xem trước cũ`() = runTest(dispatcher) {
        readArticle()
        viewModel.onUrlChanged("$url ")
        assertTrue("Chỉ khác khoảng trắng thì giữ bản xem trước", urlImport.status is UrlImportStatus.Preview)

        viewModel.onUrlChanged("https://example.com/khac")
        assertEquals(UrlImportStatus.Idle, urlImport.status)
    }

    @Test
    fun `bấm Tiếp tục - brief mang bài nguồn và bài được lưu theo brief id, không qua Bundle`() =
        runTest(dispatcher) {
            fillOtherFields()
            readArticle()

            viewModel.onSubmit()
            assertTrue(viewModel.uiState.value.isSubmitting)
            val event = viewModel.events.first() as ComposeEvent.BriefSubmitted
            advanceUntilIdle()

            assertEquals(article, event.brief.source)
            assertEquals(article, repository.saved[event.brief.id])
            assertEquals(event.brief, viewModel.uiState.value.submittedBrief)
            assertTrue("Id brief cho agent biết cần bài nguồn", SourceBriefIds.requiresSource(event.brief.id))
        }

    @Test
    fun `tắt Nhập từ URL thì brief không mang bài nguồn dù đã có bản xem trước`() = runTest(dispatcher) {
        fillOtherFields()
        readArticle()
        viewModel.onUrlImportToggled(false)

        viewModel.onSubmit()
        val event = viewModel.events.first() as ComposeEvent.BriefSubmitted

        assertNull(event.brief.source)
        assertFalse(repository.saved.containsKey(event.brief.id))
        assertFalse(SourceBriefIds.requiresSource(event.brief.id))
    }

    @Test
    fun `bật Nhập từ URL nhưng chưa đọc bài thì không gửi brief và nhắc đọc bài`() = runTest(dispatcher) {
        fillOtherFields()
        viewModel.onTopicChanged("Topic hợp lệ")
        viewModel.onUrlImportToggled(true)
        viewModel.onUrlChanged(url)

        viewModel.onSubmit()
        advanceUntilIdle()

        assertEquals(UrlImportStatus.Idle, urlImport.status)
        assertEquals(R.string.compose_url_error_read_first, urlImport.urlError)
        assertFalse(viewModel.uiState.value.isSubmitting)
        assertNull(viewModel.uiState.value.submittedBrief)
        assertTrue(repository.saved.isEmpty())
        assertNull("Không phát BriefSubmitted", withTimeoutOrNull(1_000) { viewModel.events.first() })
    }

    @Test
    fun `đọc bài lỗi thì không gửi brief, vẫn giữ lỗi đọc bài để thử lại`() = runTest(dispatcher) {
        fillOtherFields()
        viewModel.onTopicChanged("Topic hợp lệ")
        repository.nextError = ArticleFetchException(ArticleFetchFailure.NO_CONTENT)
        readArticle()

        viewModel.onSubmit()
        advanceUntilIdle()

        assertEquals(UrlImportStatus.Error(ArticleFetchFailure.NO_CONTENT), urlImport.status)
        assertEquals(R.string.compose_url_error_read_first, urlImport.urlError)
        assertNull(viewModel.uiState.value.submittedBrief)
        assertNull("Không phát BriefSubmitted", withTimeoutOrNull(1_000) { viewModel.events.first() })
    }

    @Test
    fun `URL đã đổi sau khi xem trước thì phải đọc lại mới tiếp tục được`() = runTest(dispatcher) {
        fillOtherFields()
        readArticle()
        viewModel.onUrlChanged("https://example.com/bai-khac")

        viewModel.onSubmit()
        advanceUntilIdle()

        assertEquals(R.string.compose_url_error_read_first, urlImport.urlError)
        assertNull(viewModel.uiState.value.submittedBrief)
    }

    @Test
    fun `đọc bài lỗi rồi tắt Nhập từ URL thì tiếp tục bằng topic nhập tay, không kèm bài nguồn`() =
        runTest(dispatcher) {
            fillOtherFields()
            viewModel.onTopicChanged("Topic nhập tay")
            repository.nextError = ArticleFetchException(ArticleFetchFailure.NO_CONTENT)
            readArticle()
            viewModel.onSubmit()
            assertEquals(R.string.compose_url_error_read_first, urlImport.urlError)

            viewModel.onUrlImportToggled(false)
            assertNull("Tắt Nhập từ URL thì bỏ lỗi ở ô URL", urlImport.urlError)
            viewModel.onSubmit()
            val event = viewModel.events.first() as ComposeEvent.BriefSubmitted

            assertEquals("Topic nhập tay", event.brief.topic)
            assertNull(event.brief.source)
            assertFalse(SourceBriefIds.requiresSource(event.brief.id))
        }

    @Test
    fun `khôi phục tiến trình - giữ URL và bản xem trước, Tiếp tục vẫn kèm bài nguồn`() = runTest(dispatcher) {
        fillOtherFields()
        readArticle()
        val before = urlImport

        // Mô phỏng process death: ViewModel mới, cùng SavedStateHandle, repository còn bài trong cache.
        val restored = ComposeViewModel(savedStateHandle, repository, FakeImageImportRepository())
        advanceUntilIdle()

        assertEquals(before, restored.uiState.value.urlImport)
        assertEquals(article.title, restored.uiState.value.formState.topic)

        restored.onSubmit()
        val event = restored.events.first() as ComposeEvent.BriefSubmitted
        assertEquals(article, event.brief.source)
    }

    @Test
    fun `khôi phục tiến trình khi cache bài đã bị dọn - bỏ bản xem trước, giữ URL, nhắc đọc lại`() =
        runTest(dispatcher) {
            readArticle()

            val restored = ComposeViewModel(
                savedStateHandle,
                FakeSourceArticleRepository(),
                FakeImageImportRepository(),
            )
            advanceUntilIdle()

            val restoredImport = restored.uiState.value.urlImport
            assertEquals(UrlImportStatus.Idle, restoredImport.status)
            assertEquals(R.string.compose_url_error_expired, restoredImport.urlError)
            assertEquals(url, restoredImport.url)
            assertTrue(restoredImport.isEnabled)
        }

    @Test
    fun `SavedStateHandle chỉ giữ chuỗi ngắn, không giữ nội dung bài`() = runTest(dispatcher) {
        readArticle(url)
        savedStateHandle.keys().forEach { key ->
            val value = savedStateHandle.get<Any>(key)
            assertFalse("$key không được chứa nội dung bài", value is String && value == article.text)
            assertTrue("$key quá dài", value !is String || value.length <= SourcePreviewExcerpt.MAX_CHARS + 100)
        }
    }
}
