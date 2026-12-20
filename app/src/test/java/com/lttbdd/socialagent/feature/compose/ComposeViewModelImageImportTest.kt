package com.lttbdd.socialagent.feature.compose

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.SourceKind
import com.lttbdd.socialagent.data.imageinput.FakeImageImportRepository
import com.lttbdd.socialagent.data.imageinput.ImageImportFailure
import com.lttbdd.socialagent.data.imageinput.ImageNotes
import com.lttbdd.socialagent.data.imageinput.ImageNotesException
import com.lttbdd.socialagent.data.imageinput.ImageNotesFailure
import com.lttbdd.socialagent.data.source.FakeSourceArticleRepository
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Luồng Nhập từ ảnh trên màn Tạo bài (Issue #59). Repository giả: không đụng file, không gọi AI. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposeViewModelImageImportTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var savedStateHandle: SavedStateHandle
    private lateinit var sources: FakeSourceArticleRepository
    private lateinit var images: FakeImageImportRepository
    private lateinit var viewModel: ComposeViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        savedStateHandle = SavedStateHandle()
        sources = FakeSourceArticleRepository()
        images = FakeImageImportRepository()
        viewModel = ComposeViewModel(savedStateHandle, sources, images)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val imageImport get() = viewModel.uiState.value.imageImport
    private val form get() = viewModel.uiState.value.formState

    private fun fillOtherFields() {
        viewModel.onGoalChanged("Chia sẻ kế hoạch")
        viewModel.onAudienceChanged("Khách hàng")
        viewModel.onToneChanged("friendly")
        viewModel.onChannelToggled(ChannelType.FACEBOOK, true)
    }

    private fun TestScope.pick(vararg uris: String) {
        viewModel.onImagesPicked(uris.toList())
        advanceUntilIdle()
    }

    private fun TestScope.pickAndRead(count: Int = 2) {
        viewModel.onImageImportToggled(true)
        pick(*Array(count) { "content://picker/$it" })
        viewModel.onReadImages()
        advanceUntilIdle()
    }

    @Test
    fun `bật Nhập từ ảnh tắt Nhập từ URL và ngược lại`() = runTest(dispatcher) {
        viewModel.onUrlImportToggled(true)
        viewModel.onImageImportToggled(true)

        assertTrue(imageImport.isEnabled)
        assertFalse(viewModel.uiState.value.urlImport.isEnabled)

        viewModel.onUrlImportToggled(true)

        assertTrue(viewModel.uiState.value.urlImport.isEnabled)
        assertFalse(imageImport.isEnabled)
    }

    @Test
    fun `chọn ảnh thì ảnh được chuẩn bị theo thứ tự và lưu đường dẫn để xoay màn hình không mất`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        images.importGate = CompletableDeferred()
        viewModel.onImagesPicked(listOf("content://picker/a", "content://picker/b"))
        advanceUntilIdle()

        assertEquals(2, imageImport.processingCount)
        assertTrue(imageImport.isBusy)
        assertFalse(imageImport.canRead)

        images.importGate!!.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("content://picker/a", "content://picker/b"), images.pickedUris)
        assertEquals(2, imageImport.images.size)
        assertEquals(0, imageImport.processingCount)
        assertEquals(imageImport.images, savedStateHandle.get<List<String>>("compose_image_paths"))
        assertTrue(images.readCalls.isEmpty())
    }

    @Test
    fun `chọn quá 5 ảnh thì chỉ giữ 5 ảnh đầu và báo, đủ 5 ảnh thì không thêm được nữa`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        pick("u1", "u2", "u3")
        pick("u4", "u5", "u6", "u7")

        assertEquals(5, imageImport.images.size)
        assertEquals(listOf("u1", "u2", "u3", "u4", "u5"), images.pickedUris)
        assertEquals(R.string.compose_image_limit, imageImport.message)
        assertFalse(imageImport.canAddImages)

        pick("u8")
        viewModel.onTakePhotoRequested()
        advanceUntilIdle()

        assertEquals(5, imageImport.images.size)
        assertEquals(5, images.pickedUris.size)
    }

    @Test
    fun `ảnh hỏng hoặc sai định dạng báo lỗi rõ ràng, ảnh khác vẫn được thêm`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        images.importFailures["hong"] = ImageImportFailure.CORRUPT
        images.importFailures["pdf"] = ImageImportFailure.UNSUPPORTED_FORMAT

        pick("tot", "hong")
        assertEquals(R.string.compose_image_error_corrupt, imageImport.message)
        pick("pdf")
        assertEquals(R.string.compose_image_error_unsupported, imageImport.message)

        assertEquals(1, imageImport.images.size)
    }

    @Test
    fun `xóa một ảnh thì bỏ khỏi danh sách và xóa file tạm`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        pick("a", "b")
        val (first, second) = imageImport.images

        viewModel.onImageRemoved(first)
        advanceUntilIdle()

        assertEquals(listOf(second), imageImport.images)
        assertEquals(listOf(first), images.deleted)
        assertEquals(listOf(second), savedStateHandle.get<List<String>>("compose_image_paths"))
    }

    @Test
    fun `đọc ảnh gọi một lượt, xong thì hiện nội dung sửa được, điền Topic và xóa ảnh tạm`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        pick("a", "b")
        val paths = imageImport.images
        images.readGate = CompletableDeferred()

        viewModel.onReadImages()
        advanceUntilIdle()
        assertEquals(ImageReadStatus.Reading, imageImport.status)
        assertTrue(imageImport.isBusy)

        viewModel.onReadImages()
        advanceUntilIdle()
        assertEquals("Bấm lại khi đang đọc không gửi thêm request", 1, images.readCalls.size)

        images.readGate!!.complete(images.nextNotes)
        advanceUntilIdle()

        assertEquals(listOf(paths), images.readCalls)
        assertEquals(ImageReadStatus.Idle, imageImport.status)
        assertEquals("Kế hoạch quý 4\n• Mở thêm hai cửa hàng\n• Tuyển 5 nhân viên", imageImport.notes)
        assertEquals(2, imageImport.readImageCount)
        assertEquals("Kế hoạch quý 4", form.topic)
        assertTrue(imageImport.images.isEmpty())
        assertTrue(images.deleted.containsAll(paths))
        assertNull("Agent không tự chạy", viewModel.uiState.value.submittedBrief)
        assertFalse(viewModel.uiState.value.isSubmitting)
    }

    @Test
    fun `Topic người dùng đã tự gõ được giữ nguyên sau khi đọc ảnh`() = runTest(dispatcher) {
        viewModel.onTopicChanged("Topic tự gõ")
        pickAndRead()

        assertEquals("Topic tự gõ", form.topic)
        assertTrue(imageImport.notes!!.startsWith("Kế hoạch quý 4"))
    }

    @Test
    fun `hủy khi đang đọc thì dừng request và giữ ảnh để đọc lại`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        pick("a")
        images.readGate = CompletableDeferred()
        viewModel.onReadImages()
        advanceUntilIdle()

        viewModel.onCancelReadImages()
        advanceUntilIdle()

        assertEquals(1, images.cancelledReads)
        assertEquals(ImageReadStatus.Idle, imageImport.status)
        assertEquals(1, imageImport.images.size)
        assertNull(imageImport.notes)
        assertTrue(imageImport.canRead)
    }

    @Test
    fun `lỗi đọc ảnh hiện thông báo, thử lại gửi lượt mới và thành công`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        pick("a")
        images.nextReadError = ImageNotesException(ImageNotesFailure.INVALID_RESPONSE)

        viewModel.onReadImages()
        advanceUntilIdle()

        val status = imageImport.status as ImageReadStatus.Error
        assertEquals(ImageNotesFailure.INVALID_RESPONSE, status.failure)
        assertTrue(ImageImportMessages.canRetry(status.failure))
        assertEquals(1, imageImport.images.size)
        assertNull(imageImport.notes)

        images.nextReadError = null
        viewModel.onReadImages()
        advanceUntilIdle()

        assertEquals(2, images.readCalls.size)
        assertEquals(ImageReadStatus.Idle, imageImport.status)
        assertTrue(imageImport.notes != null)
    }

    @Test
    fun `ảnh không có chữ thì báo không tìm thấy nội dung`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        pick("a")
        images.nextReadError = ImageNotesException(ImageNotesFailure.NO_TEXT)

        viewModel.onReadImages()
        advanceUntilIdle()

        val status = imageImport.status as ImageReadStatus.Error
        assertEquals(R.string.compose_image_error_no_text, ImageImportMessages.readErrorRes(status.failure))
        assertNull(imageImport.notes)
        assertEquals("", form.topic)
    }

    @Test
    fun `model không đọc được ảnh thì báo và chỉ tới màn chọn model, không có Thử lại`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        pick("a")
        images.nextReadError = ImageNotesException(ImageNotesFailure.MODEL_UNSUPPORTED)

        viewModel.onReadImages()
        advanceUntilIdle()

        val failure = (imageImport.status as ImageReadStatus.Error).failure
        assertEquals(ImageNotesFailure.MODEL_UNSUPPORTED, failure)
        assertTrue(ImageImportMessages.opensModelSelection(failure))
        assertFalse(ImageImportMessages.canRetry(failure))
        assertEquals(R.string.compose_image_error_model_unsupported, ImageImportMessages.readErrorRes(failure))
    }

    @Test
    fun `ảnh tạm bị hệ thống xóa thì bỏ khỏi danh sách và nhờ chọn lại`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        pick("a", "b")
        val (gone, kept) = imageImport.images
        images.files -= gone
        images.nextReadError = ImageNotesException(ImageNotesFailure.IMAGES_MISSING)

        viewModel.onReadImages()
        advanceUntilIdle()

        assertEquals(listOf(kept), imageImport.images)
        assertEquals(ImageNotesFailure.IMAGES_MISSING, (imageImport.status as ImageReadStatus.Error).failure)
    }

    @Test
    fun `khôi phục sau khi tiến trình bị thu hồi thì giữ ảnh và nội dung, không gọi AI lại`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        pick("a", "b")
        val paths = imageImport.images
        images.files -= paths[1]

        val restored = ComposeViewModel(savedStateHandle, sources, images)
        assertEquals(paths, restored.uiState.value.imageImport.images)
        advanceUntilIdle()

        val state = restored.uiState.value.imageImport
        assertTrue(state.isEnabled)
        assertEquals(listOf(paths[0]), state.images)
        assertEquals(R.string.compose_image_error_images_missing, state.message)
        assertTrue(images.readCalls.isEmpty())
        val session = savedStateHandle.get<String>("compose_image_session")
        assertTrue(images.prunedKeep.all { it == session })
    }

    @Test
    fun `khôi phục giữ nội dung đã sửa và số ảnh đã đọc, không gọi AI lại`() = runTest(dispatcher) {
        pickAndRead(count = 3)
        viewModel.onImageNotesChanged("Tiêu đề đã sửa\n• Ý đã sửa")

        val restored = ComposeViewModel(savedStateHandle, sources, images)
        advanceUntilIdle()

        assertEquals("Tiêu đề đã sửa\n• Ý đã sửa", restored.uiState.value.imageImport.notes)
        assertEquals(3, restored.uiState.value.imageImport.readImageCount)
        assertEquals(ImageReadStatus.Idle, restored.uiState.value.imageImport.status)
        assertEquals(1, images.readCalls.size)
    }

    @Test
    fun `Tiếp tục gửi brief kèm nội dung đã sửa theo cơ chế tư liệu nguồn của #58`() = runTest(dispatcher) {
        fillOtherFields()
        pickAndRead(count = 2)
        viewModel.onImageNotesChanged("Kế hoạch quý 4 (đã sửa)\n• Mở thêm hai cửa hàng ở Đà Nẵng")

        viewModel.onSubmit()
        advanceUntilIdle()

        val event = viewModel.events.first() as ComposeEvent.BriefSubmitted
        val source = event.brief.source!!
        assertEquals(SourceKind.IMAGE_NOTES, source.kind)
        assertEquals("Kế hoạch quý 4 (đã sửa)\n• Mở thêm hai cửa hàng ở Đà Nẵng", source.text)
        assertEquals("Kế hoạch quý 4 (đã sửa)", source.title)
        assertEquals("", source.url)
        assertEquals(2, source.imageCount)
        assertEquals(source, sources.saved[event.brief.id])
        assertEquals("Kế hoạch quý 4", event.brief.topic)
    }

    @Test
    fun `đã chọn ảnh mà chưa đọc thì nhắc bấm Đọc ảnh, không gửi`() = runTest(dispatcher) {
        fillOtherFields()
        viewModel.onTopicChanged("Topic")
        viewModel.onImageImportToggled(true)
        pick("a")

        viewModel.onSubmit()
        advanceUntilIdle()

        assertEquals(R.string.compose_image_not_read, imageImport.message)
        assertNull(viewModel.uiState.value.submittedBrief)
    }

    @Test
    fun `xóa trống nội dung trích thì báo lỗi ở ô nội dung, không gửi`() = runTest(dispatcher) {
        fillOtherFields()
        pickAndRead()
        viewModel.onImageNotesChanged("   ")

        viewModel.onSubmit()
        advanceUntilIdle()

        assertEquals(R.string.compose_image_notes_empty, imageImport.notesError)
        assertNull(viewModel.uiState.value.submittedBrief)
    }

    @Test
    fun `đang đọc ảnh thì chưa gửi được brief`() = runTest(dispatcher) {
        fillOtherFields()
        viewModel.onTopicChanged("Topic")
        viewModel.onImageImportToggled(true)
        pick("a")
        images.readGate = CompletableDeferred()
        viewModel.onReadImages()
        advanceUntilIdle()

        viewModel.onSubmit()
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.submittedBrief)
        assertFalse(viewModel.uiState.value.isSubmitting)
    }

    @Test
    fun `bật Nhập từ ảnh nhưng không chọn ảnh thì gửi như topic thường`() = runTest(dispatcher) {
        fillOtherFields()
        viewModel.onTopicChanged("Topic thường")
        viewModel.onImageImportToggled(true)

        viewModel.onSubmit()
        advanceUntilIdle()

        val event = viewModel.events.first() as ComposeEvent.BriefSubmitted
        assertNull(event.brief.source)
    }

    @Test
    fun `chụp ảnh mở camera với file tạm, chụp xong thì xử lý như ảnh chọn`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)

        viewModel.onTakePhotoRequested()
        advanceUntilIdle()
        val event = viewModel.events.first() as ComposeEvent.LaunchCamera
        assertTrue(event.uri.startsWith("content://test.image-input/capture-"))

        viewModel.onPhotoCaptured(true)
        advanceUntilIdle()

        assertEquals(1, images.capturedPaths.size)
        assertEquals(1, imageImport.images.size)
        assertNull(savedStateHandle.get<String>("compose_image_pending_capture"))
    }

    @Test
    fun `hủy chụp thì xóa file chụp rỗng, máy không có camera thì báo`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        viewModel.onTakePhotoRequested()
        advanceUntilIdle()
        viewModel.events.first()

        viewModel.onPhotoCaptured(false)
        advanceUntilIdle()
        assertEquals(1, images.deleted.size)
        assertTrue(imageImport.images.isEmpty())

        viewModel.onTakePhotoRequested()
        advanceUntilIdle()
        viewModel.events.first()
        viewModel.onCameraUnavailable()
        advanceUntilIdle()

        assertEquals(2, images.deleted.size)
        assertEquals(R.string.compose_image_camera_unavailable, imageImport.message)
    }

    @Test
    fun `tắt Nhập từ ảnh khi đang đọc thì hủy lượt đọc`() = runTest(dispatcher) {
        viewModel.onImageImportToggled(true)
        pick("a")
        images.readGate = CompletableDeferred()
        viewModel.onReadImages()
        advanceUntilIdle()

        viewModel.onImageImportToggled(false)
        advanceUntilIdle()

        assertEquals(1, images.cancelledReads)
        assertFalse(imageImport.isReading)
    }

    @Test
    fun `màn Tạo bài đóng hẳn thì xóa toàn bộ ảnh tạm của phiên`() = runTest(dispatcher) {
        val store = ViewModelStore()
        val handle = SavedStateHandle()
        val factory = viewModelFactory { initializer { ComposeViewModel(handle, sources, images) } }
        ViewModelProvider.create(store, factory)[ComposeViewModel::class]
        advanceUntilIdle()

        store.clear()

        assertEquals(listOf(handle.get<String>("compose_image_session")), images.released)
    }

    @Test
    fun `số ảnh tối đa trùng giới hạn của hợp đồng #141`() {
        assertEquals(
            com.lttbdd.socialagent.data.ai.ChatImageRules.MAX_IMAGES,
            ImageImportUiState.MAX_IMAGES,
        )
    }

    @Test
    fun `nội dung trích hiển thị không dùng Markdown`() {
        val text = ImageNotes("Tiêu đề", listOf("Ý một", "Ý hai")).toEditableText()

        assertFalse(text.contains("**") || text.contains("#") || text.contains("- "))
    }
}
