package com.lttbdd.socialagent.feature.comments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.comments.ReplyTone
import com.lttbdd.socialagent.data.comments.autoreply.ApprovedFaq
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyConfig
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyDecision
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyOutcome
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyReason
import com.lttbdd.socialagent.databinding.FragmentAutoReplyBinding
import com.lttbdd.socialagent.databinding.ItemAutoReplyDecisionBinding
import com.lttbdd.socialagent.databinding.ItemAutoReplyFaqBinding
import dagger.hilt.android.AndroidEntryPoint
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

@AndroidEntryPoint
class AutoReplyFragment : Fragment() {
    private var _binding: FragmentAutoReplyBinding? = null
    private val binding get() = checkNotNull(_binding)
    private val viewModel: AutoReplyViewModel by viewModels()
    private var renderedAccount: Pair<ChannelType, String>? = null
    private var renderedFaqs: List<ApprovedFaq>? = null
    private var renderedHistory: List<AutoReplyDecision>? = null
    private var accountOptions: List<String> = emptyList()
    private var rendering = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentAutoReplyBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.back.setOnClickListener { findNavController().navigateUp() }
        binding.account.setOnItemClickListener { _, _, position, _ -> viewModel.select(position) }
        binding.tone.setAdapter(ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1,
            ReplyTone.entries.map { getString(it.toneLabel()) }))
        binding.tone.setOnItemClickListener { _, _, position, _ -> viewModel.setTone(ReplyTone.entries[position]) }
        binding.language.setAdapter(ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1,
            listOf(getString(R.string.auto_reply_vi), getString(R.string.auto_reply_en))))
        binding.language.setOnItemClickListener { _, _, position, _ -> viewModel.setLanguage(if (position == 0) "vi" else "en") }
        binding.enabled.setOnCheckedChangeListener { _, checked ->
            if (!rendering) {
                val config = viewModel.uiState.value.config
                rendering = true
                binding.enabled.isChecked = config?.enabled == true
                rendering = false
                if (checked && config != null) confirmEnable(config) else viewModel.setEnabled(false, config)
            }
        }
        binding.question.doAfterTextChanged { binding.approved.isChecked = false }
        binding.answer.doAfterTextChanged { binding.approved.isChecked = false }
        binding.saveFaq.setOnClickListener {
            viewModel.approveFaq(binding.question.text?.toString().orEmpty(), binding.answer.text?.toString().orEmpty(), binding.approved.isChecked)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.uiState.collect(::render) }
        }
    }

    private fun confirmEnable(config: AutoReplyConfig) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.auto_reply_enable_title)
            .setMessage(R.string.auto_reply_enable_notice)
            .setNegativeButton(R.string.auto_reply_cancel, null)
            .setPositiveButton(R.string.auto_reply_enable_confirm) { _, _ -> viewModel.setEnabled(true, config) }
            .show()
    }

    private fun render(state: AutoReplyUiState) {
        rendering = true
        val options = state.accounts.map {
            getString(R.string.auto_reply_account_label, getString(it.type.inboxLabel()), it.displayName, it.accountId)
        }
        if (options != accountOptions) {
            accountOptions = options
            binding.account.setAdapter(ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1, options))
        }
        val index = state.accounts.indexOfFirst { it.type == state.config?.channel && it.accountId == state.config.accountId }
        binding.account.setText(options.getOrNull(index).orEmpty(), false)
        val accountKey = state.config?.let { it.channel to it.accountId }
        if (renderedAccount != null && renderedAccount != accountKey) {
            binding.question.setText("")
            binding.answer.setText("")
            binding.approved.isChecked = false
        }
        renderedAccount = accountKey
        binding.enabled.isChecked = state.config?.enabled == true
        binding.tone.setText(state.config?.let { getString(it.tone.toneLabel()) }.orEmpty(), false)
        binding.language.setText(getString(if (state.config?.language == "en") R.string.auto_reply_en else R.string.auto_reply_vi), false)
        binding.account.isEnabled = !state.busy
        val editable = state.config != null && !state.busy
        binding.enabled.isEnabled = editable
        binding.tone.isEnabled = editable
        binding.language.isEnabled = editable
        binding.questionInput.isEnabled = editable
        binding.answerInput.isEnabled = editable
        binding.approved.isEnabled = editable
        binding.saveFaq.isEnabled = editable
        binding.progress.isVisible = state.busy
        binding.message.setText(when {
            state.error -> R.string.auto_reply_error
            state.accounts.isEmpty() -> R.string.auto_reply_no_accounts
            state.saved -> R.string.auto_reply_saved
            else -> R.string.auto_reply_permissions_notice
        })
        if (state.faqSaved) {
            binding.question.setText("")
            binding.answer.setText("")
            binding.approved.isChecked = false
            viewModel.clearMessage()
        }
        if (renderedFaqs != state.faqs || state.busy) {
            binding.faqs.removeAllViews()
            for (faq in state.faqs) {
                val row = ItemAutoReplyFaqBinding.inflate(layoutInflater, binding.faqs, true)
                row.content.text = getString(R.string.auto_reply_faq_entry, faq.question, faq.answer)
                row.delete.isEnabled = !state.busy
                row.delete.setOnClickListener {
                    MaterialAlertDialogBuilder(requireContext()).setMessage(R.string.auto_reply_faq_delete_notice)
                        .setNegativeButton(R.string.auto_reply_cancel, null)
                        .setPositiveButton(R.string.auto_reply_faq_delete) { _, _ -> viewModel.deleteFaq(faq) }.show()
                }
            }
            // Khi busy đổi về false vẫn phải bật lại các nút xóa.
            renderedFaqs = if (state.busy) null else state.faqs
        }
        if (renderedHistory != state.history) {
            binding.history.removeAllViews()
            val dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            for (decision in state.history) {
                val row = ItemAutoReplyDecisionBinding.inflate(layoutInflater, binding.history, true)
                row.content.text = getString(R.string.auto_reply_history_entry, decision.commentId,
                    dateFormat.format(Date(decision.atMillis)), getString(decision.outcome.outcomeLabel()), getString(decision.reason.reasonLabel()))
                row.open.setOnClickListener {
                    findNavController().navigate(R.id.action_auto_reply_to_comment,
                        bundleOf("commentId" to decision.commentId, "channel" to decision.channel.name))
                }
            }
            renderedHistory = state.history
        }
        rendering = false
    }

    override fun onDestroyView() {
        renderedAccount = null
        renderedFaqs = null
        renderedHistory = null
        accountOptions = emptyList()
        _binding = null
        super.onDestroyView()
    }
}

