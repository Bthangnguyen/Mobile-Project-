package com.lttbdd.socialagent.data.imageinput

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import com.lttbdd.socialagent.data.ai.ChatImageRules
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Chuẩn bị ảnh người dùng chọn hoặc chụp trước khi gửi cho AI đọc (Issue #59).
 *
 * - Thu nhỏ để cạnh dài tối đa [MAX_LONG_EDGE] px (không phóng to ảnh nhỏ).
 * - Xoay/lật theo thẻ EXIF Orientation rồi vẽ lại thành ảnh mới, nên ảnh chụp dọc vẫn đúng chiều.
 * - Nén JPEG; ảnh mới tạo từ pixel nên **không còn EXIF** (vị trí GPS, hãng/đời máy, thời gian chụp...).
 * - Nền trong suốt (PNG, WebP) được tô trắng để chữ màu tối vẫn đọc được sau khi đổi sang JPEG.
 * - Kết quả không vượt [MAX_OUTPUT_BYTES] (giới hạn ảnh của #141): giảm chất lượng, rồi thu nhỏ thêm nếu cần.
 *
 * Hàm chạy đồng bộ, bên gọi đặt trên luồng IO. Không ghi log nội dung hay đường dẫn ảnh.
 */
internal object ImageInputProcessor {

    const val MAX_LONG_EDGE = 1600

    const val MAX_OUTPUT_BYTES = ChatImageRules.MAX_IMAGE_BYTES

    const val OUTPUT_MIME_TYPE = "image/jpeg"

    /** Chất lượng JPEG thử lần lượt tới khi ảnh đủ nhỏ. 85 giữ chữ nhỏ trên slide vẫn rõ. */
    private val QUALITIES = intArrayOf(85, 75, 65, 50)

    /** Hệ số thu nhỏ thêm khi chất lượng thấp nhất vẫn vượt [MAX_OUTPUT_BYTES] (ảnh nhiều nhiễu). */
    private const val SHRINK_FACTOR = 0.75f
    private const val MAX_SHRINKS = 4

    /** Loại ảnh máy Android giải mã được: không giải mã được thì là ảnh hỏng, không phải sai định dạng. */
    private val DECODABLE_MIME_TYPES = setOf(
        "image/jpeg",
        "image/jpg",
        "image/png",
        "image/webp",
        "image/heic",
        "image/heif",
        "image/gif",
        "image/bmp",
        "image/x-ms-bmp",
        "image/avif",
    )

    /**
     * Đọc ảnh từ [open] (được gọi nhiều lần, mỗi lần một luồng mới) và trả về byte JPEG đã xử lý.
     * [declaredMimeType] là loại do nguồn ảnh khai báo (ContentResolver), có thể `null`.
     *
     * @throws ImageImportException với [ImageImportFailure.UNSUPPORTED_FORMAT], [ImageImportFailure.CORRUPT]
     *   hoặc [ImageImportFailure.STORAGE] (thiếu bộ nhớ khi giải mã).
     */
    fun process(open: () -> InputStream, declaredMimeType: String?): ByteArray {
        val mimeType = declaredMimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
        if (mimeType != null && !mimeType.startsWith("image/")) {
            throw ImageImportException(ImageImportFailure.UNSUPPORTED_FORMAT)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            val failure = if (mimeType in DECODABLE_MIME_TYPES) {
                ImageImportFailure.CORRUPT
            } else {
                ImageImportFailure.UNSUPPORTED_FORMAT
            }
            throw ImageImportException(failure)
        }
        val orientation = readOrientation(open)
        val decoded = try {
            open().use { stream ->
                BitmapFactory.decodeStream(
                    stream,
                    null,
                    BitmapFactory.Options().apply {
                        inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, MAX_LONG_EDGE)
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    },
                )
            }
        } catch (_: OutOfMemoryError) {
            throw ImageImportException(ImageImportFailure.STORAGE)
        } ?: throw ImageImportException(ImageImportFailure.CORRUPT)
        try {
            return encode(decoded, orientation)
        } catch (_: OutOfMemoryError) {
            throw ImageImportException(ImageImportFailure.STORAGE)
        } finally {
            decoded.recycle()
        }
    }

    /**
     * `inSampleSize` lớn nhất (lũy thừa của 2) mà ảnh giải mã vẫn có cạnh dài ≥ [maxLongEdge]:
     * giải mã ít pixel nhất có thể nhưng vẫn đủ chi tiết để thu nhỏ mịn về đúng [maxLongEdge].
     */
    fun sampleSize(width: Int, height: Int, maxLongEdge: Int): Int {
        val longEdge = max(width, height)
        var sample = 1
        while (longEdge / (sample * 2) >= maxLongEdge) sample *= 2
        return sample
    }

    /** Kích thước sau khi thu nhỏ giữ tỉ lệ để cạnh dài không quá [maxLongEdge]; ảnh nhỏ hơn giữ nguyên. */
    fun targetSize(width: Int, height: Int, maxLongEdge: Int): Pair<Int, Int> {
        val longEdge = max(width, height)
        if (longEdge <= maxLongEdge) return width to height
        val scale = maxLongEdge.toFloat() / longEdge
        return (width * scale).roundToInt().coerceIn(1, maxLongEdge) to
            (height * scale).roundToInt().coerceIn(1, maxLongEdge)
    }

    /** Thẻ Orientation đổi chiều rộng/cao (xoay 90° hoặc 270°, kể cả có lật). */
    fun swapsDimensions(orientation: Int): Boolean = orientation in setOf(
        ExifInterface.ORIENTATION_ROTATE_90,
        ExifInterface.ORIENTATION_ROTATE_270,
        ExifInterface.ORIENTATION_TRANSPOSE,
        ExifInterface.ORIENTATION_TRANSVERSE,
    )

    /** Ảnh không có EXIF hoặc EXIF hỏng thì coi như chiều bình thường. */
    private fun readOrientation(open: () -> InputStream): Int = try {
        open().use { stream ->
            ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun encode(decoded: Bitmap, orientation: Int): ByteArray {
        val swap = swapsDimensions(orientation)
        val orientedWidth = if (swap) decoded.height else decoded.width
        val orientedHeight = if (swap) decoded.width else decoded.height
        var (width, height) = targetSize(orientedWidth, orientedHeight, MAX_LONG_EDGE)
        repeat(MAX_SHRINKS + 1) {
            val rendered = render(decoded, orientation, width, height)
            try {
                compressWithinLimit(rendered)?.let { return it }
            } finally {
                rendered.recycle()
            }
            width = (width * SHRINK_FACTOR).roundToInt().coerceAtLeast(1)
            height = (height * SHRINK_FACTOR).roundToInt().coerceAtLeast(1)
        }
        throw ImageImportException(ImageImportFailure.STORAGE)
    }

    /** Vẽ [source] đã xoay/lật theo [orientation] lên nền trắng kích thước [width] × [height]. */
    private fun render(source: Bitmap, orientation: Int, width: Int, height: Int): Bitmap {
        val matrix = orientationMatrix(orientation)
        val mapped = RectF(0f, 0f, source.width.toFloat(), source.height.toFloat())
        matrix.mapRect(mapped)
        matrix.postTranslate(-mapped.left, -mapped.top)
        matrix.postScale(width / mapped.width(), height / mapped.height())
        val output = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return output
    }

    private fun orientationMatrix(orientation: Int): Matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                setRotate(90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                setRotate(-90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
            else -> Unit
        }
    }

    /** JPEG đầu tiên không vượt [MAX_OUTPUT_BYTES] theo thứ tự [QUALITIES], hoặc `null`. */
    private fun compressWithinLimit(bitmap: Bitmap): ByteArray? {
        for (quality in QUALITIES) {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                throw ImageImportException(ImageImportFailure.STORAGE)
            }
            if (out.size() <= MAX_OUTPUT_BYTES) return out.toByteArray()
        }
        return null
    }
}
