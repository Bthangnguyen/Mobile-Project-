package com.lttbdd.socialagent.di

import android.content.Context
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.data.ai.ApiKeySource
import com.lttbdd.socialagent.data.ai.BudgetLlmClient
import com.lttbdd.socialagent.data.ai.CatalogFallbackProviderSelector
import com.lttbdd.socialagent.data.ai.DataStoreFallbackPreferenceStore
import com.lttbdd.socialagent.data.ai.DataStoreTaskModelSelectionStore
import com.lttbdd.socialagent.data.ai.FallbackLlmClient
import com.lttbdd.socialagent.data.ai.FallbackPreferenceStore
import com.lttbdd.socialagent.data.ai.GeminiClient
import com.lttbdd.socialagent.data.ai.LlmBudgetDecision
import com.lttbdd.socialagent.data.ai.LlmBudgetGate
import com.lttbdd.socialagent.data.ai.LlmConfigurationSource
import com.lttbdd.socialagent.data.ai.LlmUsageRecorder
import com.lttbdd.socialagent.data.ai.OkHttpSseTransport
import com.lttbdd.socialagent.data.ai.OpenAiClient
import com.lttbdd.socialagent.data.ai.ProviderKeyAvailability
import com.lttbdd.socialagent.data.ai.RoutingLlmClient
import com.lttbdd.socialagent.data.ai.TaskModelResolver
import com.lttbdd.socialagent.data.ai.TaskModelSelectionStore
import com.lttbdd.socialagent.data.apikeys.ApiKeyStore
import com.lttbdd.socialagent.data.apikeys.KeyStorageStatus
import com.lttbdd.socialagent.data.demo.DemoAwareLlmClient
import com.lttbdd.socialagent.data.demo.DemoModeStore
import com.lttbdd.socialagent.data.fake.FakeLlmClient
import com.lttbdd.socialagent.data.usage.BudgetCheck
import com.lttbdd.socialagent.data.usage.BudgetGuard
import com.lttbdd.socialagent.data.usage.UsagePeriod
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import okhttp3.OkHttpClient
import okhttp3.sse.EventSources

@Module
@InstallIn(SingletonComponent::class)
object LlmModule {
    /** Lựa chọn model theo loại việc (#54), lưu bền vững; không chứa key. */
    @Provides
    @Singleton
    fun taskModelStore(@ApplicationContext context: Context): TaskModelSelectionStore =
        DataStoreTaskModelSelectionStore(context)

    /** Có tự chuyển sang nhà cung cấp phụ khi lỗi hay không (#72); không chứa key. */
    @Provides
    @Singleton
    fun fallbackPreference(@ApplicationContext context: Context): FallbackPreferenceStore =
        DataStoreFallbackPreferenceStore(context)

    /** Chỉ hỏi trạng thái key, không bao giờ đọc nội dung key. */
    @Provides
    fun providerKeyAvailability(store: ApiKeyStore): ProviderKeyAvailability =
        ProviderKeyAvailability { provider -> store.status(provider) == KeyStorageStatus.CONFIGURED }

    @Provides
    @Singleton
    fun taskModelResolver(store: TaskModelSelectionStore, keys: ProviderKeyAvailability): TaskModelResolver =
        TaskModelResolver(store, keys)

    @Provides
    fun configurations(resolver: TaskModelResolver): LlmConfigurationSource = resolver

    /** Đọc secure storage ngay trước mỗi request; không giữ key cũ sau khi thay/xóa. */
    @Provides
    fun apiKeys(store: ApiKeyStore): ApiKeySource = ApiKeySource { provider -> store.read(provider) }

    @Provides
    @Singleton
    fun llmClient(
        configurations: LlmConfigurationSource,
        keys: ApiKeySource,
        keyAvailability: ProviderKeyAvailability,
        fallbackPreference: FallbackPreferenceStore,
        usageRecorder: LlmUsageRecorder,
        demoMode: DemoModeStore,
        budgetGuard: BudgetGuard,
    ): LlmClient {
        // Client riêng cho LLM, không ảnh hưởng HTTP/DI của mảng khác. Không có interceptor ghi log.
        val http = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
        val transport = OkHttpSseTransport(EventSources.createFactory(http))
        val adapters = setOf(OpenAiClient(transport), GeminiClient(transport))
        // #72: mỗi lượt gọi dựng router theo cấu hình cố định (chính, rồi phụ nếu cần), nên lượt phụ chọn theo đúng
        // nhà cung cấp lượt chính đã dùng. #74: mọi router đều ghi usage cuối của lượt gọi thật (UsageModule), nên
        // lượt chuyển sang nhà cung cấp phụ được ghi đúng provider/model đã thực sự dùng; lượt thất bại ở router
        // chính không có usage cuối nên không bị ghi trùng.
        val real = FallbackLlmClient(
            configurations = configurations,
            selector = CatalogFallbackProviderSelector(keyAvailability),
            router = { source -> RoutingLlmClient(source, keys, adapters, usageRecorder) },
            preference = fallbackPreference,
        )
        // Trần ngân sách (#71): bọc ngoài FallbackLlmClient để khi chạm trần không gọi cả nhà cung cấp chính lẫn phụ,
        // và đặt bên trong DemoAwareLlmClient nên chế độ Demo (#73) không bị chặn.
        val budgeted = BudgetLlmClient(
            real,
            LlmBudgetGate {
                when (val check = budgetGuard.check()) {
                    BudgetCheck.Allowed -> LlmBudgetDecision.ALLOWED
                    is BudgetCheck.Exceeded -> when (check.period) {
                        UsagePeriod.TODAY -> LlmBudgetDecision.DAILY_EXCEEDED
                        UsagePeriod.THIS_MONTH -> LlmBudgetDecision.MONTHLY_EXCEEDED
                    }
                    BudgetCheck.Unavailable -> LlmBudgetDecision.UNAVAILABLE
                }
            },
        )
        // Chế độ Demo (#73): bật thì dùng LLM giả, không cần key và không gọi nhà cung cấp (kể cả nhà cung cấp phụ).
        // Lượt gọi Demo không đi qua router nên không được ghi vào thống kê token/chi phí.
        return DemoAwareLlmClient(real = budgeted, demo = FakeLlmClient(), demoMode = demoMode)
    }
}
