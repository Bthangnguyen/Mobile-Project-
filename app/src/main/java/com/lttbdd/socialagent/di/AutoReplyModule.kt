package com.lttbdd.socialagent.di

import android.content.Context
import androidx.room.Room
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyDatabase
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyPolicy
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyProcessor
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplySettings
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplySettingsRepository
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyStore
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyTransport
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyWorker
import com.lttbdd.socialagent.data.comments.autoreply.LlmAutoReplyPolicy
import com.lttbdd.socialagent.data.comments.autoreply.RoomAutoReplyTransport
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
    fun database(@ApplicationContext context: Context): AutoReplyDatabase =
        Room.databaseBuilder(context, AutoReplyDatabase::class.java, "comment_auto_reply.db").addMigrations(com.lttbdd.socialagent.data.comments.autoreply.AUTO_REPLY_MIGRATION_1_2).build()

    @Provides
    fun store(database: AutoReplyDatabase): AutoReplyStore = database.autoReplyDao()

    @Provides
    fun policy(implementation: LlmAutoReplyPolicy): AutoReplyPolicy = implementation

    @Provides
    fun transport(implementation: RoomAutoReplyTransport): AutoReplyTransport = implementation

    @Provides
    fun processor(store: AutoReplyStore, transport: AutoReplyTransport, policy: AutoReplyPolicy): AutoReplyProcessor =
        AutoReplyProcessor(store, transport, policy)

    @Provides
    fun settings(
        store: AutoReplyStore,
        channels: Provider<ChannelRepository>,
        @ApplicationContext context: Context,
    ): AutoReplySettings = AutoReplySettingsRepository(store, { channels.get().getConnectedChannels() }, {
        AutoReplyWorker.enqueue(context)
    })
}
