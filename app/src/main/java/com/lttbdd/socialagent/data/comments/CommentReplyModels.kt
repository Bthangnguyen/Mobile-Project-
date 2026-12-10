package com.lttbdd.socialagent.data.comments

enum class ReplyTone { FRIENDLY, PROFESSIONAL, EMPATHETIC }
enum class ReplyLanguage(val code: String) { COMMENT("auto"), VI("vi"), EN("en") }
enum class ReplyFailure {
    COMMENT_UNAVAILABLE, POST_UNAVAILABLE, AI, ACCOUNT, PERMISSION, NETWORK, SEND, HANDED_OFF, DELIVERY_UNKNOWN,
    AI_MISSING_KEY, AI_CONFIGURATION, AI_AUTHENTICATION, AI_PERMISSION, AI_RATE_LIMIT, AI_TIMEOUT, AI_NETWORK,
    AI_CONTENT_BLOCKED, AI_BUDGET_DAILY, AI_BUDGET_MONTHLY, AI_BUDGET, AI_BUDGET_UNAVAILABLE, AI_DEMO,
}
class CommentReplyException(val failure: ReplyFailure) : Exception(failure.name)
enum class ReplySent { SAVED, STATUS_PENDING }
enum class ReplyDelivery { API, HANDED_OFF }
