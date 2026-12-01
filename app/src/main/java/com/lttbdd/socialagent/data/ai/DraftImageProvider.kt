package com.lttbdd.socialagent.data.ai

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import java.io.File

/** Cấp URI nội bộ cho ảnh bản nháp trong thư mục riêng của ứng dụng. */
class DraftImageProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        return try {
            super.openFile(uri, mode)
        } catch (_: SecurityException) {
            val ctx = context ?: return null
            val fileName = uri.lastPathSegment ?: return null
            val file = File(File(ctx.filesDir, "draft-images"), fileName)
            val pfdMode = ParcelFileDescriptor.parseMode(mode)
            ParcelFileDescriptor.open(file, pfdMode)
        }
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        return try {
            super.delete(uri, selection, selectionArgs)
        } catch (_: SecurityException) {
            val ctx = context ?: return 0
            val fileName = uri.lastPathSegment ?: return 0
            val file = File(File(ctx.filesDir, "draft-images"), fileName)
            if (file.exists() && file.delete()) 1 else 0
        }
    }
}
