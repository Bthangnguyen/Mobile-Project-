package com.lttbdd.socialagent.di

import com.lttbdd.socialagent.data.analytics.PostMetricsRepository
import com.lttbdd.socialagent.data.analytics.PostMetricsSource
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
internal abstract class PostMetricsModule {
    @Binds abstract fun source(repository: PostMetricsRepository): PostMetricsSource
}
