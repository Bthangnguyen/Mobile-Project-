package com.lttbdd.socialagent.di

import android.content.Context
import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.analytics.AnalyticsDashboardRepository
import com.lttbdd.socialagent.data.analytics.DashboardConnectedChannels
import com.lttbdd.socialagent.data.analytics.DataStoreFollowerHistoryStore
import com.lttbdd.socialagent.data.analytics.FollowerHistoryStore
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
    fun provideFollowerHistoryStore(
        @ApplicationContext context: Context,
    ): FollowerHistoryStore = DataStoreFollowerHistoryStore(context)

    @Provides
    @Singleton
    fun provideAnalyticsDashboardRepository(
        postDao: PostDao,
        draftDao: DraftDao,
        metricsDao: MetricsDao,
        followerHistoryStore: FollowerHistoryStore,
        clients: Set<@JvmSuppressWildcards SocialChannelClient>,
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
            followerHistoryStore = followerHistoryStore,
            clients = clients,
            connectedChannels = connectedChannels,
            isDemoModeEnabled = demoModeStore::isEnabled,
        )
    }
}
