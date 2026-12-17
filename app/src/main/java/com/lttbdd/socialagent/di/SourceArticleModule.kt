package com.lttbdd.socialagent.di

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.lttbdd.socialagent.data.source.ArticleExtractor
import com.lttbdd.socialagent.data.source.ArticleFetcher
import com.lttbdd.socialagent.data.source.DefaultSourceArticleRepository
import com.lttbdd.socialagent.data.source.FileSourceArticleStore
import com.lttbdd.socialagent.data.source.SourceArticleRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton

/** Đọc bài từ URL cho màn Tạo bài (F3, Issue #58). */
@Module
@InstallIn(SingletonComponent::class)
object SourceArticleModule {

    @Provides
    @Singleton
    fun sourceArticleRepository(@ApplicationContext context: Context): SourceArticleRepository {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val fetcher = ArticleFetcher(
            client = ArticleFetcher.defaultClient(),
            extractor = ArticleExtractor(),
            isOnline = { connectivity?.hasInternet() ?: true },
        )
        // Thư mục cache: hệ thống có thể dọn khi thiếu dung lượng; màn Tạo bài khi đó yêu cầu đọc lại bài.
        val store = FileSourceArticleStore(File(context.cacheDir, "source_articles"))
        return DefaultSourceArticleRepository(fetcher, store)
    }

    private fun ConnectivityManager.hasInternet(): Boolean {
        val capabilities = getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
