package com.lttbdd.socialagent.data.imageinput

import androidx.core.content.FileProvider

/**
 * Cấp URI tạm cho ứng dụng camera hệ thống ghi ảnh chụp vào `cacheDir/image-input/` (Issue #59).
 * Không export; quyền ghi chỉ được cấp cho intent chụp ảnh. Đường dẫn khai báo trong `res/xml/image_input_paths.xml`.
 */
class ImageInputFileProvider : FileProvider() {
    companion object {
        /** Trùng `android:authorities` trong AndroidManifest (`${applicationId}.image-input`). */
        fun authority(packageName: String): String = "$packageName.image-input"
    }
}
