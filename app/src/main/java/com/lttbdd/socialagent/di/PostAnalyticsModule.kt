package com.lttbdd.socialagent.di

import android.content.Context
import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.dao.PostTopicDao
import com.lttbdd.socialagent.data.analytics.PostAnalyticsRepository
import com.lttbdd.socialagent.data.analytics.PostTopicLabelingWorker
import com.lttbdd.socialagent.data.analytics.RoomPostAnalyticsRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Khu vực Phân tích theo chủ đề, định dạng, giờ đăng (#67). */
@Module
@InstallIn(SingletonComponent::class)
internal object PostAnalyticsModule {

    @Provides
    @Singleton
    fun postAnalyticsRepository(
        @ApplicationContext context: Context,
        postDao: PostDao,
        draftDao: DraftDao,
        metricsDao: MetricsDao,
        topicDao: PostTopicDao,
    ): PostAnalyticsRepository = RoomPostAnalyticsRepository(
        postDao = postDao,
        draftDao = draftDao,
        metricsDao = metricsDao,
        topicDao = topicDao,
        scheduleTopicLabeling = { PostTopicLabelingWorker.enqueue(context) },
    )
}
