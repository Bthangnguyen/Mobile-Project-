package com.lttbdd.socialagent.feature.comments

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.data.comments.CommentReplyException
import com.lttbdd.socialagent.data.comments.CommentReplyOperations
import com.lttbdd.socialagent.data.comments.ReplyDelivery
import com.lttbdd.socialagent.data.comments.ReplyFailure
import com.lttbdd.socialagent.data.comments.ReplyLanguage
import com.lttbdd.socialagent.data.comments.ReplySent
import com.lttbdd.socialagent.data.comments.ReplyTone
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyDecision
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CommentReplyState(
    val comment: Comment? = null,
    val pendingReview: AutoReplyDecision? = null,
    val reviewUnavailable: Boolean = false,
    val delivery: ReplyDelivery? = null,
    val postText: String? = null,
    val tone: ReplyTone = ReplyTone.FRIENDLY,
    val language: ReplyLanguage = ReplyLanguage.COMMENT,
    val text: String = "",
    val isLoading: Boolean = false,
    val isGenerating: Boolean = false,
    val isSending: Boolean = false,
    val sent: ReplySent? = null,
    val error: ReplyFailure? = null,
) {
    val busy: Boolean get() = isLoading || isGenerating || isSending
    val canSuggest: Boolean get() = comment != null && !postText.isNullOrBlank() && !busy && sent == null
    val canSend: Boolean get() = !reviewUnavailable && pendingReview == null && comment?.status != CommentStatus.REPLIED && error != ReplyFailure.DELIVERY_UNKNOWN && delivery == ReplyDelivery.API && comment != null && text.isNotBlank() && !busy && sent == null
    val canHandOff: Boolean get() = delivery == ReplyDelivery.HANDED_OFF &&
        comment?.channel == ChannelType.LINKEDIN && text.isNotBlank() && !busy && sent == null
    // Banner bàn giao đã giải thích lỗi quyền; vẫn giữ lỗi AI, mạng và bài gốc độc lập.
    val displayError: ReplyFailure? get() = error.takeUnless {
        delivery == ReplyDelivery.HANDED_OFF && (it == ReplyFailure.PERMISSION || it == ReplyFailure.HANDED_OFF)
    }
}

data class CommentReplyHandoff(val text: String, val postUrl: String)

