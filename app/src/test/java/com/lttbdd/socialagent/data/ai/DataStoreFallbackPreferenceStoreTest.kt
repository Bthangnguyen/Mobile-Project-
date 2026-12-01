package com.lttbdd.socialagent.data.ai

import android.app.Application
import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #72: công tắc tự chuyển nhà cung cấp phụ phải mặc định tắt và quay về tắt khi tệp lỗi, vì bật nhầm sẽ dùng key
 * và tính phí ở nhà cung cấp khác. Mỗi test dùng một tệp DataStore riêng (tên ngẫu nhiên); chạy bằng Robolectric
 * như test DataStore khác của nhóm (DataStore bản JVM thuần không ghi đè được tệp có sẵn trên Windows).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DataStoreFallbackPreferenceStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reopenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var file: File

    private fun newFile(): File =
        context.preferencesDataStoreFile("fallback_${UUID.randomUUID()}").also { file = it }

    private fun storeFor(target: File, storeScope: CoroutineScope = scope) = DataStoreFallbackPreferenceStore(
        PreferenceDataStoreFactory.create(
            corruptionHandler = fallbackCorruptionHandler(),
            scope = storeScope,
            produceFile = { target },
        ),
    )

    private fun newStore() = storeFor(newFile())

    /** Đợi scope cũ kết thúc hẳn trước khi mở lại cùng một tệp (xem `DataStoreTaskModelSelectionStoreTest`). */
    private suspend fun reopenStore(): DataStoreFallbackPreferenceStore {
        scope.coroutineContext[Job]?.cancelAndJoin()
        return storeFor(file, reopenScope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        reopenScope.cancel()
    }

    @Test
    fun `is off by default`() = runBlocking {
        val store = newStore()
        assertFalse(store.isEnabled())
        assertFalse(store.observe().first())
    }

    @Test
    fun `saves and reads back both values`() = runBlocking {
        val store = newStore()

        store.setEnabled(true)
        assertTrue(store.isEnabled())
        store.setEnabled(false)
        assertFalse(store.isEnabled())
        store.setEnabled(true)
        assertTrue(store.observe().first())
    }

    @Test
    fun `value survives creating a new store on the same file`() = runBlocking {
        val first = newStore()
        first.setEnabled(true)

        val reopened = reopenStore()

        assertTrue(reopened.isEnabled())
    }

    @Test
    fun `a corrupted file reads as off instead of crashing and can be written again`() = runBlocking {
        val target = newFile()
        target.parentFile?.mkdirs()
        target.writeBytes(byteArrayOf(0x0f))
        val store = storeFor(target)

        assertFalse(store.isEnabled())
        store.setEnabled(true)
        assertTrue(store.isEnabled())
    }

    @Test
    fun `corruption handler replaces the file content with empty preferences`() = runBlocking {
        val replacement = fallbackCorruptionHandler().handleCorruption(CorruptionException("hỏng"))

        assertTrue(replacement.asMap().isEmpty())
    }

    @Test
    fun `an IOException while reading is treated as off`() = runBlocking {
        val store = DataStoreFallbackPreferenceStore(ThrowingDataStore(readError = IOException("unreadable")))

        assertFalse(store.isEnabled())
        assertFalse(store.observe().first())
    }

    @Test
    fun `the screen sees an unreadable value as unknown, not as off`() = runBlocking {
        val failing = DataStoreFallbackPreferenceStore(ThrowingDataStore(readError = IOException("unreadable")))
        assertNull(failing.observeSetting().first())

        val store = newStore()
        store.setEnabled(true)
        assertEquals(true, store.observeSetting().first())
    }

    @Test
    fun `read errors other than IOException are not hidden`() = runBlocking {
        val store = DataStoreFallbackPreferenceStore(ThrowingDataStore(readError = IllegalStateException("bug")))

        try {
            store.isEnabled()
            fail("Lỗi không phải IOException phải được truyền lên, không được nuốt")
        } catch (error: IllegalStateException) {
            assertEquals("bug", error.message)
        }
    }

    @Test
    fun `an IOException while writing reaches the caller so the UI can report it`() = runBlocking {
        val store = DataStoreFallbackPreferenceStore(ThrowingDataStore(writeError = IOException("disk full")))

        try {
            store.setEnabled(true)
            fail("Ghi lỗi phải báo lại cho bên gọi")
        } catch (error: IOException) {
            assertEquals("disk full", error.message)
        }
    }

    /** DataStore giả: đọc hoặc ghi ném lỗi theo cấu hình. */
    private class ThrowingDataStore(
        private val readError: Exception? = null,
        private val writeError: Exception? = null,
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow {
            readError?.let { throw it }
            emit(emptyPreferences())
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            writeError?.let { throw it }
            return transform(emptyPreferences())
        }
    }
}
