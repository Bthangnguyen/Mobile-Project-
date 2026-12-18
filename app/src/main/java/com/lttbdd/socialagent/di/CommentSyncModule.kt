package com.lttbdd.socialagent.di

import android.content.Context
import com.lttbdd.socialagent.core.database.dao.CommentDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.data.comments.ClassifyingCommentSync
import com.lttbdd.socialagent.data.comments.CommentClassificationWorker
import com.lttbdd.socialagent.data.comments.CommentNotificationPreferences
import com.lttbdd.socialagent.data.comments.CommentSync
import com.lttbdd.socialagent.data.comments.CommentSyncAccounts
import com.lttbdd.socialagent.data.comments.CommentSyncRepository
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyWorker
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.repository.ChannelRepositoryImpl
import com.lttbdd.socialagent.data.social.SocialCommentReader
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

@Module
@InstallIn(SingletonComponent::class)
internal object CommentSyncModule {

    @Provides
    @Singleton
    fun provideCommentNotificationPreferences(
        @ApplicationContext context: Context,
    ): CommentNotificationPreferences = CommentNotificationPreferences(context)

    @Provides
    @Singleton
    fun provideCommentSync(
        posts: PostDao,
        comments: CommentDao,
        channels: ChannelRepositoryImpl,
        reader: SocialCommentReader,
        notifications: CommentNotificationPreferences,
        @ApplicationContext context: Context,
    ): CommentSync {
        val accounts = object : CommentSyncAccounts {
            override suspend fun connected(): List<ChannelAccount> =
                channels.getConnectedChannels().first()

            override suspend fun <T> withToken(
                account: ChannelAccount,
                action: suspend (OAuthToken) -> T,
            ): T? = channels.withConnectedAccountToken(account, action)
        }
        val repository = CommentSyncRepository(
            posts = posts,
            comments = comments,
            accounts = accounts,
            notifications = notifications,
            fetchPage = reader::fetchPage,
        )
        val autoReplySync = CommentSync {
            val result = repository.sync()
            AutoReplyWorker.enqueue(context)
            result
        }
        // Sau khi đồng bộ, xếp cả lượt phân loại lẫn tự trả lời bình luận mới.
        return ClassifyingCommentSync(autoReplySync) { CommentClassificationWorker.enqueue(context) }
    }
}
