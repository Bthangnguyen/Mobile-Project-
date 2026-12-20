package com.lttbdd.socialagent.data.suggestion

import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Gợi ý topic cho màn Tạo bài (F3 [N], #61). */
interface TopicSuggestionRepository {
    /**
     * Lượt gợi ý gần nhất đã lưu; null khi chưa có hoặc không đọc được.
     * Không bao giờ trả gợi ý dựa trên bài đã bị xoá khỏi máy (ví dụ sau khi ngắt kết nối kênh).
     */
    suspend fun cached(): TopicSuggestionSet?

    /**
     * Tạo lượt gợi ý mới theo [language] và lưu lại. Mỗi lần gọi tối đa một request LLM.
     * Lỗi ném [SuggestionException]; lượt đã lưu trước đó được giữ nguyên khi lỗi.
     */
    suspend fun generate(language: ContentLanguage): TopicSuggestionSet
}

/**
 * Luồng tạo gợi ý:
 * 1. Không có mạng: báo [SuggestionFailure.NO_NETWORK] ngay, không đọc nguồn, không gọi AI.
 * 2. Đọc song song top bài (Room) và xu hướng (RSS). Nguồn nào lỗi/rỗng thì ghi vào
 *    [TopicSuggestionSet.missingSources].
 * 3. Cả hai nguồn rỗng: báo [SuggestionFailure.NO_SOURCES], không gọi AI.
 * 4. Gọi [TopicSuggester] đúng một lần; lỗi LLM được ánh xạ sang [SuggestionFailure] an toàn để hiển thị.
 * 5. Lưu kết quả vào cache; lưu lỗi thì vẫn trả kết quả (lần sau chỉ không xem lại được khi offline).
 *
 * Đọc cache ([cached]): gợi ý dựa trên bài không còn trong Room bị bỏ. Ngắt kết nối kênh xoá bài của kênh
 * đó khỏi Room (`ChannelDataCleanup`), nên hộp gợi ý không hiện lại trích đoạn bài của kênh vừa ngắt kết nối.
 */
class DefaultTopicSuggestionRepository(
    private val topPosts: TopPostsSource,
    private val trends: TrendSource,
    private val suggester: TopicSuggester,
    private val cache: TopicSuggestionCache,
    private val isOnline: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) : TopicSuggestionRepository {

    override suspend fun cached(): TopicSuggestionSet? {
        val stored = try {
            cache.load()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        } ?: return null
        return withoutRemovedPosts(stored)
    }

    /**
     * Bỏ gợi ý dựa trên bài không còn trong Room. Có gợi ý bị bỏ thì ghi đè cache bằng phần còn lại,
     * hoặc xoá hẳn khi không còn gợi ý nào, để trích đoạn bài cũ không nằm lại trên máy.
     * Không đọc được Room thì ẩn mọi gợi ý từ bài của người dùng nhưng không sửa cache (lỗi có thể chỉ tạm thời).
     */
    private suspend fun withoutRemovedPosts(set: TopicSuggestionSet): TopicSuggestionSet? {
        if (set.suggestions.none { it.source is SuggestionSource.OwnPost }) return set
        val available = try {
            topPosts.publishedPostKeys()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        val kept = set.suggestions.filter { suggestion ->
            val source = suggestion.source
            source !is SuggestionSource.OwnPost || (available != null && source.key in available)
        }
        if (kept.size == set.suggestions.size) return set

        val pruned = if (kept.isEmpty()) null else set.copy(suggestions = kept)
        if (available != null) {
            try {
                if (pruned == null) cache.clear() else cache.save(pruned)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Lần mở sau sẽ lọc lại; vẫn không hiển thị gợi ý của bài đã bị xoá.
            }
        }
        return pruned
    }

    override suspend fun generate(language: ContentLanguage): TopicSuggestionSet {
        if (!isOnline()) throw SuggestionException(SuggestionFailure.NO_NETWORK)

        val (posts, trendItems) = coroutineScope {
            val postsJob = async { orEmpty { topPosts.topPosts() } }
            val trendsJob = async { orEmpty { trends.fetch(language) } }
            postsJob.await() to trendsJob.await()
        }
        if (posts.isEmpty() && trendItems.isEmpty()) throw SuggestionException(SuggestionFailure.NO_SOURCES)

        val suggestions = try {
            suggester.suggest(language, posts, trendItems)
        } catch (error: LlmException) {
            throw SuggestionException(failureOf(error.failure))
        }
        val set = TopicSuggestionSet(
            suggestions = suggestions,
            createdAtMillis = now(),
            language = language,
            missingSources = buildSet {
                if (posts.isEmpty()) add(MissingSource.OWN_POSTS)
                if (trendItems.isEmpty()) add(MissingSource.TRENDS)
            },
        )
        try {
            cache.save(set)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Không lưu được cache thì vẫn hiển thị kết quả vừa tạo.
        }
        return set
    }

    private suspend fun <T> orEmpty(load: suspend () -> List<T>): List<T> = try {
        load()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        emptyList()
    }

    companion object {
        /** Ánh xạ lỗi LLM sang mã hiển thị; không mang theo thông điệp gốc. */
        fun failureOf(failure: LlmFailure): SuggestionFailure = when (failure) {
            LlmFailure.MISSING_CONFIGURATION,
            LlmFailure.UNSUPPORTED_PROVIDER,
            LlmFailure.UNSUPPORTED_TASK,
            -> SuggestionFailure.AI_NOT_CONFIGURED

            LlmFailure.MISSING_API_KEY -> SuggestionFailure.AI_MISSING_KEY
            LlmFailure.AUTHENTICATION, LlmFailure.PERMISSION -> SuggestionFailure.AI_AUTH

            LlmFailure.BUDGET_EXCEEDED,
            LlmFailure.BUDGET_DAILY_EXCEEDED,
            LlmFailure.BUDGET_MONTHLY_EXCEEDED,
            LlmFailure.BUDGET_UNAVAILABLE,
            -> SuggestionFailure.AI_BUDGET

            LlmFailure.RATE_LIMIT -> SuggestionFailure.AI_RATE_LIMIT
            LlmFailure.NETWORK, LlmFailure.TIMEOUT -> SuggestionFailure.AI_NETWORK
            LlmFailure.CONTENT_BLOCKED -> SuggestionFailure.AI_BLOCKED
            LlmFailure.SERVER, LlmFailure.HTTP, LlmFailure.PROVIDER -> SuggestionFailure.AI_PROVIDER

            LlmFailure.INVALID_RESPONSE,
            LlmFailure.EMPTY_RESPONSE,
            LlmFailure.INCOMPLETE_RESPONSE,
            -> SuggestionFailure.INVALID_RESPONSE

            // INVALID_REQUEST, UNCLASSIFIED và mã lỗi thêm sau này: thông báo chung, không lộ chi tiết.
            else -> SuggestionFailure.UNKNOWN
        }
    }
}