private fun ReplyTone.toneLabel(): Int = when (this) {
    ReplyTone.FRIENDLY -> R.string.comment_reply_tone_friendly
    ReplyTone.PROFESSIONAL -> R.string.comment_reply_tone_professional
    ReplyTone.EMPATHETIC -> R.string.comment_reply_tone_empathetic
}

private fun AutoReplyOutcome.outcomeLabel(): Int = when (this) {
    AutoReplyOutcome.REPLIED -> R.string.auto_reply_outcome_replied
    AutoReplyOutcome.SKIPPED -> R.string.auto_reply_outcome_skipped
    AutoReplyOutcome.REVIEW -> R.string.auto_reply_outcome_review
    AutoReplyOutcome.ERROR -> R.string.auto_reply_outcome_error
    AutoReplyOutcome.UNKNOWN -> R.string.auto_reply_outcome_unknown
}

private fun AutoReplyReason.reasonLabel(): Int = when (this) {
    AutoReplyReason.SENT -> R.string.auto_reply_reason_sent
    AutoReplyReason.STATUS_PENDING -> R.string.auto_reply_reason_status_pending
    AutoReplyReason.DISABLED -> R.string.auto_reply_reason_disabled
    AutoReplyReason.OLD_COMMENT -> R.string.auto_reply_reason_old
    AutoReplyReason.NOT_NEW -> R.string.auto_reply_reason_not_new
    AutoReplyReason.ACCOUNT -> R.string.auto_reply_reason_account
    AutoReplyReason.PERMISSION -> R.string.auto_reply_reason_permission
    AutoReplyReason.HANDOFF -> R.string.auto_reply_reason_handoff
    AutoReplyReason.POST_MISSING -> R.string.auto_reply_reason_post
    AutoReplyReason.NEGATIVE -> R.string.auto_reply_reason_negative
    AutoReplyReason.SPAM -> R.string.auto_reply_reason_spam
    AutoReplyReason.PERSONAL_DATA -> R.string.auto_reply_reason_personal
    AutoReplyReason.UNSAFE -> R.string.auto_reply_reason_unsafe
    AutoReplyReason.UNCERTAIN -> R.string.auto_reply_reason_uncertain
    AutoReplyReason.FAQ_MISSING -> R.string.auto_reply_reason_faq
    AutoReplyReason.NOT_ELIGIBLE -> R.string.auto_reply_reason_ineligible
    AutoReplyReason.EMPTY_REPLY -> R.string.auto_reply_reason_empty
    AutoReplyReason.AI_ERROR -> R.string.auto_reply_reason_ai
    AutoReplyReason.API_ERROR -> R.string.auto_reply_reason_api
    AutoReplyReason.DELIVERY_UNKNOWN -> R.string.auto_reply_reason_unknown
    AutoReplyReason.INTERRUPTED -> R.string.auto_reply_reason_interrupted
    AutoReplyReason.CHANGED -> R.string.auto_reply_reason_changed
    AutoReplyReason.RESOLVED_SENT -> R.string.comment_reply_already_sent
    AutoReplyReason.RESOLVED_NOT_SENT -> R.string.comment_reply_not_sent
    AutoReplyReason.MANUAL -> R.string.auto_reply_reason_manual
}
