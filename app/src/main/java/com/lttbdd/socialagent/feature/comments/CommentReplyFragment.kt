package com.lttbdd.socialagent.feature.comments

import android.os.Bundle
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyOutcome
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.comments.ReplyFailure
import com.lttbdd.socialagent.data.comments.ReplyDelivery
import com.lttbdd.socialagent.data.comments.ReplySent
import com.lttbdd.socialagent.data.comments.ReplyTone
import com.lttbdd.socialagent.data.comments.ReplyLanguage
import com.lttbdd.socialagent.databinding.FragmentCommentReplyBinding
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class CommentReplyFragment : Fragment() {
    private var _binding: FragmentCommentReplyBinding? = null
    private val binding get() = checkNotNull(_binding)
    private val viewModel: CommentReplyViewModel by viewModels()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentCommentReplyBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.back.setOnClickListener { findNavController().navigateUp() }
        binding.tone.setAdapter(ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1,
            ReplyTone.entries.map { getString(it.label()) }))
        binding.tone.setOnItemClickListener { _, _, position, _ -> viewModel.selectTone(ReplyTone.entries[position]) }
        binding.replyLanguage.setAdapter(ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1,
            ReplyLanguage.entries.map { getString(it.label()) }))
        binding.replyLanguage.setOnItemClickListener { _, _, position, _ -> viewModel.selectLanguage(ReplyLanguage.entries[position]) }
        binding.reply.doAfterTextChanged { viewModel.edit(it?.toString().orEmpty()) }
        binding.suggest.setOnClickListener {
            viewModel.suggest()
        }
        binding.send.setOnClickListener { viewModel.send() }
        binding.copyReply.setOnClickListener {
            val handoff = viewModel.handoff() ?: return@setOnClickListener
            val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.comment_reply_text), handoff.text))
            Toast.makeText(requireContext(), R.string.comment_reply_copied, Toast.LENGTH_SHORT).show()
        }
        binding.openPost.setOnClickListener {
            val postUrl = viewModel.reviewPostUrl() ?: return@setOnClickListener
            try {
                startActivity(Intent(Intent.ACTION_VIEW, postUrl.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(requireContext(), R.string.comment_reply_open_failed, Toast.LENGTH_LONG).show()
            }
        }
        binding.confirmAlreadySent.setOnClickListener { confirmReview(true) }
        binding.confirmNotSent.setOnClickListener { confirmReview(false) }
        binding.retryContext.setOnClickListener { viewModel.retryContext() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect(::render)
            }
        }
    }

    private fun confirmReview(wasSent: Boolean) {
        val state = viewModel.uiState.value
        val expected = state.pendingReview ?: return
        if (state.busy) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.comment_reply_reconcile_title)
            .setMessage(if (wasSent) R.string.comment_reply_confirm_sent_notice else R.string.comment_reply_confirm_not_sent_notice)
            .setNegativeButton(R.string.auto_reply_cancel, null)
            .setPositiveButton(R.string.comment_reply_confirm_checked) { _, _ -> viewModel.resolveReview(wasSent, expected) }
            .show()
    }

    private fun render(state: CommentReplyState) {
        binding.comment.text = state.comment?.text.orEmpty()
        binding.author.text = state.comment?.let {
            getString(R.string.comment_reply_author_channel,
                it.authorName.ifBlank { getString(R.string.comment_inbox_unknown_author) },
                getString(it.channel.inboxLabel()))
        }.orEmpty()
        binding.post.text = state.postText ?: getString(R.string.comment_reply_post_unavailable)
        binding.tone.setText(getString(state.tone.label()), false)
        if (binding.reply.text?.toString() != state.text) {
            binding.reply.setText(state.text)
            binding.reply.setSelection(state.text.length)
        }
        binding.replyInput.isEnabled = state.comment != null && !state.busy && state.sent == null
        binding.replyLanguage.setText(getString(state.language.label()), false)
        binding.replyLanguage.isEnabled = !state.busy && state.sent == null
        binding.tone.isEnabled = !state.busy && state.sent == null
        binding.suggest.isEnabled = state.canSuggest
        binding.send.isEnabled = state.canSend
        val handedOff = state.delivery == ReplyDelivery.HANDED_OFF
        binding.send.isVisible = !handedOff
        binding.handoffNotice.isVisible = handedOff
        binding.copyReply.isVisible = handedOff
        val review = state.pendingReview
        binding.reviewNotice.isVisible = review != null
        binding.confirmAlreadySent.isVisible = review != null
        binding.confirmNotSent.isVisible = review?.outcome == AutoReplyOutcome.UNKNOWN && state.comment?.status == CommentStatus.NEW
        binding.confirmAlreadySent.isEnabled = !state.busy
        binding.confirmNotSent.isEnabled = !state.busy
        binding.openPost.isVisible = handedOff || review != null
        binding.copyReply.isEnabled = state.canHandOff
        binding.openPost.isEnabled = !state.busy && (state.canHandOff || review != null)
        binding.progress.isVisible = state.busy
        binding.retryContext.isVisible = !state.busy && state.sent == null &&
            (state.comment == null || state.postText == null || state.delivery == null || handedOff || state.reviewUnavailable)
        val message = when {
            state.isGenerating -> R.string.comment_reply_generating
            state.isSending -> R.string.comment_reply_sending
            state.isLoading -> R.string.comment_reply_loading
            state.sent == ReplySent.SAVED -> R.string.comment_reply_sent
            state.sent == ReplySent.STATUS_PENDING -> R.string.comment_reply_sent_status_pending
            else -> when (state.displayError) {
                ReplyFailure.COMMENT_UNAVAILABLE -> R.string.comment_reply_comment_unavailable
                ReplyFailure.POST_UNAVAILABLE -> R.string.comment_reply_post_unavailable
                ReplyFailure.AI_MISSING_KEY -> R.string.agent_error_missing_api_key
                ReplyFailure.AI_CONFIGURATION -> R.string.comment_reply_ai_configuration
                ReplyFailure.AI_AUTHENTICATION -> R.string.agent_error_auth_failed
                ReplyFailure.AI_PERMISSION -> R.string.comment_reply_ai_permission
                ReplyFailure.AI_RATE_LIMIT -> R.string.agent_error_rate_limit
                ReplyFailure.AI_TIMEOUT -> R.string.agent_error_timeout
                ReplyFailure.AI_NETWORK -> R.string.agent_error_network
                ReplyFailure.AI_CONTENT_BLOCKED -> R.string.agent_error_content_blocked
                ReplyFailure.AI_BUDGET_DAILY -> R.string.agent_error_budget_daily_exceeded
                ReplyFailure.AI_BUDGET_MONTHLY -> R.string.agent_error_budget_monthly_exceeded
                ReplyFailure.AI_BUDGET -> R.string.agent_error_budget_exceeded
                ReplyFailure.AI_BUDGET_UNAVAILABLE -> R.string.agent_error_budget_unavailable
                ReplyFailure.AI_DEMO -> R.string.comment_reply_ai_demo
                ReplyFailure.AI -> R.string.comment_reply_ai_failed
                ReplyFailure.ACCOUNT -> R.string.comment_reply_account_failed
                ReplyFailure.PERMISSION -> R.string.comment_reply_permission_failed
                ReplyFailure.NETWORK -> R.string.comment_reply_network_failed
                ReplyFailure.SEND -> R.string.comment_reply_send_failed
                ReplyFailure.DELIVERY_UNKNOWN -> R.string.comment_reply_delivery_unknown
                ReplyFailure.HANDED_OFF -> R.string.comment_reply_handoff_notice
                null -> null
            }
        }
        binding.message.isVisible = message != null
        if (message != null) binding.message.setText(message)
    }

    private fun ReplyLanguage.label(): Int = when (this) {
        ReplyLanguage.COMMENT -> R.string.comment_reply_language_comment
        ReplyLanguage.VI -> R.string.comment_reply_language_vi
        ReplyLanguage.EN -> R.string.comment_reply_language_en
    }

    private fun ReplyTone.label(): Int = when (this) {
        ReplyTone.FRIENDLY -> R.string.comment_reply_tone_friendly
        ReplyTone.PROFESSIONAL -> R.string.comment_reply_tone_professional
        ReplyTone.EMPATHETIC -> R.string.comment_reply_tone_empathetic
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
