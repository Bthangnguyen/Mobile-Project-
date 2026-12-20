package com.lttbdd.socialagent.data.imageinput

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.LlmProvider
import com.lttbdd.socialagent.core.model.TokenUsage
import com.lttbdd.socialagent.data.ai.ChatImageRules
import com.lttbdd.socialagent.data.ai.LlmConfigurationSource
import com.lttbdd.socialagent.data.ai.LlmModelConfiguration
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** File ảnh tạm và repository Nhập từ ảnh (Issue #59). LLM giả, không gọi mạng. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageInputFilesTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val session = "11111111-2222-3333-4444-555555555555"

    private lateinit var root: File

    private fun TestScope.files(): ImageInputFiles {
        root = File(temp.root, "image-input")
        return ImageInputFiles(
            rootDir = root,
            resolver = context.contentResolver,
            uriForFile = { file -> "content://test.image-input/${file.name}" },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
    }

    @Test
    fun `ảnh chọn được lưu thành JPEG đã thu nhỏ trong thư mục phiên, ảnh gốc giữ nguyên`() = runTest {
        val files = files()
        val source = photo("picked.jpg", 3000, 2000, exif = true)
        val sourceBytes = source.readBytes()

        val path = files.importPicked(session, Uri.fromFile(source).toString())

        val output = File(path)
        assertEquals(File(root, session).canonicalFile, output.parentFile!!.canonicalFile)
        assertTrue(output.name.endsWith(".jpg"))
        assertEquals(1600 to 1067, output.size())
        assertEquals(null, ExifInterface(output).latLong)
        assertTrue(sourceBytes.contentEquals(source.readBytes()))
    }

    @Test
    fun `không mở được ảnh hoặc tệp không phải ảnh thì báo lỗi rõ ràng`() = runTest {
        val files = files()
        expectImportFailure(ImageImportFailure.UNREADABLE) {
            files.importPicked(session, Uri.fromFile(File(temp.root, "khong-co.jpg")).toString())
        }
        val text = temp.newFile("ghi-chu.txt").apply { writeText("không phải ảnh") }
        expectImportFailure(ImageImportFailure.UNSUPPORTED_FORMAT) {
            files.importPicked(session, Uri.fromFile(text).toString())
        }
        assertTrue(File(root, session).listFiles().orEmpty().none { it.name.endsWith(".jpg") })
    }

    @Test
    fun `ảnh chụp được xử lý rồi xóa file chụp gốc còn EXIF`() = runTest {
        val files = files()
        val target = files.createCaptureTarget(session)
        assertTrue(target.uri.startsWith("content://test.image-input/capture-"))
        File(target.path).writeBytes(photo("camera.jpg", 2000, 1500, exif = true).readBytes())

        val path = files.importCaptured(session, target.path)

        assertFalse(File(target.path).exists())
        assertEquals(null, ExifInterface(File(path)).latLong)
    }

    @Test
    fun `hủy chụp hoặc ảnh chụp rỗng thì báo lỗi và vẫn xóa file chụp`() = runTest {
        val files = files()
        val target = files.createCaptureTarget(session)

        expectImportFailure(ImageImportFailure.UNREADABLE) { files.importCaptured(session, target.path) }
        assertFalse(File(target.path).exists())
    }

    @Test
    fun `không đọc, không xóa file nằm ngoài thư mục ảnh tạm`() = runTest {
        val files = files()
        val outside = temp.newFile("capture-ngoai.jpg").apply { writeBytes(photo("x.jpg", 100, 100).readBytes()) }

        expectImportFailure(ImageImportFailure.UNREADABLE) { files.importCaptured(session, outside.path) }
        files.delete(listOf(outside.path, File(root, "../capture-ngoai.jpg").path))

        assertTrue(outside.exists())
        try {
            files.importPicked("../ngoai", Uri.fromFile(outside).toString())
            fail("Mã phiên có ký tự đường dẫn phải bị từ chối")
        } catch (_: IllegalArgumentException) {
            // Đúng.
        }
    }

    @Test
    fun `đọc ảnh tạm thành ChatImage hợp lệ theo hợp đồng #141`() = runTest {
        val files = files()
        val paths = (1..3).map { files.importPicked(session, Uri.fromFile(photo("p$it.jpg", 1200, 900)).toString()) }

        val images = files.load(paths)

        assertEquals(3, images.size)
        assertTrue(images.all { it.mimeType == "image/jpeg" })
        assertTrue(ChatImageRules.isValid(ImageNotesPrompt.request(images)))
    }

    @Test
    fun `thiếu file ảnh tạm thì báo ảnh không còn, không gửi thiếu ảnh`() = runTest {
        val files = files()
        val path = files.importPicked(session, Uri.fromFile(photo("p.jpg", 400, 300)).toString())
        File(path).delete()

        try {
            files.load(listOf(path))
            fail("Phải báo ảnh không còn")
        } catch (error: ImageNotesException) {
            assertEquals(ImageNotesFailure.IMAGES_MISSING, error.failure)
        }
        assertEquals(emptyList<String>(), files.existing(listOf(path)))
    }

    @Test
    fun `dọn phiên cũ còn sót và xóa thư mục phiên khi đóng màn hình`() = runTest {
        val files = files()
        val kept = files.importPicked(session, Uri.fromFile(photo("a.jpg", 300, 200)).toString())
        val oldDir = File(root, "phien-cu").apply { mkdirs() }
        File(oldDir, "img-1.jpg").writeText("x")

        files.pruneSessions(keep = session)

        assertFalse(oldDir.exists())
        assertTrue(File(kept).exists())

        files.deleteSession(session)
        assertFalse(File(root, session).exists())
    }

    @Test
    fun `repository kiểm tra model trước, không đọc file và không gọi AI khi model không đọc được ảnh`() = runTest {
        val files = files()
        val llm = CountingLlm()
        val repository = repository(files, llm, LlmModelConfiguration(LlmProvider.OPENAI, "gpt-image-1"))

        try {
            repository.read(listOf(File(root, "$session/img-khong-co.jpg").path))
            fail("Phải báo model không đọc được ảnh")
        } catch (error: ImageNotesException) {
            assertEquals(ImageNotesFailure.MODEL_UNSUPPORTED, error.failure)
        }
        assertEquals(0, llm.calls)
    }

    @Test
    fun `repository đọc tất cả ảnh trong một lượt gọi AI`() = runTest {
        val files = files()
        val llm = CountingLlm()
        val repository = repository(files, llm)
        val paths = (1..2).map { files.importPicked(session, Uri.fromFile(photo("r$it.jpg", 800, 600)).toString()) }

        val notes = repository.read(paths)

        assertEquals("Slide", notes.title)
        assertEquals(1, llm.calls)
        assertEquals(2, llm.lastImageCount)
    }

    @Test
    fun `repository báo ảnh không còn mà không gọi AI`() = runTest {
        val files = files()
        val llm = CountingLlm()

        try {
            repository(files, llm).read(listOf(File(root, "$session/img-mat.jpg").path))
            fail("Phải báo ảnh không còn")
        } catch (error: ImageNotesException) {
            assertEquals(ImageNotesFailure.IMAGES_MISSING, error.failure)
        }
        assertEquals(0, llm.calls)
    }

    @Test
    fun `releaseSession xóa ảnh tạm của phiên ở nền`() = runTest {
        val files = files()
        files.importPicked(session, Uri.fromFile(photo("z.jpg", 300, 200)).toString())

        repository(files, CountingLlm()).releaseSession(session)
        advanceUntilIdle()

        assertFalse(File(root, session).exists())
    }

    private fun TestScope.repository(
        files: ImageInputFiles,
        llm: LlmClient,
        configuration: LlmModelConfiguration = LlmModelConfiguration(LlmProvider.GEMINI, "gemini-2.5-flash"),
    ) = DefaultImageImportRepository(
        files = files,
        reader = ImageNotesReader(llm, LlmConfigurationSource { configuration }),
        cleanupScope = this,
    )

    private class CountingLlm : LlmClient {
        var calls = 0
        var lastImageCount = 0

        override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
            calls++
            lastImageCount = request.messages.sumOf { it.images.size }
            emit(ChatChunk("""{"title": "Slide", "keyPoints": ["Ý một"]}"""))
            emit(ChatChunk("", TokenUsage(1, 1, 0.0)))
        }

        override suspend fun classifyComment(comment: Comment): CommentCategory = error("Không dùng")

        override suspend fun draftReply(comment: Comment, postText: String): String = error("Không dùng")
    }

    private suspend fun expectImportFailure(failure: ImageImportFailure, block: suspend () -> Unit) {
        try {
            block()
            fail("Phải báo $failure")
        } catch (error: ImageImportException) {
            assertEquals(failure, error.failure)
        }
    }

    private fun photo(name: String, width: Int, height: Int, exif: Boolean = false): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        val file = File(temp.newFolder(), name)
        file.writeBytes(ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray())
        if (exif) {
            ExifInterface(file).apply {
                setLatLong(21.0285, 105.8542)
                setAttribute(ExifInterface.TAG_MAKE, "TestMaker")
                saveAttributes()
            }
        }
        return file
    }

    private fun File.size(): Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        return bounds.outWidth to bounds.outHeight
    }
}
