package com.lttbdd.socialagent.feature.analytics

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.datepicker.MaterialDatePicker
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.ui.components.AppDialog
import com.lttbdd.socialagent.core.ui.components.AppSnackbar
import com.lttbdd.socialagent.data.analytics.FollowerTargetMode
import com.lttbdd.socialagent.data.analytics.GoalChannelFilter
import com.lttbdd.socialagent.data.analytics.GoalMetricType
import com.lttbdd.socialagent.data.analytics.GrowthGoal
import com.lttbdd.socialagent.databinding.DialogGrowthGoalBinding
import com.lttbdd.socialagent.databinding.FragmentGrowthGoalsBinding
import dagger.hilt.android.AndroidEntryPoint
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.launch

/**
 * Màn hình đặt mục tiêu tăng trưởng và theo dõi tiến độ offline-first (F7, #70).
 */
@AndroidEntryPoint
class GrowthGoalsFragment : Fragment() {

    private var _binding: FragmentGrowthGoalsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: GrowthGoalsViewModel by viewModels()
    private lateinit var adapter: GrowthGoalsAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentGrowthGoalsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        ViewCompat.setAccessibilityHeading(binding.goalsTitle, true)
        binding.backButton.setOnClickListener { findNavController().navigateUp() }

        val locale = resources.configuration.locales[0]
        adapter = GrowthGoalsAdapter(
            locale = locale,
            onEdit = { goal -> showGoalDialog(editingGoal = goal) },
            onDelete = { goal -> confirmDelete(goal) },
        )
        binding.goalsRecycler.layoutManager = LinearLayoutManager(requireContext())
        binding.goalsRecycler.adapter = adapter

        binding.emptyState.setContent(
            title = getString(R.string.growth_goals_empty_title),
            message = getString(R.string.growth_goals_empty_message),
        )
        binding.emptyState.setAction(getString(R.string.growth_goals_add)) {
            showGoalDialog(editingGoal = null)
        }
        binding.addGoalFab.setOnClickListener { showGoalDialog(editingGoal = null) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect(::render)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshTimeState()
    }

    private fun render(state: GrowthGoalsUiState) {
        binding.loadingIndicator.visibility = if (state.isLoading) View.VISIBLE else View.GONE
        val showEmpty = !state.isLoading && state.goals.isEmpty()
        binding.emptyState.visibility = if (showEmpty) View.VISIBLE else View.GONE
        binding.goalsRecycler.visibility = if (state.goals.isNotEmpty()) View.VISIBLE else View.GONE
        adapter.submitList(state.goals)

        state.message?.let { message ->
            AppSnackbar.show(binding.root, messageRes(message))
            viewModel.onMessageShown()
        }
    }

    private fun showGoalDialog(editingGoal: GrowthGoal?) {
        val dialogBinding = DialogGrowthGoalBinding.inflate(layoutInflater)
        val locale = resources.configuration.locales[0]
        val dateFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)

        val defaultPeriod = viewModel.periodForPreset(GoalDeadlinePreset.THIS_MONTH)
        var selectedStartMillis = editingGoal?.startMillis ?: defaultPeriod.first
        var selectedDeadlineMillis = editingGoal?.deadlineMillis ?: defaultPeriod.second

        fun updateDateLabel() {
            val localDate = Instant.ofEpochMilli(selectedDeadlineMillis)
                .atZone(ZoneId.systemDefault())
                .toLocalDate()
            dialogBinding.selectedDateText.text = getString(
                R.string.growth_goals_selected_date,
                dateFormatter.format(localDate),
            )
            dialogBinding.deadlineErrorText.visibility = View.GONE
        }

        val initialMetricChip = when (editingGoal?.metricType ?: GoalMetricType.FOLLOWER) {
            GoalMetricType.FOLLOWER -> R.id.chip_metric_follower
            GoalMetricType.ENGAGEMENT -> R.id.chip_metric_engagement
            GoalMetricType.POST_COUNT -> R.id.chip_metric_post_count
        }
        dialogBinding.metricChipGroup.check(initialMetricChip)

        val initialFollowerModeChip = when (editingGoal?.followerTargetMode ?: FollowerTargetMode.TOTAL_MILESTONE) {
            FollowerTargetMode.TOTAL_MILESTONE -> R.id.chip_follower_mode_total
            FollowerTargetMode.PERIOD_GAIN -> R.id.chip_follower_mode_gain
        }
        dialogBinding.followerModeChipGroup.check(initialFollowerModeChip)

        fun updateFollowerModeUi() {
            val isFollowerMetric = dialogBinding.metricChipGroup.checkedChipId == R.id.chip_metric_follower
            dialogBinding.followerModeContainer.visibility = if (isFollowerMetric) View.VISIBLE else View.GONE
            val isPeriodGain = isFollowerMetric &&
                dialogBinding.followerModeChipGroup.checkedChipId == R.id.chip_follower_mode_gain
            dialogBinding.targetInputLayout.hint = getString(
                if (isPeriodGain) {
                    R.string.growth_goals_dialog_target_gain_hint
                } else {
                    R.string.growth_goals_dialog_target_hint
                },
            )
        }
        updateFollowerModeUi()

        dialogBinding.metricChipGroup.setOnCheckedStateChangeListener { _, _ ->
            updateFollowerModeUi()
        }
        dialogBinding.followerModeChipGroup.setOnCheckedStateChangeListener { _, _ ->
            updateFollowerModeUi()
        }

