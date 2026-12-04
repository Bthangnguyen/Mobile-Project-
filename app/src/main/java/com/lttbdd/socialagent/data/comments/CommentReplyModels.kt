package com.lttbdd.socialagent.data.comments

enum class ReplyTone { FRIENDLY, PROFESSIONAL, EMPATHETIC }
enum class ReplyFailure { COMMENT_UNAVAILABLE, POST_UNAVAILABLE, AI, ACCOUNT, PERMISSION, NETWORK, SEND, HANDED_OFF, DELIVERY_UNKNOWN }
class CommentReplyException(val failure: ReplyFailure) : Exception(failure.name)
enum class ReplySent { SAVED, STATUS_PENDING }
enum class ReplyDelivery { API, HANDED_OFF }
