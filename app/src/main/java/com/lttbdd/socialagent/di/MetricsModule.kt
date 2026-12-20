package com.lttbdd.socialagent.di

import android.content.Context
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.analytics.ConnectedChannelTypes
import com.lttbdd.socialagent.data.analytics.DataStoreGrowthGoalStore
import com.lttbdd.socialagent.data.analytics.DataStoreWeeklyReportStore
import com.lttbdd.socialagent.data.analytics.GrowthGoalRepository
import com.lttbdd.socialagent.data.analytics.GrowthGoalStore
import com.lttbdd.socialagent.data.analytics.MetricsSyncRepository
import com.lttbdd.socialagent.data.analytics.WeeklyReportRepository
import com.lttbdd.socialagent.data.analytics.WeeklyReportStore
import com.lttbdd.socialagent.data.repository.ChannelRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/** Lưu số liệu định kỳ (#47), báo cáo tuần AI (#68) và mục tiêu tăng trưởng (#70) cho F7. */
@Module
@InstallIn(SingletonComponent::class)
object MetricsModule {
    @Provides
    @Singleton
    fun metricsSyncRepository(
        posts: PostDao,
        metrics: MetricsDao,
        clients: Set<@JvmSuppressWildcards SocialChannelClient>,
        channels: Provider<ChannelRepository>,
    ): MetricsSyncRepository = MetricsSyncRepository(
        posts = posts,
        metrics = metrics,
        clients = clients,
        connectedChannels = ConnectedChannelTypes {
            channels.get().getConnectedChannels().first()
                .filter { it.status == ConnectionStatus.CONNECTED }
                .mapTo(mutableSetOf()) { it.type }
        },
    )

    @Provides
    @Singleton
    fun weeklyReportStore(@ApplicationContext context: Context): WeeklyReportStore =
        DataStoreWeeklyReportStore(context)

    @Provides
    @Singleton
    fun weeklyReportRepository(
        metricsDao: MetricsDao,
        postDao: PostDao,
        draftDao: DraftDao,
        llmClient: LlmClient,
        reportStore: WeeklyReportStore,
    ): WeeklyReportRepository = WeeklyReportRepository(
        metricsDao = metricsDao,
        postDao = postDao,
        draftDao = draftDao,
        llmClient = llmClient,
        reportStore = reportStore,
    )

    @Provides
    @Singleton
    fun growthGoalStore(@ApplicationContext context: Context): GrowthGoalStore =
        DataStoreGrowthGoalStore(context)

    @Provides
    @Singleton
    fun growthGoalRepository(
        store: GrowthGoalStore,
        metricsDao: MetricsDao,
        postDao: PostDao,
    ): GrowthGoalRepository = GrowthGoalRepository(
        store = store,
        metricsDao = metricsDao,
        postDao = postDao,
    )
}
