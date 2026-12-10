package com.lttbdd.socialagent.di

import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ConnectionStatus
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.analytics.ConnectedChannelTypes
import com.lttbdd.socialagent.data.analytics.MetricsSyncRepository
import com.lttbdd.socialagent.data.repository.ChannelRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/** Lưu số liệu định kỳ cho F7 (#47). */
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
}
