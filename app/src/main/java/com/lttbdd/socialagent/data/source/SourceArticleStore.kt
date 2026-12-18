package com.lttbdd.socialagent.data.source

import com.lttbdd.socialagent.core.model.SourceArticle
import com.lttbdd.socialagent.core.model.SourceKind
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Nơi giữ bài nguồn đã đọc theo khoá (Issue #58), để nội dung bài không phải đi qua `Bundle` điều hướng
 * và vẫn còn sau xoay màn hình hoặc khi tiến trình bị hệ thống khôi phục.
 */
interface SourceArticleStore {
    /** Lưu [article] theo [key]. Không ném lỗi ghi đĩa: bản trong bộ nhớ vẫn dùng được trong tiến trình hiện tại. */
    suspend fun put(key: String, article: SourceArticle)

    /** Bài đã lưu theo [key], hoặc `null` nếu không có hoặc đã bị dọn. */
    suspend fun get(key: String): SourceArticle?
}

/**
 * Lưu bài nguồn trong bộ nhớ và file JSON trong [directory] (thư mục cache của app).
 *
 * - Chỉ giữ tối đa [maxEntries] bài gần nhất, bài cũ hơn bị xoá cả trong bộ nhớ lẫn trên đĩa.
 * - Khoá chỉ gồm chữ, số, `-`, `_` (UUID) để không thể ghi ra ngoài [directory].
 * - Nội dung là bài viết công khai người dùng chọn đọc, không phải dữ liệu bí mật; không ghi log nội dung.
 */
class FileSourceArticleStore(
    private val directory: File,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SourceArticleStore {

    private val mutex = Mutex()
    private val memory = LinkedHashMap<String, SourceArticle>(maxEntries, LOAD_FACTOR, true)

    init {
        require(maxEntries > 0) { "maxEntries phải > 0" }
    }

    override suspend fun put(key: String, article: SourceArticle) {
        requireValidKey(key)
        mutex.withLock {
            memory[key] = article
            trimMemory()
            withContext(ioDispatcher) {
                try {
                    directory.mkdirs()
                    val temp = File(directory, "$key$TEMP_SUFFIX")
                    temp.writeText(json.encodeToString(StoredSourceArticle.serializer(), article.toStored()))
                    val target = fileOf(key)
                    if (!temp.renameTo(target)) {
                        target.delete()
                        temp.renameTo(target)
                    }
                    pruneFiles()
                } catch (_: IOException) {
                    // Ghi đĩa lỗi (hết dung lượng...): vẫn còn bản trong bộ nhớ cho tiến trình hiện tại.
                } catch (_: SecurityException) {
                    // Như trên.
                }
            }
        }
    }

    override suspend fun get(key: String): SourceArticle? {
        if (!isValidKey(key)) return null
        return mutex.withLock {
            memory[key] ?: withContext(ioDispatcher) { readFile(key) }?.also { article ->
                memory[key] = article
                trimMemory()
            }
        }
    }

    private fun readFile(key: String): SourceArticle? {
        val file = fileOf(key)
        if (!file.isFile) return null
        return try {
            json.decodeFromString(StoredSourceArticle.serializer(), file.readText()).toArticle()
        } catch (_: SerializationException) {
            file.delete()
            null
        } catch (_: IllegalArgumentException) {
            file.delete()
            null
        } catch (_: IOException) {
            null
        }
    }

    private fun trimMemory() {
        while (memory.size > maxEntries) {
            val eldest = memory.keys.first()
            memory.remove(eldest)
        }
    }

    /** Giữ [maxEntries] file mới nhất, xoá file cũ hơn và file tạm còn sót. */
    private fun pruneFiles() {
        val files = directory.listFiles().orEmpty()
        files.filter { it.name.endsWith(TEMP_SUFFIX) }.forEach { it.delete() }
        files.filter { it.name.endsWith(FILE_SUFFIX) }
            .sortedByDescending { it.lastModified() }
            .drop(maxEntries)
            .forEach { file ->
                memory.remove(file.name.removeSuffix(FILE_SUFFIX))
                file.delete()
            }
    }

    private fun fileOf(key: String) = File(directory, "$key$FILE_SUFFIX")

    private fun requireValidKey(key: String) {
        require(isValidKey(key)) { "Khoá bài nguồn không hợp lệ" }
    }

    private fun isValidKey(key: String) = KEY_PATTERN.matches(key)

    /**
     * Dạng lưu trên đĩa. [kind] và [imageCount] (#59) có giá trị mặc định nên file cũ của #58 vẫn đọc được;
     * loại lạ (file hỏng hoặc của bản app mới hơn) làm [toArticle] ném lỗi để file bị bỏ.
     */
    @Serializable
    private data class StoredSourceArticle(
        val url: String,
        val title: String,
        val siteName: String,
        val text: String,
        val kind: String = SourceKind.WEB_ARTICLE.name,
        val imageCount: Int = 0,
    ) {
        fun toArticle() = SourceArticle(
            url = url,
            title = title,
            siteName = siteName,
            text = text,
            kind = SourceKind.valueOf(kind),
            imageCount = imageCount,
        )
    }

    private fun SourceArticle.toStored() = StoredSourceArticle(
        url = url,
        title = title,
        siteName = siteName,
        text = text,
        kind = kind.name,
        imageCount = imageCount,
    )

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 20
        const val LOAD_FACTOR = 0.75f
        const val FILE_SUFFIX = ".json"
        const val TEMP_SUFFIX = ".tmp"
        val KEY_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")
        val json = Json { ignoreUnknownKeys = true }
    }
}
