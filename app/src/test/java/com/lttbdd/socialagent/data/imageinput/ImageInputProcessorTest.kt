package com.lttbdd.socialagent.data.imageinput

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Thu nhỏ, xoay theo EXIF, xóa EXIF và báo lỗi ảnh hỏng (Issue #59). Đồ hoạ thật của Robolectric, không cần máy ảo. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageInputProcessorTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `thu nhỏ để cạnh dài tối đa 1600 px và giữ tỉ lệ`() {
        val output = process(jpeg(3200, 2000))

        assertEquals(1600 to 1000, output.size())
    }

    @Test
    fun `ảnh nhỏ không bị phóng to và luôn ra JPEG`() {
        val output = process(png(800, 600), "image/png")

        assertEquals(800 to 600, output.size())
        assertEquals(0xFF.toByte(), output[0])
        assertEquals(0xD8.toByte(), output[1])
    }

    @Test
    fun `xóa toàn bộ EXIF gồm vị trí GPS, hãng và đời máy, thời gian chụp`() {
        val input = jpeg(2400, 1800, exif = true)
        ExifInterface(ByteArrayInputStream(input)).let { original ->
            // Bảo đảm ảnh đầu vào thật sự có EXIF để phép thử có nghĩa.
            assertTrue(original.latLong != null)
            assertEquals("TestMaker", original.getAttribute(ExifInterface.TAG_MAKE))
        }

        val exif = ExifInterface(ByteArrayInputStream(process(input)))

        assertNull(exif.latLong)
        listOf(
            ExifInterface.TAG_GPS_LATITUDE,
            ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_SOFTWARE,
        ).forEach { tag -> assertNull(tag, exif.getAttribute(tag)) }
    }

    @Test
    fun `xoay theo thẻ Orientation để ảnh chụp dọc đúng chiều`() {
        // Ảnh 2000x1000, góc trên bên trái màu đỏ; thẻ ROTATE_90 nghĩa là phải xoay 90 độ theo chiều kim đồng hồ.
        val output = process(jpeg(2000, 1000, orientation = ExifInterface.ORIENTATION_ROTATE_90, redCorner = true))

        assertEquals(800 to 1600, output.size())
        val bitmap = BitmapFactory.decodeByteArray(output, 0, output.size)
        assertTrue("Góc đỏ phải sang phía trên bên phải", bitmap.getPixel(700, 100).isRed())
        assertTrue(!bitmap.getPixel(100, 100).isRed())
        assertEquals(
            ExifInterface.ORIENTATION_UNDEFINED,
            ExifInterface(ByteArrayInputStream(output))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED),
        )
    }

    @Test
    fun `nền trong suốt được tô trắng để chữ tối vẫn đọc được`() {
        val transparent = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        val output = process(transparent.encode(Bitmap.CompressFormat.PNG), "image/png")

        val pixel = BitmapFactory.decodeByteArray(output, 0, output.size).getPixel(100, 100)
        assertTrue(Color.red(pixel) > 240 && Color.green(pixel) > 240 && Color.blue(pixel) > 240)
    }

    @Test
    fun `ảnh nhiều nhiễu vẫn được nén dưới 1 MiB`() {
        val noise = Bitmap.createBitmap(2400, 2400, Bitmap.Config.ARGB_8888)
        val random = Random(59)
        val pixels = IntArray(2400 * 2400) { Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256)) }
        noise.setPixels(pixels, 0, 2400, 0, 0, 2400, 2400)

        val output = process(noise.encode(Bitmap.CompressFormat.PNG), "image/png")

        assertTrue("${output.size} byte", output.size <= ImageInputProcessor.MAX_OUTPUT_BYTES)
        assertTrue(output.size().let { (w, h) -> maxOf(w, h) <= ImageInputProcessor.MAX_LONG_EDGE })
    }

    @Test
    fun `ảnh hỏng báo lỗi ảnh hỏng`() {
        val broken = ByteArray(4096) { (it * 31).toByte() }

        expectFailure(ImageImportFailure.CORRUPT) { process(broken, "image/jpeg") }
        // JPEG chỉ còn phần đầu, không có dữ liệu ảnh.
        expectFailure(ImageImportFailure.CORRUPT) { process(jpeg(400, 300).copyOf(20), "image/jpeg") }
    }

    @Test
    fun `định dạng không hỗ trợ báo lỗi định dạng`() {
        expectFailure(ImageImportFailure.UNSUPPORTED_FORMAT) { process("%PDF-1.7".toByteArray(), "application/pdf") }
        expectFailure(ImageImportFailure.UNSUPPORTED_FORMAT) {
            process("<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray(), "image/svg+xml")
        }
        expectFailure(ImageImportFailure.UNSUPPORTED_FORMAT) { process("không phải ảnh".toByteArray(), null) }
    }

    @Test
    fun `inSampleSize giải mã ít pixel nhưng vẫn đủ chi tiết cho 1600 px`() {
        assertEquals(1, ImageInputProcessor.sampleSize(1000, 800, 1600))
        assertEquals(1, ImageInputProcessor.sampleSize(3199, 2000, 1600))
        assertEquals(2, ImageInputProcessor.sampleSize(3200, 2000, 1600))
        assertEquals(2, ImageInputProcessor.sampleSize(4000, 3000, 1600))
        assertEquals(4, ImageInputProcessor.sampleSize(8000, 6000, 1600))
        assertEquals(1600 to 800, ImageInputProcessor.targetSize(3000, 1500, 1600))
        assertEquals(900 to 1600, ImageInputProcessor.targetSize(1800, 3200, 1600))
        assertEquals(1000 to 500, ImageInputProcessor.targetSize(1000, 500, 1600))
    }

    private fun process(bytes: ByteArray, mimeType: String? = "image/jpeg"): ByteArray =
        ImageInputProcessor.process(open = { ByteArrayInputStream(bytes) }, declaredMimeType = mimeType)

    private fun expectFailure(failure: ImageImportFailure, block: () -> Unit) {
        try {
            block()
            fail("Phải báo $failure")
        } catch (error: ImageImportException) {
            assertEquals(failure, error.failure)
        }
    }

    private fun jpeg(
        width: Int,
        height: Int,
        exif: Boolean = false,
        orientation: Int = ExifInterface.ORIENTATION_NORMAL,
        redCorner: Boolean = false,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        if (redCorner) {
            canvas.drawRect(0f, 0f, width / 4f, height / 4f, Paint().apply { color = Color.RED })
        }
        val file = File(temp.newFolder(), "input.jpg")
        file.writeBytes(bitmap.encode(Bitmap.CompressFormat.JPEG))
        if (exif || orientation != ExifInterface.ORIENTATION_NORMAL) {
            ExifInterface(file).apply {
                if (exif) {
                    setLatLong(10.7769, 106.7009)
                    setAttribute(ExifInterface.TAG_MAKE, "TestMaker")
                    setAttribute(ExifInterface.TAG_MODEL, "TestPhone")
                    setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:12:18 10:00:00")
                    setAttribute(ExifInterface.TAG_SOFTWARE, "TestCamera 1.0")
                }
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                saveAttributes()
            }
        }
        return file.readBytes()
    }

    private fun png(width: Int, height: Int): ByteArray =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.LTGRAY) }
            .encode(Bitmap.CompressFormat.PNG)

    private fun Bitmap.encode(format: Bitmap.CompressFormat): ByteArray =
        ByteArrayOutputStream().also { compress(format, 95, it) }.toByteArray()

    private fun ByteArray.size(): Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(this, 0, this.size, bounds)
        return bounds.outWidth to bounds.outHeight
    }

    private fun Int.isRed(): Boolean = Color.red(this) > 200 && Color.green(this) < 80 && Color.blue(this) < 80
}