        val initialChannelChip = when (editingGoal?.channelFilter ?: GoalChannelFilter.ALL) {
            GoalChannelFilter.ALL -> R.id.chip_channel_all
            GoalChannelFilter.FACEBOOK -> R.id.chip_channel_facebook
            GoalChannelFilter.LINKEDIN -> R.id.chip_channel_linkedin
        }
        dialogBinding.channelChipGroup.check(initialChannelChip)

        if (editingGoal != null) {
            dialogBinding.targetInput.setText(editingGoal.targetValue.toString())
            dialogBinding.deadlinePresetGroup.check(R.id.chip_preset_custom)
        } else {
            dialogBinding.deadlinePresetGroup.check(R.id.chip_preset_month)
        }
        updateDateLabel()

        dialogBinding.deadlinePresetGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val preset = when (checkedId) {
                R.id.chip_preset_week -> GoalDeadlinePreset.THIS_WEEK
                R.id.chip_preset_month -> GoalDeadlinePreset.THIS_MONTH
                else -> GoalDeadlinePreset.CUSTOM
            }
            if (preset != GoalDeadlinePreset.CUSTOM) {
                val (start, end) = viewModel.periodForPreset(preset)
                selectedStartMillis = start
                selectedDeadlineMillis = end
                updateDateLabel()
            }
        }

        dialogBinding.pickDateButton.setOnClickListener {
            val picker = MaterialDatePicker.Builder.datePicker()
                .setTitleText(R.string.growth_goals_dialog_deadline_label)
                .setSelection(selectedDeadlineMillis)
                .build()
            picker.addOnPositiveButtonClickListener { utcMillis ->
                selectedDeadlineMillis = viewModel.endOfUtcSelectedDateMillis(utcMillis)
                if (editingGoal == null) {
                    selectedStartMillis = viewModel.startOfTodayMillis()
                }
                dialogBinding.deadlinePresetGroup.check(R.id.chip_preset_custom)
                updateDateLabel()
            }
            picker.show(childFragmentManager, DATE_PICKER_TAG)
        }

        val titleRes = if (editingGoal == null) {
            R.string.growth_goals_dialog_add_title
        } else {
            R.string.growth_goals_dialog_edit_title
        }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(titleRes)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.growth_goals_dialog_save, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialogBinding.targetInputLayout.error = null
                dialogBinding.deadlineErrorText.visibility = View.GONE

                val metricType = when (dialogBinding.metricChipGroup.checkedChipId) {
                    R.id.chip_metric_engagement -> GoalMetricType.ENGAGEMENT
                    R.id.chip_metric_post_count -> GoalMetricType.POST_COUNT
                    else -> GoalMetricType.FOLLOWER
                }
                val channelFilter = when (dialogBinding.channelChipGroup.checkedChipId) {
                    R.id.chip_channel_facebook -> GoalChannelFilter.FACEBOOK
                    R.id.chip_channel_linkedin -> GoalChannelFilter.LINKEDIN
                    else -> GoalChannelFilter.ALL
                }
                val followerTargetMode = if (
                    metricType == GoalMetricType.FOLLOWER &&
                    dialogBinding.followerModeChipGroup.checkedChipId == R.id.chip_follower_mode_gain
                ) {
                    FollowerTargetMode.PERIOD_GAIN
                } else {
                    FollowerTargetMode.TOTAL_MILESTONE
                }
                val error = viewModel.saveGoal(
                    editingGoal = editingGoal,
                    metricType = metricType,
                    channelFilter = channelFilter,
                    targetInput = dialogBinding.targetInput.text?.toString().orEmpty(),
                    startMillis = selectedStartMillis,
                    deadlineMillis = selectedDeadlineMillis,
                    followerTargetMode = followerTargetMode,
                )
                when (error) {
                    null -> dialog.dismiss()
                    GoalFormError.INVALID_TARGET -> {
                        dialogBinding.targetInputLayout.error =
                            getString(R.string.growth_goals_error_invalid_target)
                    }
                    GoalFormError.TARGET_TOO_LARGE -> {
                        dialogBinding.targetInputLayout.error =
                            getString(R.string.growth_goals_error_target_too_large)
                    }
                    GoalFormError.PAST_DEADLINE -> {
                        dialogBinding.deadlineErrorText.setText(R.string.growth_goals_error_past_deadline)
                        dialogBinding.deadlineErrorText.visibility = View.VISIBLE
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmDelete(goal: GrowthGoal) {
        AppDialog.show(
            context = requireContext(),
            titleRes = R.string.growth_goals_delete_confirm_title,
            messageRes = R.string.growth_goals_delete_confirm_message,
            positiveActionRes = R.string.growth_goals_action_delete,
            negativeActionRes = R.string.action_cancel,
            onPositiveAction = { viewModel.deleteGoal(goal.id) },
        )
    }

    @StringRes
    private fun messageRes(message: GrowthGoalsMessage): Int = when (message) {
        GrowthGoalsMessage.CREATED -> R.string.growth_goals_message_created
        GrowthGoalsMessage.UPDATED -> R.string.growth_goals_message_updated
        GrowthGoalsMessage.DELETED -> R.string.growth_goals_message_deleted
        GrowthGoalsMessage.SAVE_FAILED -> R.string.growth_goals_message_save_failed
        GrowthGoalsMessage.DELETE_FAILED -> R.string.growth_goals_message_delete_failed
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private companion object {
        const val DATE_PICKER_TAG = "growth_goal_deadline_picker"
    }
}
