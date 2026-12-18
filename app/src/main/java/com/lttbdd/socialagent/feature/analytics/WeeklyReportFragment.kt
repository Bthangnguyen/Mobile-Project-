package com.lttbdd.socialagent.feature.analytics

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.ui.components.AppSnackbar
import com.lttbdd.socialagent.data.analytics.ReportLanguage
import com.lttbdd.socialagent.data.analytics.WeeklyMetricsDigest
import com.lttbdd.socialagent.databinding.FragmentWeeklyReportBinding
import dagger.hilt.android.AndroidEntryPoint
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * Màn hình Báo cáo tuần do AI viết (F7, #68) thuộc khu vực Phân tích.
 *
 * - Cho phép người dùng bấm "Tạo báo cáo tuần", theo dõi tiến trình stream và huỷ khi cần.
 * - Hiển thị lại bản báo cáo gần nhất đã lưu cục bộ khi mở lại offline.
 */
@AndroidEntryPoint
class WeeklyReportFragment : Fragment() {

    private var _binding: FragmentWeeklyReportBinding? = null
    private val binding get() = _binding!!

    private val viewModel: WeeklyReportViewModel by viewModels()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentWeeklyReportBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ViewCompat.setAccessibilityHeading(binding.weeklyReportTitle, true)
        ViewCompat.setAccessibilityHeading(binding.reportCardTitle, true)
        ViewCompat.setAccessibilityHeading(binding.digestCardTitle, true)

        binding.backButton.setOnClickListener {
            findNavController().navigateUp()
        }
        binding.generateButton.setOnClickListener {
            viewModel.generateReport(currentReportLanguage())
        }
        binding.cancelButton.setOnClickListener {
            viewModel.cancelGeneration()
        }
        binding.retryButton.setOnClickListener {
            viewModel.generateReport(currentReportLanguage())
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect(::render)
            }
        }
    }

    override fun onDestroyView() {
        // Huỷ lượt sinh đang chạy khi người dùng rời màn hình (không huỷ khi chỉ xoay màn hình).
        if (activity?.isChangingConfigurations != true) {
            viewModel.cancelGeneration()
        }
        super.onDestroyView()
        _binding = null
    }

    private fun render(state: WeeklyReportUiState) {
        binding.generateButton.isEnabled = !state.isGenerating
        binding.cancelButton.visibility = visibleIf(state.isGenerating)
        binding.progressSection.visibility = visibleIf(state.isGenerating)

        val showInsufficient = state.insufficientData && !state.isGenerating
        binding.insufficientCard.visibility = visibleIf(showInsufficient)

        val error = state.error
        binding.errorCard.visibility = visibleIf(error != null && !state.isGenerating)
        if (error != null) {
            binding.errorMessage.setText(WeeklyReportErrorMapper.toMessageRes(error))
        }

        val digest = state.digest?.takeIf { it.hasSufficientData }
        binding.digestCard.visibility = visibleIf(digest != null)
        if (digest != null) {
            renderDigestSummary(digest)
        }

        val reportText = state.displayedReportText
        binding.reportCard.visibility = visibleIf(reportText != null)
        if (reportText != null) {
            binding.reportBody.text = reportText
            val activeReport = state.activeReport
            if (state.isShowingSavedReport && activeReport != null) {
                binding.reportMeta.visibility = View.VISIBLE
                binding.reportMeta.text = getString(
                    R.string.weekly_report_generated_at,
                    formatTimestamp(activeReport.generatedAtMillis),
                )
                binding.offlineBadge.visibility = View.VISIBLE
                binding.saveFailedNotice.visibility = View.GONE
            } else if (state.isSaveFailed && activeReport != null) {
                binding.reportMeta.visibility = View.VISIBLE
                binding.reportMeta.text = getString(
                    R.string.weekly_report_generated_at,
                    formatTimestamp(activeReport.generatedAtMillis),
                )
                binding.offlineBadge.visibility = View.GONE
                binding.saveFailedNotice.visibility = View.VISIBLE
            } else {
                binding.reportMeta.visibility = View.GONE
                binding.offlineBadge.visibility = View.GONE
                binding.saveFailedNotice.visibility = View.GONE
            }
        }

        val showEmpty = reportText == null && !state.isGenerating && !showInsufficient && error == null
        binding.emptyStateCard.visibility = visibleIf(showEmpty)

        if (state.wasCancelled) {
            AppSnackbar.show(binding.root, R.string.weekly_report_cancelled)
            viewModel.onCancelledNoticeShown()
        }
    }

    private fun renderDigestSummary(digest: WeeklyMetricsDigest) {
        val numberFormat = NumberFormat.getIntegerInstance(currentLocale())
        val current = digest.currentWeek
        binding.digestStats.text = getString(
            R.string.weekly_report_digest_stats,
            numberFormat.format(current.postCount),
            numberFormat.format(current.totalLikes),
            numberFormat.format(current.totalComments),
            numberFormat.format(current.totalShares),
        )
        val followerLines = digest.followerDeltas.map { delta ->
            val channelLabel = getString(
                when (delta.channel) {
                    ChannelType.FACEBOOK -> R.string.channel_type_facebook
                    ChannelType.LINKEDIN -> R.string.channel_type_linkedin
                },
            )
            val countFormatted = numberFormat.format(delta.latestFollowers)
            val deltaValue = delta.delta
            val intraWeekDeltaValue = delta.intraWeekDelta
            if (deltaValue != null) {
                val signedDelta = if (deltaValue >= 0) {
                    "+${numberFormat.format(deltaValue)}"
                } else {
                    numberFormat.format(deltaValue)
                }
                getString(R.string.weekly_report_follower_delta, channelLabel, countFormatted, signedDelta)
            } else if (intraWeekDeltaValue != null) {
                val signedDelta = if (intraWeekDeltaValue >= 0) {
                    "+${numberFormat.format(intraWeekDeltaValue)}"
                } else {
                    numberFormat.format(intraWeekDeltaValue)
                }
                getString(
                    R.string.weekly_report_follower_intra_week_delta,
                    channelLabel,
                    countFormatted,
                    signedDelta,
                )
            } else {
                getString(R.string.weekly_report_follower_current, channelLabel, countFormatted)
            }
        }
        binding.digestFollowers.visibility = visibleIf(followerLines.isNotEmpty())
        binding.digestFollowers.text = followerLines.joinToString("\n")
    }

    private fun currentLocale(): Locale =
        resources.configuration.locales[0] ?: Locale.getDefault()

    private fun currentReportLanguage(): ReportLanguage =
        ReportLanguage.fromLocale(currentLocale())

    private fun formatTimestamp(epochMillis: Long): String {
        val formatter = DateFormat.getDateTimeInstance(
            DateFormat.MEDIUM,
            DateFormat.SHORT,
            currentLocale(),
        )
        return formatter.format(Date(epochMillis))
    }

    private fun visibleIf(visible: Boolean): Int = if (visible) View.VISIBLE else View.GONE
}
