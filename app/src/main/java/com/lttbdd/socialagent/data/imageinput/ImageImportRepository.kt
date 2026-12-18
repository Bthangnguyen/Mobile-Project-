package com.lttbdd.socialagent.data.imageinput

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Nhập topic từ ảnh (F3, Issue #59): chuẩn bị ảnh tạm và nhờ AI đọc chữ trong ảnh.
 * Màn Tạo bài giữ danh sách đường dẫn ảnh tạm theo một mã phiên ([sessionId]).
 */
interface ImageImportRepository {

    /** Xử lý một ảnh chọn từ Photo Picker. Ném [ImageImportException]. */
    suspend fun importPicked(sessionId: String, uri: String): String

    /** File cho ứng dụng camera ghi vào. Ném [ImageImportException]. */
    suspend fun createCaptureTarget(sessionId: String): CaptureTarget

    /** Xử lý ảnh vừa chụp và xóa file chụp gốc. Ném [ImageImportException]. */
    suspend fun importCaptured(sessionId: String, capturePath: String): String

    suspend fun delete(paths: List<String>)

    /** Những ảnh còn file, theo thứ tự (sau khi tiến trình được khôi phục). */
    suspend fun existing(paths: List<String>): List<String>

    /** Dọn ảnh tạm của các phiên cũ còn sót. */
    suspend fun pruneOtherSessions(keep: String)

    /** Xóa toàn bộ ảnh tạm của phiên khi màn hình đóng; chạy nền, không chờ. */
    fun releaseSession(sessionId: String)

    /**
     * Một lượt AI đọc tất cả ảnh. Kiểm tra model đọc được ảnh trước khi đọc file hay gửi request.
     * Ném [ImageNotesException].
     */
    suspend fun read(paths: List<String>): ImageNotes
}

class DefaultImageImportRepository(
    private val files: ImageInputFiles,
    private val reader: ImageNotesReader,
    /** Scope sống theo ứng dụng, để dọn file khi ViewModel đã bị hủy. */
    private val cleanupScope: CoroutineScope,
) : ImageImportRepository {

    override suspend fun importPicked(sessionId: String, uri: String): String = files.importPicked(sessionId, uri)

    override suspend fun createCaptureTarget(sessionId: String): CaptureTarget = files.createCaptureTarget(sessionId)

    override suspend fun importCaptured(sessionId: String, capturePath: String): String =
        files.importCaptured(sessionId, capturePath)

    override suspend fun delete(paths: List<String>) = files.delete(paths)

    override suspend fun existing(paths: List<String>): List<String> = files.existing(paths)

    override suspend fun pruneOtherSessions(keep: String) = files.pruneSessions(keep)

    override fun releaseSession(sessionId: String) {
        cleanupScope.launch {
            try {
                files.deleteSession(sessionId)
            } catch (_: Exception) {
                // Dọn thất bại thì lần mở màn Tạo bài sau sẽ dọn lại (pruneOtherSessions).
            }
        }
    }

    override suspend fun read(paths: List<String>): ImageNotes {
        if (paths.isEmpty()) throw ImageNotesException(ImageNotesFailure.IMAGES_MISSING)
        reader.ensureModelReadsImages()
        return reader.read(files.load(paths))
    }
}
