package com.lttbdd.socialagent.di

import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Gắn các bản Fake vào hợp đồng trong core/.
 * Khi có implementation thật, chủ mảng thay đúng hàm @Provides của mình — code gọi không phải sửa.
 *
 * Hiện mọi hợp đồng đã có bản thật: `ContentAgent` ở [ContentAgentModule] (#121),
 * `SocialChannelClient` ở [SocialPublishingModule] (#110). Các bản Fake vẫn giữ trong `data/fake/` cho test.
 */
@Module
@InstallIn(SingletonComponent::class)
object FakeDataModule
