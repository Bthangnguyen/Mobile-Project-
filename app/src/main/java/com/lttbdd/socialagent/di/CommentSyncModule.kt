package com.lttbdd.socialagent.di

import com.lttbdd.socialagent.data.comments.CommentSync
import com.lttbdd.socialagent.data.comments.CommentSyncRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
internal interface CommentSyncModule {
    @Binds fun bindCommentSync(repository: CommentSyncRepository): CommentSync
}
