package com.lttbdd.socialagent.feature.agent

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.AgentStep
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.ui.components.ai.AgentStepStatus
import com.lttbdd.socialagent.databinding.ItemAgentChannelProgressBinding

/**
 * Adapter hiển thị card tiến độ từng bước và nội dung stream trực tiếp cho mỗi kênh (F2, Issue #29),
 * kèm nhãn Đã hủy và nút Chạy lại cho kênh lỗi hoặc đã hủy (Issue #30).
 */
class AgentChannelProgressAdapter(
    private val onReviewDraftClicked: (String) -> Unit,
    private val onRetryChannelClicked: (ChannelType) -> Unit,
) : ListAdapter<ChannelProgressUiState, AgentChannelProgressAdapter.ChannelViewHolder>(DiffCallback) {

    private var briefStatus: AgentStepStatus = AgentStepStatus.WAITING
    private var retryEnabled: Boolean = true

    /**
     * @param retryEnabled `false` khi đang hủy lần chạy để ẩn nút Chạy lại cho tới khi hủy xong.
     */
    fun submitProgress(
        briefStatus: AgentStepStatus,
        items: List<ChannelProgressUiState>,
        retryEnabled: Boolean = true,
    ) {
        val bindingInputsChanged = this.briefStatus != briefStatus || this.retryEnabled != retryEnabled
        this.briefStatus = briefStatus
        this.retryEnabled = retryEnabled
        submitList(items) {
            if (bindingInputsChanged && items.isNotEmpty()) {
                notifyItemRangeChanged(0, items.size)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelViewHolder {
        val binding = ItemAgentChannelProgressBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ChannelViewHolder(binding, onReviewDraftClicked, onRetryChannelClicked)
    }

    override fun onBindViewHolder(holder: ChannelViewHolder, position: Int) {
        holder.bind(getItem(position), briefStatus, retryEnabled)
    }

    class ChannelViewHolder(
        private val binding: ItemAgentChannelProgressBinding,
        private val onReviewDraftClicked: (String) -> Unit,
        private val onRetryChannelClicked: (ChannelType) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ChannelProgressUiState, briefStatus: AgentStepStatus, retryEnabled: Boolean) {
            val context = binding.root.context

            binding.tvChannelName.setText(channelNameRes(item.channel))

            val (statusLabelRes, statusColorRes) = channelStatusDisplay(item.status)
            binding.tvChannelStatus.setText(statusLabelRes)
            binding.tvChannelStatus.setTextColor(ContextCompat.getColor(context, statusColorRes))

            binding.viewAgentProgress.setBriefStatus(briefStatus)
            binding.viewAgentProgress.setStatuses(item.stepStatuses)

            // Khung nội dung stream trực tiếp: hiển thị nhãn theo bước đang thực hiện (activeStep)
            binding.tvStreamLabel.setText(streamLabelRes(item))
            if (item.streamedContent.isNotEmpty()) {
                binding.tvStreamContent.text = item.streamedContent
                binding.tvStreamContent.visibility = View.VISIBLE
            } else {
                binding.tvStreamContent.text = ""
                binding.tvStreamContent.visibility = View.GONE
            }

            // Khung mô tả ảnh riêng (không ghi đè bài viết)
            if (item.imageDescriptionPreview.isNotBlank()) {
                binding.layoutImagePromptPreview.visibility = View.VISIBLE
                binding.tvImagePromptContent.text = item.imageDescriptionPreview
            } else {
                binding.layoutImagePromptPreview.visibility = View.GONE
            }

            // Thông báo lỗi kênh, lỗi lưu Room, hoặc cảnh báo thiếu lịch sử phiên bản
            val errorText = when {
                item.status == ChannelRunStatus.FAILED -> {
                    val reasonText = context.getString(AgentErrorMapper.toMessageRes(item.failureReasonCode))
                    val failedStep = item.failedStep
                    if (failedStep != null) {
                        context.getString(
                            R.string.agent_error_with_step,
                            context.getString(stepTitleRes(failedStep)),
                            reasonText,
                        )
                    } else {
                        reasonText
                    }
                }

                item.draftSaveError -> context.getString(R.string.agent_error_save_draft_failed)
                item.historySaveWarning -> context.getString(R.string.agent_error_history_save_failed)
                else -> null
            }

            if (errorText != null) {
                binding.tvChannelError.text = errorText
                binding.tvChannelError.visibility = View.VISIBLE
            } else {
                binding.tvChannelError.visibility = View.GONE
            }

            // Nút chạy lại riêng kênh này: chỉ cho kênh lỗi hoặc đã hủy (Issue #30)
            if (retryEnabled && item.isRetryable) {
                binding.btnRetryChannel.visibility = View.VISIBLE
                binding.btnRetryChannel.setOnClickListener { onRetryChannelClicked(item.channel) }
            } else {
                binding.btnRetryChannel.visibility = View.GONE
                binding.btnRetryChannel.setOnClickListener(null)
            }

            // Nút mở màn hình xem trước & duyệt bản nháp
            val savedDraftId = item.savedDraftId
            if (item.status == ChannelRunStatus.DONE && savedDraftId != null) {
                binding.btnReviewDraft.visibility = View.VISIBLE
                binding.btnReviewDraft.setOnClickListener { onReviewDraftClicked(savedDraftId) }
            } else {
                binding.btnReviewDraft.visibility = View.GONE
                binding.btnReviewDraft.setOnClickListener(null)
            }
        }

        @StringRes
        private fun channelNameRes(channel: ChannelType): Int = when (channel) {
            ChannelType.FACEBOOK -> R.string.channel_type_facebook
            ChannelType.LINKEDIN -> R.string.channel_type_linkedin
        }

        private fun channelStatusDisplay(status: ChannelRunStatus): Pair<Int, Int> = when (status) {
            ChannelRunStatus.WAITING -> R.string.agent_progress_waiting to R.color.brand_disabled
            ChannelRunStatus.RUNNING -> R.string.agent_progress_in_progress to R.color.brand_info
            ChannelRunStatus.DONE -> R.string.agent_progress_completed to R.color.brand_success
            ChannelRunStatus.FAILED -> R.string.agent_progress_failed to R.color.brand_error
            ChannelRunStatus.CANCELLED -> R.string.agent_progress_cancelled to R.color.brand_warning
        }

        @StringRes
        private fun stepTitleRes(step: AgentStep): Int = when (step) {
            AgentStep.OUTLINE -> R.string.agent_step_generating_outline
            AgentStep.DRAFT -> R.string.agent_step_writing_draft
            AgentStep.SELF_REVIEW -> R.string.agent_step_reviewing_content
            AgentStep.IMAGE_PROMPT -> R.string.agent_step_generating_image_prompt
            AgentStep.IMAGE -> R.string.agent_step_generating_image
            AgentStep.PACKAGE -> R.string.agent_step_completing_result
        }
    }

    internal companion object {
        /**
         * Xác định nhãn trạng thái stream: ưu tiên [ChannelProgressUiState.activeStep] khi kênh đang chạy
         * để không hiển thị sai bước (ví dụ khi đã sang bước IMAGE hoặc PACKAGE sau khi SELF_REVIEW xong).
         */
        @StringRes
        fun streamLabelRes(item: ChannelProgressUiState): Int = when (item.status) {
            ChannelRunStatus.DONE -> R.string.agent_stream_final_content
            ChannelRunStatus.FAILED -> R.string.agent_stream_stopped_on_error
            ChannelRunStatus.CANCELLED -> R.string.agent_stream_stopped_on_cancel
            ChannelRunStatus.WAITING -> R.string.agent_stream_waiting_output
            ChannelRunStatus.RUNNING -> when (item.activeStep ?: item.streamingStep) {
                AgentStep.OUTLINE -> R.string.agent_stream_step_outline
                AgentStep.DRAFT -> R.string.agent_stream_step_draft
                AgentStep.SELF_REVIEW -> R.string.agent_stream_step_self_review
                AgentStep.IMAGE_PROMPT -> R.string.agent_stream_step_image_prompt
                AgentStep.IMAGE -> R.string.agent_stream_step_image
                AgentStep.PACKAGE -> R.string.agent_stream_step_package
                null -> R.string.agent_stream_waiting_output
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<ChannelProgressUiState>() {
        override fun areItemsTheSame(
            oldItem: ChannelProgressUiState,
            newItem: ChannelProgressUiState,
        ): Boolean = oldItem.channel == newItem.channel

        override fun areContentsTheSame(
            oldItem: ChannelProgressUiState,
            newItem: ChannelProgressUiState,
        ): Boolean = oldItem == newItem
    }
}
