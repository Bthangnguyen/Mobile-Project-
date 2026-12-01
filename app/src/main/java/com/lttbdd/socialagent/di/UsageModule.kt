package com.lttbdd.socialagent.di

import com.lttbdd.socialagent.core.database.dao.LlmUsageDao
import android.content.Context
import com.lttbdd.socialagent.data.ai.LlmUsageRecorder
import com.lttbdd.socialagent.data.usage.BudgetGuard
import com.lttbdd.socialagent.data.usage.BudgetStore
import com.lttbdd.socialagent.data.usage.DataStoreBudgetStore
import com.lttbdd.socialagent.data.usage.RoomLlmUsageRecorder
import com.lttbdd.socialagent.data.usage.RoomUsageRepository
import com.lttbdd.socialagent.data.usage.SystemUsageTimeSource
import com.lttbdd.socialagent.data.usage.UsageRepository
import com.lttbdd.socialagent.data.usage.UsageTimeSource
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Thống kê token và chi phí LLM theo ngày/tháng (F8, #74). */
@Module
@InstallIn(SingletonComponent::class)
object UsageModule {
    @Provides
    fun timeSource(): UsageTimeSource = SystemUsageTimeSource

    /** Router (`LlmModule`) ghi usage qua binding này. */
    @Provides
    @Singleton
    fun usageRecorder(dao: LlmUsageDao, time: UsageTimeSource): LlmUsageRecorder = RoomLlmUsageRecorder(dao, time)

    @Provides
    @Singleton
    fun usageRepository(
        dao: LlmUsageDao,
        time: UsageTimeSource,
        budgetStore: BudgetStore,
    ): UsageRepository = RoomUsageRepository(
        dao = dao,
        time = time,
        onBeforeClear = budgetStore::recordClearedEntries,
    )

    /** Trần chi phí ngày/tháng (#71); chỉ lưu trần và phần chi giữ lại theo kỳ trong DataStore. */
    @Provides
    @Singleton
    fun budgetStore(@ApplicationContext context: Context): BudgetStore = DataStoreBudgetStore(context)

    /** Client LLM (`LlmModule`) và bước sinh ảnh (`ContentAgentModule`) đọc trần qua đây trước mỗi lệnh gọi tốn phí. */
    @Provides
    @Singleton
    fun budgetGuard(
        usage: UsageRepository,
        store: BudgetStore,
        time: UsageTimeSource,
    ): BudgetGuard = BudgetGuard(usage, store, time)
}
