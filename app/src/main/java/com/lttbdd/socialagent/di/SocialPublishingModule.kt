package com.lttbdd.socialagent.di

import android.content.Context
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.demo.DemoModeStore
import com.lttbdd.socialagent.data.demo.DemoPublishKeyFactory
import com.lttbdd.socialagent.data.demo.DemoPublishingClient
import com.lttbdd.socialagent.data.social.DataStorePublishReceiptStore
import com.lttbdd.socialagent.data.social.PublishJournal
import com.lttbdd.socialagent.data.publishing.PublishKeyFactory
import com.lttbdd.socialagent.data.publishing.PublishReceiptMaintenance
import com.lttbdd.socialagent.data.social.FacebookClient
import com.lttbdd.socialagent.data.social.LinkedInClient
import com.lttbdd.socialagent.data.social.PublishDestinations
import com.lttbdd.socialagent.data.social.PostMetricsGateway
import com.lttbdd.socialagent.data.social.PublishHttp
import com.lttbdd.socialagent.data.social.readPublishImage
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal object SocialPublishingModule {
    @Provides
    fun receiptMaintenance(journal: PublishJournal): PublishReceiptMaintenance = journal

    @Provides
    fun publishKeyFactory(destinations: PublishDestinations, demo: DemoModeStore): PublishKeyFactory =
        DemoPublishKeyFactory(demo, destinations)

    @Provides
    @Singleton
    fun publishJournal(@ApplicationContext context: Context): PublishJournal =
        PublishJournal(DataStorePublishReceiptStore(context))

    @Provides
    @Singleton
    fun publishHttp(): PublishHttp = PublishHttp()

    @Provides
    @IntoSet
    @Singleton
    fun facebookClient(
        @ApplicationContext context: Context,
        destinations: PublishDestinations,
        http: PublishHttp,
        journal: PublishJournal,
        metricsGateway: PostMetricsGateway,
    ): SocialChannelClient = DemoPublishingClient(
        FacebookClient(destinations, http, journal, metrics = { metricsGateway.fetch(com.lttbdd.socialagent.core.model.ChannelType.FACEBOOK, it) }) { readPublishImage(context.contentResolver, it) },
        journal,
    )

    @Provides
    @IntoSet
    @Singleton
    fun linkedInClient(
        @ApplicationContext context: Context,
        destinations: PublishDestinations,
        http: PublishHttp,
        journal: PublishJournal,
        metricsGateway: PostMetricsGateway,
    ): SocialChannelClient = DemoPublishingClient(
        LinkedInClient(
            destinations = destinations,
            http = http,
            readImage = { readPublishImage(context.contentResolver, it) },
            journal = journal,
            metrics = { metricsGateway.fetch(com.lttbdd.socialagent.core.model.ChannelType.LINKEDIN, it) },
        ),
        journal,
    )
}
