package com.lttbdd.socialagent.data.imageinput

import android.content.ContentResolver
import androidx.core.net.toUri
import com.lttbdd.socialagent.core.model.ChatImage
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * File ảnh tạm của tính năng Nhập từ ảnh (Issue #59), nằm trong `cacheDir/image-input/<phiên>/`.
 *
 * - Ảnh chọn từ Photo Picker được xử lý ngay ([ImageInputProcessor]) rồi lưu bản JPEG đã thu nhỏ, đã xóa EXIF;
 *   ảnh gốc không bị sao chép. Nhờ vậy ảnh vẫn còn sau xoay màn hình hoặc khi tiến trình bị thu hồi, kể cả khi
 *   quyền đọc URI của Photo Picker đã hết.
 * - Ảnh chụp: ứng dụng camera ghi vào file `capture-*.jpg` qua [ImageInputFileProvider]; sau khi xử lý thì xóa
 *   file gốc (còn EXIF).
 * - Mỗi phiên Tạo bài một thư mục; màn hình xóa file sau khi đọc xong hoặc khi đóng. Mọi đường dẫn nhận vào đều
 *   phải nằm trong [rootDir] (chặn xóa/đọc file ngoài thư mục ảnh tạm).
 * - Không ghi log đường dẫn hay nội dung ảnh.
 */
class ImageInputFiles(
    private val rootDir: File,
    private val resolver: ContentResolver,
    /** Tạo URI (FileProvider) cho file chụp; tách ra để test không phụ thuộc FileProvider. */
    private val uriForFile: (File) -> String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    /** Xử lý ảnh người dùng chọn ([uri] dạng `content://` của Photo Picker) và trả về đường dẫn file JPEG tạm. */
    suspend fun importPicked(sessionId: String, uri: String): String = withContext(ioDispatcher) {
        val dir = sessionDir(sessionId)
        val parsed = uri.toUri()
        val mimeType = try {
            resolver.getType(parsed)
        } catch (_: Exception) {
            null
        }
        val bytes = readSource {
            ImageInputProcessor.process(
                open = { resolver.openInputStream(parsed) ?: throw FileNotFoundException() },
                declaredMimeType = mimeType,
            )
        }
        writeImage(dir, bytes)
    }

    /** Tạo file rỗng cho ứng dụng camera ghi ảnh vào. */
    suspend fun createCaptureTarget(sessionId: String): CaptureTarget = withContext(ioDispatcher) {
        val dir = sessionDir(sessionId)
        try {
            dir.mkdirs()
            val file = File(dir, "$CAPTURE_PREFIX${UUID.randomUUID()}$IMAGE_SUFFIX")
            if (!file.createNewFile()) throw IOException()
            CaptureTarget(path = file.path, uri = uriForFile(file))
        } catch (_: IOException) {
            throw ImageImportException(ImageImportFailure.STORAGE)
        } catch (_: SecurityException) {
            throw ImageImportException(ImageImportFailure.STORAGE)
        } catch (_: IllegalArgumentException) {
            throw ImageImportException(ImageImportFailure.STORAGE)
        }
    }

    /** Xử lý ảnh vừa chụp vào [capturePath] rồi xóa file chụp gốc (dù xử lý thành công hay lỗi). */
    suspend fun importCaptured(sessionId: String, capturePath: String): String = withContext(ioDispatcher) {
        val dir = sessionDir(sessionId)
        val capture = File(capturePath)
        if (!isInside(capture, dir) || !capture.name.startsWith(CAPTURE_PREFIX)) {
            throw ImageImportException(ImageImportFailure.UNREADABLE)
        }
        try {
            if (!capture.isFile || capture.length() == 0L) throw ImageImportException(ImageImportFailure.UNREADABLE)
            val bytes = readSource {
                ImageInputProcessor.process(open = { capture.inputStream() }, declaredMimeType = "image/jpeg")
            }
            writeImage(dir, bytes)
        } finally {
            capture.delete()
        }
    }

    /** Xóa các file ảnh tạm; bỏ qua đường dẫn ngoài thư mục ảnh tạm. */
    suspend fun delete(paths: List<String>) = withContext(ioDispatcher) {
        paths.map(::File).filter { isInside(it, rootDir) }.forEach { it.delete() }
    }

    /** Những đường dẫn trong [paths] còn file (giữ thứ tự). */
    suspend fun existing(paths: List<String>): List<String> = withContext(ioDispatcher) {
        paths.filter { path -> File(path).let { isInside(it, rootDir) && it.isFile } }
    }

    /**
     * Đọc ảnh tạm thành [ChatImage] để gửi cho AI. Thiếu file nào thì báo [ImageNotesFailure.IMAGES_MISSING]:
     * không gửi thiếu ảnh mà người dùng tưởng đã gửi.
     */
    suspend fun load(paths: List<String>): List<ChatImage> = withContext(ioDispatcher) {
        paths.map { path ->
            val file = File(path)
            val bytes = try {
                if (!isInside(file, rootDir) || !file.isFile) null else file.readBytes()
            } catch (_: IOException) {
                null
            }
            if (bytes == null || bytes.isEmpty()) throw ImageNotesException(ImageNotesFailure.IMAGES_MISSING)
            ChatImage(ImageInputProcessor.OUTPUT_MIME_TYPE, Base64.getEncoder().encodeToString(bytes))
        }
    }

    /** Xóa toàn bộ thư mục của một phiên. */
    suspend fun deleteSession(sessionId: String) {
        if (!isValidSessionId(sessionId)) return
        withContext(ioDispatcher) { File(rootDir, sessionId).deleteRecursively() }
    }

    /**
     * Xóa thư mục của các phiên khác [keep]: ảnh tạm còn sót khi tiến trình bị dừng đột ngột (không kịp dọn).
     * Màn Tạo bài chỉ có một phiên tại một thời điểm.
     */
    suspend fun pruneSessions(keep: String) = withContext(ioDispatcher) {
        rootDir.listFiles().orEmpty()
            .filter { it.name != keep }
            .forEach { it.deleteRecursively() }
    }

    private fun sessionDir(sessionId: String): File {
        require(isValidSessionId(sessionId)) { "Mã phiên ảnh không hợp lệ" }
        return File(rootDir, sessionId)
    }

    /** Lỗi mở/đọc nguồn ảnh là UNREADABLE; lỗi của chính ảnh do [ImageInputProcessor] báo. */
    private inline fun readSource(block: () -> ByteArray): ByteArray = try {
        block()
    } catch (error: ImageImportException) {
        throw error
    } catch (_: IOException) {
        throw ImageImportException(ImageImportFailure.UNREADABLE)
    } catch (_: SecurityException) {
        throw ImageImportException(ImageImportFailure.UNREADABLE)
    } catch (_: IllegalArgumentException) {
        throw ImageImportException(ImageImportFailure.UNREADABLE)
    }

    private fun writeImage(dir: File, bytes: ByteArray): String {
        val name = "$IMAGE_PREFIX${UUID.randomUUID()}"
        val temp = File(dir, "$name$TEMP_SUFFIX")
        val target = File(dir, "$name$IMAGE_SUFFIX")
        try {
            dir.mkdirs()
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) throw IOException()
            return target.path
        } catch (_: IOException) {
            temp.delete()
            throw ImageImportException(ImageImportFailure.STORAGE)
        } catch (_: SecurityException) {
            temp.delete()
            throw ImageImportException(ImageImportFailure.STORAGE)
        }
    }

    private fun isInside(file: File, dir: File): Boolean = try {
        val canonicalDir = dir.canonicalFile
        val canonical = file.canonicalFile
        canonical != canonicalDir && canonical.startsWith(canonicalDir)
    } catch (_: IOException) {
        false
    }

    private fun isValidSessionId(sessionId: String) = SESSION_ID.matches(sessionId)

    companion object {
        /** Tên thư mục trong `cacheDir`; trùng `path` trong `res/xml/image_input_paths.xml`. */
        const val DIRECTORY = "image-input"

        private const val IMAGE_PREFIX = "img-"
        private const val CAPTURE_PREFIX = "capture-"
        private const val IMAGE_SUFFIX = ".jpg"
        private const val TEMP_SUFFIX = ".tmp"
        private val SESSION_ID = Regex("[A-Za-z0-9-]{1,64}")
    }
}
