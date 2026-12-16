package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.database.dao.DraftDao
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/** Mã lỗi an toàn khi sinh báo cáo tuần, không chứa thông điệp exception thô hay key. */
enum class WeeklyReportError {
    MISSING_API_KEY,
    AUTHENTICATION,
    RATE_LIMIT,
    NETWORK,
    TIMEOUT,
    CONTENT_BLOCKED,
    EMPTY_RESPONSE,
    BUDGET_DAILY_EXCEEDED,
    BUDGET_MONTHLY_EXCEEDED,
    BUDGET_UNAVAILABLE,
    BUDGET_EXCEEDED,
    PROVIDER,
    UNKNOWN,
}

/** Sự kiện phát ra trong quá trình tổng hợp số liệu và stream báo cáo tuần từ LLM. */
sealed interface WeeklyReportGenerationEvent {
    data class DigestReady(val digest: WeeklyMetricsDigest) : WeeklyReportGenerationEvent
    data object InsufficientData : WeeklyReportGenerationEvent
    data class Streaming(val accumulatedText: String) : WeeklyReportGenerationEvent
    data class Completed(
        val report: StoredWeeklyReport,
        val digest: WeeklyMetricsDigest,
        /** `true` khi báo cáo đã lưu bền vững vào DataStore; `false` khi chỉ giữ trong bộ nhớ do ghi lỗi. */
        val isSavedOffline: Boolean = true,
    ) : WeeklyReportGenerationEvent
    data class Failed(val error: WeeklyReportError) : WeeklyReportGenerationEvent
}

/**
 * Điều phối việc tổng hợp số liệu tăng trưởng từ Room ([MetricsDao], [PostDao], [DraftDao]),
 * gọi [LlmClient] với `LlmTask.WRITE_POST` và lưu bản báo cáo gần nhất vào [WeeklyReportStore].
 *
 * Tự động kế thừa toàn bộ chuỗi bảo vệ của `LlmModule`: chế độ Demo (#73), kiểm soát trần ngân
 * sách (#71), fallback nhà cung cấp (#72) và ghi nhận usage (#74).
 */
