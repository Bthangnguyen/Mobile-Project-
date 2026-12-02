package com.lttbdd.socialagent.data.social

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PublishImageReaderTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun contentUriFromFileProviderIsRead() = runTest {
        val bytes = byteArrayOf(1, 2, 3)
        val uri = Uri.parse("content://com.lttbdd.socialagent.test/draft_images/a.png")
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(bytes))

        val body = requireNotNull(readPublishImage(context.contentResolver, uri.toString()))

        assertArrayEquals(bytes, Buffer().also(body::writeTo).readByteArray())
    }

    @Test
    fun fileUriIsNeverUploadedEvenWhenTheFileExists() = runTest {
        // Ví dụ file nội bộ nhạy cảm: imageUri dạng file:// không được đọc rồi gửi lên mạng xã hội.
        val file = File(context.filesDir, "datastore/tokens.preferences_pb").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(9, 9, 9))
        }

        assertNull(readPublishImage(context.contentResolver, Uri.fromFile(file).toString()))
    }

    @Test
    fun otherSchemesAreRejected() = runTest {
        assertNull(readPublishImage(context.contentResolver, "https://example.com/a.png"))
        assertNull(readPublishImage(context.contentResolver, "/data/data/app/files/a.png"))
    }
}
