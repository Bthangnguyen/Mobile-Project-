package com.lttbdd.socialagent.feature.postmetrics

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.data.social.InteractionKind
import com.lttbdd.socialagent.data.social.MetricsFailure
import com.lttbdd.socialagent.data.social.MetricsScope
import com.lttbdd.socialagent.databinding.FragmentPostMetricsBinding
import dagger.hilt.android.AndroidEntryPoint
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import kotlinx.coroutines.launch

@AndroidEntryPoint
class PostMetricsFragment : Fragment() {
    private var _binding: FragmentPostMetricsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: PostMetricsViewModel by viewModels()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentPostMetricsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.refresh.setOnClickListener { viewModel.refresh() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.state.collect(::render) }
        }
    }

    private fun render(state: PostMetricsUiState) {
        val reading = state.page?.reading
        val locale = resources.configuration.locales[0]
        val numbers = NumberFormat.getIntegerInstance(locale)
        val missing = getString(R.string.post_metrics_unavailable)
        fun count(value: Long?) = value?.let(numbers::format) ?: missing
        binding.loading.isVisible = state.isLoading
        binding.refresh.isEnabled = !state.isLoading
        binding.identity.text = state.page?.post?.let { getString(R.string.post_metrics_identity, it.owner, it.remotePostId) }
        binding.interactions.text = getString(
            if (reading?.interactionKind == InteractionKind.LIKES) R.string.post_metrics_likes else R.string.post_metrics_reactions,
            count(reading?.interactions),
        )
        binding.comments.text = getString(R.string.post_metrics_comments, count(reading?.comments))
        binding.shares.text = getString(R.string.post_metrics_shares, count(reading?.shares))
        binding.impressions.text = getString(R.string.post_metrics_impressions, count(reading?.impressions))
        val percent = NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 2 }
        binding.rate.text = getString(R.string.post_metrics_rate, reading?.engagementPercent?.let {
            percent.format(it.movePointLeft(2))
        } ?: missing)
        binding.updated.text = reading?.let { getString(R.string.post_metrics_updated,
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(it.capturedAtMillis))) }
            ?: getString(R.string.post_metrics_not_updated)
        binding.scope.text = getString(when {
            reading?.hasOrganicLikeAdjustment == true -> R.string.post_metrics_scope_organic_adjusted
            reading?.scope == MetricsScope.ORGANIC_ROLLING_YEAR -> R.string.post_metrics_scope_organic
            else -> R.string.post_metrics_scope_lifetime
        })
        binding.error.isVisible = state.error != null
        binding.error.text = state.error?.let { error ->
            val message = getString(when (error) {
                MetricsFailure.NETWORK -> R.string.post_metrics_error_network
                MetricsFailure.RATE_LIMIT -> R.string.post_metrics_error_rate_limit
                MetricsFailure.TEMPORARILY_BLOCKED -> R.string.post_metrics_error_temporarily_blocked
                MetricsFailure.AUTH -> R.string.post_metrics_error_auth
                MetricsFailure.PERMISSION -> R.string.post_metrics_error_permission
                MetricsFailure.NOT_FOUND -> R.string.post_metrics_error_not_found
                MetricsFailure.INVALID_RESPONSE -> R.string.post_metrics_error_invalid
                MetricsFailure.ACCOUNT -> R.string.post_metrics_error_account
                MetricsFailure.STORAGE -> R.string.post_metrics_error_storage
                MetricsFailure.UNSUPPORTED -> R.string.post_metrics_error_unsupported
            })
            if (reading != null) getString(R.string.post_metrics_stale, message) else message
        }
    }

    override fun onDestroyView() { _binding = null; super.onDestroyView() }
}