@HiltViewModel
class CommentReplyViewModel @Inject constructor(
    private val repository: CommentReplyOperations,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val mutableState = MutableStateFlow(CommentReplyState())
    val uiState = mutableState.asStateFlow()

    init {
        retryContext()
    }

    fun retryContext() {
        if (uiState.value.busy || uiState.value.sent != null) return
        mutableState.update { it.copy(isLoading = true, delivery = null, error = null, reviewUnavailable = true) }
        viewModelScope.launch {
            try {
                val comment = uiState.value.comment ?: run {
                    val channel = runCatching { ChannelType.valueOf(savedState.get<String>("channel").orEmpty()) }.getOrNull()
                    val id = savedState.get<String>("commentId")
                    if (channel == null || id == null) throw CommentReplyException(ReplyFailure.COMMENT_UNAVAILABLE)
                    repository.find(channel, id) ?: throw CommentReplyException(ReplyFailure.COMMENT_UNAVAILABLE)
                }
                mutableState.update { it.copy(comment = comment) }
                val review = repository.pendingReview(comment)
                mutableState.update { it.copy(pendingReview = review, reviewUnavailable = false) }
                val delivery = repository.delivery(comment)
                mutableState.update { it.copy(delivery = delivery) }
                val post = repository.postText(comment).takeIf(String::isNotBlank)
                    ?: throw CommentReplyException(ReplyFailure.POST_UNAVAILABLE)
                mutableState.update { it.copy(postText = post) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableState.update {
                    val permissionDenied = !it.reviewUnavailable && it.comment?.channel == ChannelType.LINKEDIN &&
                        e is CommentReplyException && e.failure == ReplyFailure.PERMISSION
                    it.copy(
                        delivery = if (permissionDenied) ReplyDelivery.HANDED_OFF else it.delivery,
                        error = when {
                            it.comment == null -> ReplyFailure.COMMENT_UNAVAILABLE
                            it.reviewUnavailable -> ReplyFailure.DELIVERY_UNKNOWN
                            e is CommentReplyException -> e.failure
                            it.delivery == null -> ReplyFailure.ACCOUNT
                            else -> ReplyFailure.POST_UNAVAILABLE
                        },
                    )
                }
            } finally {
                mutableState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun resolveReview(wasSent: Boolean, expected: AutoReplyDecision) {
        val state = uiState.value
        if (state.busy || state.pendingReview != expected) return
        val comment = state.comment ?: return
        mutableState.update { it.copy(isLoading = true) }
        viewModelScope.launch {
            try {
                val result = repository.resolveReview(comment, expected, wasSent)
                val latest = repository.find(comment.channel, comment.id) ?: comment
                val review = repository.pendingReview(latest)
                mutableState.update { it.copy(comment = latest, pendingReview = review, sent = result, error = null, reviewUnavailable = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                try {
                    val latest = repository.find(comment.channel, comment.id) ?: comment
                    val review = repository.pendingReview(latest)
                    mutableState.update { it.copy(comment = latest, pendingReview = review, reviewUnavailable = false,
                        sent = if (latest.status == CommentStatus.REPLIED) ReplySent.SAVED else it.sent,
                        error = if (review != null) ReplyFailure.DELIVERY_UNKNOWN else ReplyFailure.SEND) }
                } catch (e: CancellationException) { throw e } catch (_: Exception) {
                    mutableState.update { it.copy(error = ReplyFailure.DELIVERY_UNKNOWN, reviewUnavailable = true) }
                }
            } finally {
                mutableState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun selectTone(tone: ReplyTone) {
        if (!uiState.value.busy && uiState.value.sent == null) mutableState.update { it.copy(tone = tone) }
    }

    fun edit(text: String) {
        if (!uiState.value.busy && uiState.value.sent == null) mutableState.update { it.copy(text = text) }
    }

    fun reviewPostUrl(): String? {
        val comment = uiState.value.comment ?: return null
        val id = comment.remotePostId
        return when (comment.channel) {
            ChannelType.FACEBOOK -> if (Regex("[0-9]+(?:_[0-9]+)?").matches(id)) {
                if ('_' in id) "https://www.facebook.com/${id.substringBefore('_')}/posts/${id.substringAfter('_')}"
                else "https://www.facebook.com/$id"
            } else null
            ChannelType.LINKEDIN -> if (Regex("urn:li:(?:share|ugcPost|activity):[0-9]+").matches(id)) {
                "https://www.linkedin.com/feed/update/$id/"
            } else null
        }
    }

    /** Chỉ chuẩn bị dữ liệu để người dùng sao chép/mở bài; không gửi và không cập nhật REPLIED. */
    fun handoff(): CommentReplyHandoff? {
        val state = uiState.value
        if (!state.canHandOff) return null
        val postId = state.comment?.remotePostId
            ?.takeIf { Regex("urn:li:(?:share|ugcPost|activity):[0-9]+").matches(it) } ?: return null
        return CommentReplyHandoff(state.text, "https://www.linkedin.com/feed/update/$postId/")
    }

    fun selectLanguage(language: ReplyLanguage) {
        if (!uiState.value.busy && uiState.value.sent == null) mutableState.update { it.copy(language = language) }
    }

    fun suggest(language: String = uiState.value.language.code) {
        val state = uiState.value
        if (!state.canSuggest) return
        val comment = checkNotNull(state.comment)
        val post = checkNotNull(state.postText)
        // Khóa ngay trước launch để cả hai lần bấm trong cùng frame cũng chỉ tạo một yêu cầu.
        mutableState.update { it.copy(isGenerating = true, error = null) }
        viewModelScope.launch {
            try {
                val reply = repository.suggest(comment, post, state.tone, language)
                if (reply.isBlank()) throw CommentReplyException(ReplyFailure.AI)
                mutableState.update { it.copy(text = reply) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableState.update { it.copy(error = (e as? CommentReplyException)?.failure ?: ReplyFailure.AI) }
            } finally {
                mutableState.update { it.copy(isGenerating = false) }
            }
        }
    }

    fun send() {
        val state = uiState.value
        if (!state.canSend) return
        val comment = checkNotNull(state.comment)
        // Chốt đúng nội dung mới nhất tại lần bấm Gửi; AI không bao giờ gọi hàm này.
        mutableState.update { it.copy(isSending = true, error = null) }
        viewModelScope.launch {
            try {
                val result = repository.send(comment, state.text)
                mutableState.update { it.copy(sent = result, comment = comment.copy(status = CommentStatus.REPLIED)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failure = when (e) {
                    is CommentReplyException -> e.failure
                    is IOException -> ReplyFailure.NETWORK
                    else -> ReplyFailure.SEND
                }
                // Bất kỳ lỗi gửi nào cũng có thể xảy ra sau khi beforeSend đã lưu UNKNOWN.
                var reviewReadFailed = false
                try {
                    val review = repository.pendingReview(comment)
                    mutableState.update { it.copy(pendingReview = review, reviewUnavailable = false) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Không mở lại Gửi khi chưa đọc được biên nhận; người dùng có thể thử tải lại.
                    reviewReadFailed = true
                }
                val handedOff = failure == ReplyFailure.HANDED_OFF ||
                    (comment.channel == ChannelType.LINKEDIN && failure == ReplyFailure.PERMISSION)
                mutableState.update {
                    it.copy(reviewUnavailable = reviewReadFailed, error = if (reviewReadFailed) ReplyFailure.DELIVERY_UNKNOWN else failure, delivery = if (handedOff) ReplyDelivery.HANDED_OFF else it.delivery)
                }
            } finally {
                mutableState.update { it.copy(isSending = false) }
            }
        }
    }
}
