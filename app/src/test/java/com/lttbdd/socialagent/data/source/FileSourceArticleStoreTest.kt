package com.lttbdd.socialagent.data.source

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileSourceArticleStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun store(directory: File = temp.root, maxEntries: Int = 20) =
        FileSourceArticleStore(directory, maxEntries, Dispatchers.Unconfined)

    @Test
    fun `lưu rồi đọc lại được, kể cả từ instance mới (sau khi tiến trình bị khôi phục)`() = runTest {
        val article = sampleSourceArticle()
        store().put("brief-1", article)

        assertEquals(article, store().get("brief-1"))
        assertTrue(File(temp.root, "brief-1.json").isFile)
    }

    @Test
    fun `khoá không tồn tại trả về null`() = runTest {
        assertNull(store().get("khong-co"))
    }

    @Test
    fun `khoá có ký tự đường dẫn bị từ chối, không ghi ra ngoài thư mục`() = runTest {
        val store = store(File(temp.root, "articles"))
        listOf("../ngoai", "a/b", "", "x".repeat(65)).forEach { key ->
            try {
                store.put(key, sampleSourceArticle())
                throw AssertionError("Khoá \"$key\" phải bị từ chối")
            } catch (_: IllegalArgumentException) {
                // Đúng.
            }
            assertNull(store.get(key))
        }
        assertFalse(File(temp.root, "ngoai.json").exists())
    }

    @Test
    fun `chỉ giữ số bài gần nhất theo giới hạn`() = runTest {
        val store = store(maxEntries = 2)
        listOf("a", "b", "c").forEachIndexed { index, key ->
            store.put(key, sampleSourceArticle(title = "Bài $key"))
            // Bảo đảm thời điểm sửa file khác nhau để thứ tự "mới nhất" xác định.
            File(temp.root, "$key.json").setLastModified(1_000_000L * (index + 1))
        }
        store.put("c", sampleSourceArticle(title = "Bài c"))

        assertNull(store.get("a"))
        assertNull(store().get("a"))
        assertEquals("Bài b", store().get("b")?.title)
        assertEquals("Bài c", store().get("c")?.title)
        assertEquals(setOf("b.json", "c.json"), temp.root.list().orEmpty().toSet())
    }

    @Test
    fun `file hỏng bị bỏ qua và xoá`() = runTest {
        File(temp.root, "hong.json").writeText("{không phải json")
        assertNull(store().get("hong"))
        assertFalse(File(temp.root, "hong.json").exists())
    }

    @Test
    fun `không ghi được đĩa thì vẫn giữ bài trong bộ nhớ`() = runTest {
        // Thư mục đích là một file thường nên không tạo được thư mục con.
        val blocked = temp.newFile("khong-phai-thu-muc")
        val store = store(File(blocked, "articles"))
        val article = sampleSourceArticle()

        store.put("brief-1", article)

        assertEquals(article, store.get("brief-1"))
    }
}
