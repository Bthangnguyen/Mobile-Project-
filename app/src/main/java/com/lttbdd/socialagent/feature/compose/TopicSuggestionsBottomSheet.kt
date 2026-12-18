package com.lttbdd.socialagent.feature.compose

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.setFragmentResult
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.data.suggestion.MissingSource
import com.lttbdd.socialagent.data.suggestion.SuggestionSource
import com.lttbdd.socialagent.data.suggestion.TopicSuggestion
import com.lttbdd.socialagent.data.suggestion.TopicSuggestionSet
import com.lttbdd.socialagent.databinding.BottomSheetTopicSuggestionsBinding
import com.lttbdd.socialagent.databinding.ItemTopicSuggestionBinding
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Hộp Gợi ý topic trên màn Tạo bài (F3 [N], Issue #61).
 *
 * Sheet chỉ hiển thị state của [TopicSuggestionsViewModel] và chuyển sự kiện. Chọn một gợi ý thì gửi topic về
 * [ComposeFragment] qua Fragment Result API ([REQUEST_KEY]) rồi đóng; không điền trường nào khác và không chạy agent.
 * Đóng hộp khi đang tạo sẽ hủy ViewModel, nên hủy luôn request AI.
 */
@AndroidEntryPoint
class TopicSuggestionsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetTopicSuggestionsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: TopicSuggestionsViewModel by viewModels()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = BottomSheetTopicSuggestionsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ViewCompat.setAccessibilityHeading(binding.tvTopicSuggestionsTitle, true)
        binding.btnCancelSuggestions.setOnClickListener { viewModel.onCancel() }
        binding.btnRefreshSuggestions.setOnClickListener { viewModel.onGenerate() }
        binding.btnSuggestionsAction.setOnClickListener { viewModel.onGenerate() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { render(it) }
            }
        }
    }

    private fun render(state: TopicSuggestionsUiState) {
        binding.loadingSuggestions.isVisible =
            state is TopicSuggestionsUiState.Loading || state is TopicSuggestionsUiState.Initial
        binding.btnCancelSuggestions.isVisible = state is TopicSuggestionsUiState.Loading
        binding.contentSuggestions.isVisible = state is TopicSuggestionsUiState.Content
        binding.messageSuggestions.isVisible = state is TopicSuggestionsUiState.Empty ||
            state is TopicSuggestionsUiState.Error ||
            state is TopicSuggestionsUiState.Cancelled

        when (state) {
            TopicSuggestionsUiState.Initial, TopicSuggestionsUiState.Loading -> Unit
            is TopicSuggestionsUiState.Content -> renderContent(state)
            TopicSuggestionsUiState.Empty -> renderMessage(
                title = getString(R.string.topic_suggestions_empty_title),
                message = getString(R.string.topic_suggestions_empty_body),
                action = R.string.topic_suggestions_retry,
            )
            is TopicSuggestionsUiState.Error -> renderMessage(
                title = null,
                message = getString(TopicSuggestionMessages.errorRes(state.failure)),
                action = R.string.topic_suggestions_retry,
            )
            TopicSuggestionsUiState.Cancelled -> renderMessage(
                title = null,
                message = getString(R.string.topic_suggestions_cancelled),
                action = R.string.topic_suggestions_generate,
            )
        }
    }

    private fun renderMessage(title: String?, message: String, action: Int) {
        binding.tvSuggestionsMessageTitle.isVisible = title != null
        binding.tvSuggestionsMessageTitle.text = title
        binding.tvSuggestionsMessage.text = message
        binding.btnSuggestionsAction.setText(action)
    }

    private fun renderContent(state: TopicSuggestionsUiState.Content) {
        val set = state.set
        binding.tvSuggestionsUpdatedAt.text = getString(
            R.string.topic_suggestions_updated_at,
            DateUtils.formatDateTime(
                requireContext(),
                set.createdAtMillis,
                DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NUMERIC_DATE,
            ),
        )
        val missing = missingSourceText(set)
        binding.tvSuggestionsMissingSource.isVisible = missing != null
        binding.tvSuggestionsMissingSource.text = missing

        val refreshError = state.refreshError
        binding.tvSuggestionsRefreshError.isVisible = refreshError != null
        if (refreshError != null) {
            binding.tvSuggestionsRefreshError.text = getString(
                R.string.topic_suggestions_refresh_failed,
                getString(TopicSuggestionMessages.errorRes(refreshError)),
            )
        }

        binding.suggestionsContainer.removeAllViews()
        set.suggestions.forEach { suggestion -> addSuggestion(suggestion) }
    }

    private fun missingSourceText(set: TopicSuggestionSet): String? = when {
        MissingSource.OWN_POSTS in set.missingSources -> getString(R.string.topic_suggestions_missing_own_posts)
        MissingSource.TRENDS in set.missingSources -> getString(R.string.topic_suggestions_missing_trends)
        else -> null
    }

    private fun addSuggestion(suggestion: TopicSuggestion) {
        val item = ItemTopicSuggestionBinding.inflate(layoutInflater, binding.suggestionsContainer, true)
        item.tvSuggestionTopic.text = suggestion.topic
        item.tvSuggestionReason.text = suggestion.reason

        val (sourceText, link, openLabel) = when (val source = suggestion.source) {
            is SuggestionSource.OwnPost -> Triple(
                getString(
                    R.string.topic_suggestions_source_own_post,
                    getString(TopicSuggestionMessages.channelRes(source.channel)),
                    source.excerpt,
                ),
                source.url,
                R.string.topic_suggestions_open_post,
            )
            is SuggestionSource.Trend -> Triple(
                getString(R.string.topic_suggestions_source_trend, source.sourceName, source.title),
                source.link,
                R.string.topic_suggestions_open_link,
            )
        }
        item.tvSuggestionSource.text = sourceText
        // Tầng dữ liệu chỉ giữ gợi ý có nguồn mở được, nên nút mở nguồn luôn hiện.
        item.btnOpenSuggestionSource.setText(openLabel)
        item.btnOpenSuggestionSource.setOnClickListener { openLink(link) }

        item.btnUseSuggestion.contentDescription =
            getString(R.string.topic_suggestions_use_description, suggestion.topic)
        item.btnUseSuggestion.setOnClickListener {
            setFragmentResult(REQUEST_KEY, bundleOf(RESULT_TOPIC to suggestion.topic))
            dismiss()
        }
    }

    /** Mở link bằng trình duyệt hoặc app mạng xã hội; chỉ link `http`/`https` (đã lọc ở tầng dữ liệu). */
    private fun openLink(link: String) {
        val uri = link.toUri()
        if (uri.scheme != "https" && uri.scheme != "http") return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(requireContext(), R.string.topic_suggestions_open_failed, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "TopicSuggestionsBottomSheet"
        const val REQUEST_KEY = "topic_suggestions_request"
        const val RESULT_TOPIC = "topic_suggestions_topic"

        fun newInstance(language: ContentLanguage) = TopicSuggestionsBottomSheet().apply {
            arguments = bundleOf(TopicSuggestionsViewModel.ARG_LANGUAGE to language.name)
        }
    }
}
