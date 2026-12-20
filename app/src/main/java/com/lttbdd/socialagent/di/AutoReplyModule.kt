package com.lttbdd.socialagent.di

import android.content.Context
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.data.comments.autoreply.RoomAutoReplyStore
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyPolicy
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyProcessor
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplySettings
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplySettingsRepository
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyStore
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyTransport
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyWorker
import com.lttbdd.socialagent.data.comments.autoreply.LlmAutoReplyPolicy
import com.lttbdd.socialagent.data.comments.autoreply.RoomAutoReplyTransport
import com.lttbdd.socialagent.data.demo.DemoModeStore
import com.lttbdd.socialagent.data.repository.ChannelRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal object AutoReplyModule {
    @Provides @Singleton
    fun store(database: AppDatabase): AutoReplyStore = RoomAutoReplyStore(database.autoReplyDao())

    @Provides
    fun policy(implementation: LlmAutoReplyPolicy): AutoReplyPolicy = implementation

    @Provides
    fun transport(implementation: RoomAutoReplyTransport): AutoReplyTransport = implementation

    @Provides
    fun processor(
        store: AutoReplyStore,
        transport: AutoReplyTransport,
        policy: AutoReplyPolicy,
        demoMode: DemoModeStore,
    ): AutoReplyProcessor = AutoReplyProcessor(
        store = store,
        transport = transport,
        policy = policy,
        isDemoMode = demoMode::isEnabledForPublishing,
    )

    @Provides
    fun settings(
        store: AutoReplyStore,
        channels: Provider<ChannelRepository>,
        @ApplicationContext context: Context,
    ): AutoReplySettings = AutoReplySettingsRepository(store, { channels.get().getConnectedChannels() }, {
        AutoReplyWorker.enqueue(context)
    })
}
