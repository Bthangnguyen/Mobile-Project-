package com.lttbdd.socialagent.di

import android.content.Context
import com.lttbdd.socialagent.core.ai.ContentAgent
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.data.ai.AgentLogRecorder
import com.lttbdd.socialagent.data.ai.ApiKeySource
import com.lttbdd.socialagent.data.ai.ChannelImageRequest
import com.lttbdd.socialagent.data.ai.ContentAgentImpl
import com.lttbdd.socialagent.data.ai.DraftImageFiles
import com.lttbdd.socialagent.data.ai.DraftImages
import com.lttbdd.socialagent.data.ai.LlmConfigurationSource
import com.lttbdd.socialagent.data.ai.LlmParagraphRewriter
import com.lttbdd.socialagent.data.ai.LoggingContentAgent
import com.lttbdd.socialagent.data.ai.ProviderImageApi
import com.lttbdd.socialagent.data.ai.SavingContentAgent
import com.lttbdd.socialagent.data.ai.llmChannelSubAgents
import com.lttbdd.socialagent.data.demo.DemoModeStore
import com.lttbdd.socialagent.data.review.DraftReviewRepository
import com.lttbdd.socialagent.data.source.SourceArticleRepository
import com.lttbdd.socialagent.data.source.SourceAttachingContentAgent
import com.lttbdd.socialagent.data.usage.BudgetCheck
import com.lttbdd.socialagent.data.usage.BudgetGuard
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import okhttp3.OkHttpClient

@Module
@InstallIn(SingletonComponent::class)
object ContentAgentModule {
    @Provides
    @Singleton
    fun contentAgent(
        @ApplicationContext context: Context,
        drafts: DraftReviewRepository,
        llm: LlmClient,
        configurations: LlmConfigurationSource,
        keys: ApiKeySource,
        demoMode: DemoModeStore,
        logRecorder: AgentLogRecorder,
        budgetGuard: BudgetGuard,
        sourceArticles: SourceArticleRepository,
    ): ContentAgent {
        val http = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .readTimeout(90, TimeUnit.SECONDS)
            .build()
        val files = DraftImageFiles(context)
        // Chế độ Demo (#73): phần chữ đã đi qua DemoAwareLlmClient; phần ảnh cũng không được gọi API có phí.
        val images = DraftImages(
            configurations,
            keys,
            ProviderImageApi(http),
            files,
            files,
            // Trần ngân sách (#71): chạm trần thì không gọi API ảnh có phí, dùng template cục bộ.
            remoteAllowed = { !demoMode.isEnabled() && budgetGuard.check() is BudgetCheck.Allowed },
        )
        val rewriter = LlmParagraphRewriter(llm)
        val agent = ContentAgentImpl(
            subAgents = llmChannelSubAgents(llm, images),
            // regenerateImage dùng thân bài làm mô tả ảnh và nằm ngoài phiên lưu của SavingContentAgent:
            // bên gọi phải lưu qua DraftEditorRepository.saveRegeneratedImage để ảnh cũ được dọn, tránh mồ côi.
            createImage = { draft ->
                images.create(ChannelImageRequest(draft.topicId, draft.channel, draft.text, draft.text))
            },
            rewrite = rewriter::rewrite,
        )
        val savingAgent = SavingContentAgent(agent, discardImage = files::discard) { draft ->
            drafts.saveAgentDraft(draft).getOrThrow()
        }
        val loggingAgent = LoggingContentAgent(delegate = savingAgent, recorder = logRecorder)
        // Nhập bằng URL (#58): gắn lại bài nguồn theo brief.id vì Bundle điều hướng không mang nội dung bài.
        return SourceAttachingContentAgent(delegate = loggingAgent, sources = sourceArticles)
    }
}
