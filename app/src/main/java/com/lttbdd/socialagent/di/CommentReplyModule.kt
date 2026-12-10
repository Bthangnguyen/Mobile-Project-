package com.lttbdd.socialagent.di

import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ChannelAccount
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.comments.BoundCommentReplyGateway
import com.lttbdd.socialagent.data.comments.CommentReplyGateway
import com.lttbdd.socialagent.data.comments.CommentReplyOperations
import com.lttbdd.socialagent.data.comments.CommentReplyRepository
import com.lttbdd.socialagent.data.comments.CommentSyncAccounts
import com.lttbdd.socialagent.data.model.OAuthToken
import com.lttbdd.socialagent.data.repository.ChannelRepositoryImpl
import com.lttbdd.socialagent.data.social.SocialCommentReplyApi
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Named
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.data.demo.DemoModeStore
import kotlinx.coroutines.flow.first

@Module
@InstallIn(SingletonComponent::class)
internal object CommentReplyModule {
    @Provides
    @Named("comment-reply-llm")
    fun replyLlm(delegate: LlmClient, demoMode: DemoModeStore): LlmClient =
        CommentReplyLlmAdapter(delegate, demoMode::isEnabled)

    @Provides
    fun operations(repository: CommentReplyRepository): CommentReplyOperations = repository

    @Provides
    fun gateway(
        posts: PostDao,
        channels: Provider<ChannelRepositoryImpl>,
        clients: Set<@JvmSuppressWildcards SocialChannelClient>,
        api: SocialCommentReplyApi,
    ): CommentReplyGateway = BoundCommentReplyGateway(
        posts,
        object : CommentSyncAccounts {
            override suspend fun connected(): List<ChannelAccount> = channels.get().getConnectedChannels().first()

            override suspend fun <T> withToken(account: ChannelAccount, action: suspend (OAuthToken) -> T): T? =
                channels.get().withConnectedAccountToken(account, action)
        },
        clients,
        api,
    )
}