class WeeklyReportRepository(
    private val metricsDao: MetricsDao,
    private val postDao: PostDao,
    private val draftDao: DraftDao,
    private val llmClient: LlmClient,
    private val reportStore: WeeklyReportStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    /** Theo dõi bản báo cáo gần nhất đã lưu cục bộ để hiển thị ngay khi mở màn hình offline. */
    fun observeLatestReport(): Flow<StoredWeeklyReport?> = reportStore.observeLatest()

    /** Tổng hợp số liệu 7 ngày gần nhất so với 7 ngày liền trước từ Room (không gọi mạng). */
    suspend fun buildCurrentDigest(): WeeklyMetricsDigest = withContext(defaultDispatcher) {
        val nowMillis = now()
        val windowStart = nowMillis - (WeeklyMetricsDigestBuilder.WEEK_MILLIS * 2)
        val posts = postDao.observeAll().first()
        val drafts = draftDao.observeAll().first()
        val latestSnapshots = metricsDao.observeLatestPerPost().first()
        val windowSnapshots = metricsDao.observeBetween(windowStart, nowMillis).first()
        val baselineSnapshots = metricsDao.getLatestPerPostBefore(windowStart)
        val followerHistory = ChannelType.entries.associateWith { channel ->
            metricsDao.observeFollowerHistory(channel).first()
        }
        WeeklyMetricsDigestBuilder.build(
            nowMillis = nowMillis,
            posts = posts,
            latestSnapshots = latestSnapshots,
            windowSnapshots = windowSnapshots,
            baselineSnapshots = baselineSnapshots,
            followerHistoryByChannel = followerHistory,
            draftTextById = drafts.associate { it.id to it.text },
        )
    }

    /**
     * Sinh báo cáo tuần mới. Huỷ coroutine đang collect sẽ huỷ ngay lượt gọi [LlmClient.streamChat].
     * Khi chưa đủ số liệu thật (hoặc chỉ có bài Demo), phát [WeeklyReportGenerationEvent.InsufficientData]
     * và không gọi LLM.
     */
    fun generateWeeklyReport(language: ReportLanguage): Flow<WeeklyReportGenerationEvent> = flow {
        val digest = try {
            buildCurrentDigest()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emit(WeeklyReportGenerationEvent.Failed(WeeklyReportError.UNKNOWN))
            return@flow
        }

        if (!digest.hasSufficientData) {
            emit(WeeklyReportGenerationEvent.InsufficientData)
            return@flow
        }

        emit(WeeklyReportGenerationEvent.DigestReady(digest))

        val request = WeeklyReportPromptBuilder.build(digest, language)
        val buffer = StringBuilder()

        try {
            llmClient.streamChat(request).collect { chunk ->
                if (chunk.delta.isNotEmpty()) {
                    buffer.append(chunk.delta)
                    emit(WeeklyReportGenerationEvent.Streaming(buffer.toString()))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            emit(WeeklyReportGenerationEvent.Failed(mapFailure(e.failure)))
            return@flow
        } catch (_: Exception) {
            emit(WeeklyReportGenerationEvent.Failed(WeeklyReportError.UNKNOWN))
            return@flow
        }

        val finalContent = buffer.toString().trim()
        if (finalContent.isEmpty()) {
            emit(WeeklyReportGenerationEvent.Failed(WeeklyReportError.EMPTY_RESPONSE))
            return@flow
        }

        val stored = StoredWeeklyReport(
            content = finalContent,
            generatedAtMillis = now(),
            languageTag = language.tag,
        )
        val isSavedOffline = try {
            reportStore.save(stored)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        emit(
            WeeklyReportGenerationEvent.Completed(
                report = stored,
                digest = digest,
                isSavedOffline = isSavedOffline,
            ),
        )
    }.flowOn(defaultDispatcher)

    private fun mapFailure(failure: LlmFailure): WeeklyReportError = when (failure) {
        LlmFailure.MISSING_API_KEY,
        LlmFailure.MISSING_CONFIGURATION,
        -> WeeklyReportError.MISSING_API_KEY

        LlmFailure.AUTHENTICATION,
        LlmFailure.PERMISSION,
        -> WeeklyReportError.AUTHENTICATION

        LlmFailure.RATE_LIMIT -> WeeklyReportError.RATE_LIMIT
        LlmFailure.NETWORK -> WeeklyReportError.NETWORK
        LlmFailure.TIMEOUT -> WeeklyReportError.TIMEOUT
        LlmFailure.CONTENT_BLOCKED -> WeeklyReportError.CONTENT_BLOCKED

        LlmFailure.EMPTY_RESPONSE,
        LlmFailure.INCOMPLETE_RESPONSE,
        LlmFailure.INVALID_RESPONSE,
        -> WeeklyReportError.EMPTY_RESPONSE

        LlmFailure.BUDGET_DAILY_EXCEEDED -> WeeklyReportError.BUDGET_DAILY_EXCEEDED
        LlmFailure.BUDGET_MONTHLY_EXCEEDED -> WeeklyReportError.BUDGET_MONTHLY_EXCEEDED
        LlmFailure.BUDGET_UNAVAILABLE -> WeeklyReportError.BUDGET_UNAVAILABLE
        LlmFailure.BUDGET_EXCEEDED -> WeeklyReportError.BUDGET_EXCEEDED

        LlmFailure.SERVER,
        LlmFailure.HTTP,
        LlmFailure.PROVIDER,
        -> WeeklyReportError.PROVIDER

        LlmFailure.UNSUPPORTED_PROVIDER,
        LlmFailure.UNSUPPORTED_TASK,
        LlmFailure.INVALID_REQUEST,
        LlmFailure.UNCLASSIFIED,
        -> WeeklyReportError.UNKNOWN
    }
}
