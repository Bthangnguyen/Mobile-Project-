package com.lttbdd.socialagent.di

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.data.suggestion.DataStoreTopicSuggestionCache
import com.lttbdd.socialagent.data.suggestion.DefaultTopicSuggestionRepository
import com.lttbdd.socialagent.data.suggestion.LlmTopicSuggester
import com.lttbdd.socialagent.data.suggestion.RoomTopPostsSource
import com.lttbdd.socialagent.data.suggestion.RssTrendSource
import com.lttbdd.socialagent.data.suggestion.TopicSuggestionRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Gợi ý topic trên màn Tạo bài (F3 [N], Issue #61). */
@Module
@InstallIn(SingletonComponent::class)
object TopicSuggestionModule {

    /** [llm] là client chung của app: đã qua chế độ Demo, trần ngân sách (#71) và ghi usage. */
    @Provides
    @Singleton
    fun topicSuggestionRepository(
        @ApplicationContext context: Context,
        postDao: PostDao,
        draftDao: DraftDao,
        metricsDao: MetricsDao,
        llm: LlmClient,
    ): TopicSuggestionRepository {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        return DefaultTopicSuggestionRepository(
            topPosts = RoomTopPostsSource(postDao, draftDao, metricsDao),
            trends = RssTrendSource(),
            suggester = LlmTopicSuggester(llm),
            cache = DataStoreTopicSuggestionCache(context),
            isOnline = { connectivity?.hasInternet() ?: true },
        )
    }

    private fun ConnectivityManager.hasInternet(): Boolean {
        val capabilities = getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
