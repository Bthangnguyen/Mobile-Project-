package com.lttbdd.socialagent.feature.compose

import androidx.annotation.StringRes
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.suggestion.SuggestionFailure

/** Ánh xạ mã lỗi gợi ý topic (#61) sang chuỗi EN/VI; không hiển thị key, prompt hay response thô. */
object TopicSuggestionMessages {

    @StringRes
    fun errorRes(failure: SuggestionFailure): Int = when (failure) {
        SuggestionFailure.NO_SOURCES -> R.string.topic_suggestions_error_no_sources
        SuggestionFailure.NO_NETWORK -> R.string.topic_suggestions_error_no_network
        SuggestionFailure.AI_NOT_CONFIGURED -> R.string.topic_suggestions_error_ai_not_configured
        SuggestionFailure.AI_MISSING_KEY -> R.string.topic_suggestions_error_ai_missing_key
        SuggestionFailure.AI_AUTH -> R.string.topic_suggestions_error_ai_auth
        SuggestionFailure.AI_BUDGET -> R.string.topic_suggestions_error_ai_budget
        SuggestionFailure.AI_RATE_LIMIT -> R.string.topic_suggestions_error_ai_rate_limit
        SuggestionFailure.AI_NETWORK -> R.string.topic_suggestions_error_ai_network
        SuggestionFailure.AI_BLOCKED -> R.string.topic_suggestions_error_ai_blocked
        SuggestionFailure.AI_PROVIDER -> R.string.topic_suggestions_error_ai_provider
        SuggestionFailure.INVALID_RESPONSE -> R.string.topic_suggestions_error_invalid_response
        SuggestionFailure.UNKNOWN -> R.string.topic_suggestions_error_unknown
    }

    @StringRes
    fun channelRes(channel: ChannelType): Int = when (channel) {
        ChannelType.FACEBOOK -> R.string.compose_channel_facebook
        ChannelType.LINKEDIN -> R.string.compose_channel_linkedin
    }
}
