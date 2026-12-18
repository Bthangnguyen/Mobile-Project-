package com.lttbdd.socialagent.di

import android.content.Context
import androidx.core.content.FileProvider
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.data.ai.LlmConfigurationSource
import com.lttbdd.socialagent.data.imageinput.DefaultImageImportRepository
import com.lttbdd.socialagent.data.imageinput.ImageImportRepository
import com.lttbdd.socialagent.data.imageinput.ImageInputFileProvider
import com.lttbdd.socialagent.data.imageinput.ImageInputFiles
import com.lttbdd.socialagent.data.imageinput.ImageNotesReader
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Nhập topic từ ảnh cho màn Tạo bài (F3, Issue #59). */
@Module
@InstallIn(SingletonComponent::class)
object ImageImportModule {

    @Provides
    @Singleton
    fun imageImportRepository(
        @ApplicationContext context: Context,
        llm: LlmClient,
        configurations: LlmConfigurationSource,
    ): ImageImportRepository {
        val authority = ImageInputFileProvider.authority(context.packageName)
        val files = ImageInputFiles(
            rootDir = File(context.cacheDir, ImageInputFiles.DIRECTORY),
            resolver = context.contentResolver,
            uriForFile = { file -> FileProvider.getUriForFile(context, authority, file).toString() },
        )
        return DefaultImageImportRepository(
            files = files,
            reader = ImageNotesReader(llm, configurations),
            cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
    }
}
