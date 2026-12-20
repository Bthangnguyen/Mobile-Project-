package com.lttbdd.socialagent.data.imageinput

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * Repository Nhập từ ảnh giả cho test ViewModel (#59): không đụng file, không gọi AI.
 * "File" là đường dẫn giả trong [files]; test điều khiển lỗi và các cổng chờ để kiểm tra trạng thái đang xử lý/đang đọc.
 */
class FakeImageImportRepository : ImageImportRepository {

    /** Đường dẫn ảnh tạm còn tồn tại. */
    val files = linkedSetOf<String>()
    val pickedUris = mutableListOf<String>()
    val capturedPaths = mutableListOf<String>()
    val deleted = mutableListOf<String>()
    val released = mutableListOf<String>()
    val prunedKeep = mutableListOf<String>()
    val readCalls = mutableListOf<List<String>>()

    /** Lỗi trả về khi xử lý ảnh có URI tương ứng. */
    val importFailures = mutableMapOf<String, ImageImportFailure>()
    var captureError: Exception? = null

    /** Khác null thì mỗi lần xử lý ảnh chờ cổng này (kiểm tra trạng thái "đang chuẩn bị ảnh"). */
    var importGate: CompletableDeferred<Unit>? = null

    var nextNotes: ImageNotes = ImageNotes("Kế hoạch quý 4", listOf("Mở thêm hai cửa hàng", "Tuyển 5 nhân viên"))
    var nextReadError: Exception? = null

    /** Khác null thì [read] chờ cổng này (kiểm tra "đang đọc" và hủy). */
    var readGate: CompletableDeferred<ImageNotes>? = null
    var cancelledReads = 0
        private set

    private var counter = 0

    override suspend fun importPicked(sessionId: String, uri: String): String {
        pickedUris += uri
        importGate?.await()
        importFailures[uri]?.let { throw ImageImportException(it) }
        return newImage(sessionId)
    }

    override suspend fun createCaptureTarget(sessionId: String): CaptureTarget {
        captureError?.let { throw it }
        val path = "/cache/image-input/$sessionId/capture-${++counter}.jpg"
        files += path
        return CaptureTarget(path = path, uri = "content://test.image-input/capture-$counter.jpg")
    }

    override suspend fun importCaptured(sessionId: String, capturePath: String): String {
        capturedPaths += capturePath
        files -= capturePath
        return newImage(sessionId)
    }

    override suspend fun delete(paths: List<String>) {
        deleted += paths
        files -= paths.toSet()
    }

    override suspend fun existing(paths: List<String>): List<String> = paths.filter { it in files }

    override suspend fun pruneOtherSessions(keep: String) {
        prunedKeep += keep
    }

    override fun releaseSession(sessionId: String) {
        released += sessionId
    }

    override suspend fun read(paths: List<String>): ImageNotes {
        readCalls += paths
        readGate?.let { gate ->
            try {
                return gate.await()
            } catch (cancelled: CancellationException) {
                cancelledReads++
                throw cancelled
            }
        }
        nextReadError?.let { throw it }
        return nextNotes
    }

    private fun newImage(sessionId: String): String =
        "/cache/image-input/$sessionId/img-${++counter}.jpg".also { files += it }
}
