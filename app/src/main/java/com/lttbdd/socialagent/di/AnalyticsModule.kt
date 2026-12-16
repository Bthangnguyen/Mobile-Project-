package com.lttbdd.socialagent.di

import android.content.Context
import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.data.analytics.AnalyticsDashboardRepository
import com.lttbdd.socialagent.data.analytics.DashboardConnectedChannels
import com.lttbdd.socialagent.data.analytics.MetricsSyncTrigger
import com.lttbdd.socialagent.data.analytics.MetricsSyncWorker
import com.lttbdd.socialagent.data.analytics.RoomAnalyticsDashboardRepository
import com.lttbdd.socialagent.data.demo.DemoModeStore
import com.lttbdd.socialagent.data.repository.ChannelRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

@Module
@InstallIn(SingletonComponent::class)
internal object AnalyticsModule {

    @Provides
    @Singleton
    fun provideAnalyticsDashboardRepository(
        @ApplicationContext context: Context,
        postDao: PostDao,
        draftDao: DraftDao,
        metricsDao: MetricsDao,
        channelRepository: Provider<ChannelRepository>,
        demoModeStore: DemoModeStore,
    ): AnalyticsDashboardRepository {
        // Dùng Provider để không khởi tạo sớm AndroidKeystoreCipher của ChannelRepository trước khi cần.
        val connectedChannels = DashboardConnectedChannels {
            flow {
                emitAll(
                    channelRepository.get().getConnectedChannels().map { accounts ->
                        accounts
                            .filter { it.status == ConnectionStatus.CONNECTED }
                            .map { it.type }
                            .toSet()
                    },
                )
            }
        }
        return RoomAnalyticsDashboardRepository(
            postDao = postDao,
            draftDao = draftDao,
            metricsDao = metricsDao,
            connectedChannels = connectedChannels,
            syncTrigger = MetricsSyncTrigger { MetricsSyncWorker.syncNow(context) },
            isDemoModeEnabled = demoModeStore::isEnabled,
        )
    }
}
