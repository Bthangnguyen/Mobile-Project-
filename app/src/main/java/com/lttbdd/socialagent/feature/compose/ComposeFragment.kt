package com.lttbdd.socialagent.feature.compose

import android.app.Activity
import android.content.ActivityNotFoundException
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ContentLanguage
import com.lttbdd.socialagent.core.ui.components.AppSnackbar
import com.lttbdd.socialagent.databinding.FragmentComposeBinding
import com.lttbdd.socialagent.feature.agent.AgentBriefArgs
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

/**
 * Màn hình nhập topic, mục tiêu, đối tượng, giọng văn, ngôn ngữ và kênh đăng (F3).
 */
@AndroidEntryPoint
class ComposeFragment : Fragment() {

    private var _binding: FragmentComposeBinding? = null
    private val binding get() = _binding!!

    private val viewModel: ComposeViewModel by viewModels()

    @Inject
    lateinit var sharedTopicBus: SharedTopicBus

    private val voiceInputLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        when (result.resultCode) {
            Activity.RESULT_OK -> {
                val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                val transcript = VoiceTopicInput.extractBestTranscript(matches)
                if (transcript == null) {
                    _binding?.root?.let { root ->
                        AppSnackbar.show(root, R.string.compose_voice_no_match)
                    }
                    return@registerForActivityResult
                }
                viewModel.onVoiceTopicRecognized(transcript)
            }
            Activity.RESULT_CANCELED -> Unit
            else -> {
                _binding?.root?.let { root ->
                    AppSnackbar.show(root, R.string.compose_voice_no_match)
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentComposeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupToneDropdown()
        setupListeners()
        observeUiState()
    }

    override fun onResume() {
        super.onResume()
        viewModel.onSubmitReady()
    }

    private fun setupToneDropdown() {
        val toneLabels = ToneOption.ALL.map { getString(it.labelRes) }
        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1, toneLabels)
        binding.actvTone.setAdapter(adapter)
        binding.actvTone.setOnItemClickListener { _, _, position, _ ->
            val selectedOption = ToneOption.ALL.getOrNull(position) ?: return@setOnItemClickListener
            viewModel.onToneChanged(selectedOption.key)
        }
    }

    private fun setupListeners() {
        binding.etTopic.doAfterTextChanged {
            viewModel.onTopicChanged(it?.toString().orEmpty())
        }
        binding.etTopic.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) viewModel.onTopicFocusLost()
        }
        binding.layoutTopic.setEndIconOnClickListener {
            launchVoiceTopicInput()
        }

        binding.etGoal.doAfterTextChanged {
            viewModel.onGoalChanged(it?.toString().orEmpty())
        }
        binding.etGoal.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) viewModel.onGoalFocusLost()
        }

        binding.etAudience.doAfterTextChanged {
            viewModel.onAudienceChanged(it?.toString().orEmpty())
        }
        binding.etAudience.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) viewModel.onAudienceFocusLost()
        }

        binding.actvTone.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) viewModel.onToneFocusLost()
        }

        binding.rgLanguage.setOnCheckedChangeListener { _, checkedId ->
            val language = if (checkedId == R.id.rbLanguageEn) ContentLanguage.EN else ContentLanguage.VI
            viewModel.onLanguageChanged(language)
        }

        binding.cbChannelFacebook.setOnCheckedChangeListener { _, isChecked ->
            viewModel.onChannelToggled(ChannelType.FACEBOOK, isChecked)
        }

        binding.cbChannelLinkedIn.setOnCheckedChangeListener { _, isChecked ->
            viewModel.onChannelToggled(ChannelType.LINKEDIN, isChecked)
        }

        binding.btnContinue.setOnClickListener {
            viewModel.onSubmit()
        }

        setupUrlImportListeners()
        setupTopicSuggestions()
    }

    /** Gợi ý topic (Issue #61): mở hộp gợi ý; gợi ý được chọn chỉ điền vào ô Topic. */
    private fun setupTopicSuggestions() {
        binding.btnSuggestTopic.setOnClickListener {
            val state = viewModel.uiState.value
            if (state.isSubmitting || childFragmentManager.findFragmentByTag(TopicSuggestionsBottomSheet.TAG) != null) {
                return@setOnClickListener
            }
            TopicSuggestionsBottomSheet.newInstance(state.formState.language)
                .show(childFragmentManager, TopicSuggestionsBottomSheet.TAG)
        }
        childFragmentManager.setFragmentResultListener(
            TopicSuggestionsBottomSheet.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, result ->
            viewModel.onTopicSuggestionSelected(result.getString(TopicSuggestionsBottomSheet.RESULT_TOPIC))
        }
    }

    /** Nhập từ URL (Issue #58): bật/tắt, nhập link, Đọc bài, Huỷ, Thử lại. */
    private fun setupUrlImportListeners() {
        binding.switchUrlImport.setOnCheckedChangeListener { _, isChecked ->
            viewModel.onUrlImportToggled(isChecked)
        }
        binding.etSourceUrl.doAfterTextChanged {
            viewModel.onUrlChanged(it?.toString().orEmpty())
        }
        binding.etSourceUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                viewModel.onReadArticle()
                true
            } else {
                false
            }
        }
        binding.btnReadArticle.setOnClickListener { viewModel.onReadArticle() }
        binding.btnCancelReadArticle.setOnClickListener { viewModel.onCancelReadArticle() }
        binding.btnRetryReadArticle.setOnClickListener { viewModel.onReadArticle() }
    }

    /** Mở giao diện nhận dạng giọng nói hệ thống theo ngôn ngữ đang chọn trên biểu mẫu (Issue #57). */
    private fun launchVoiceTopicInput() {
        val state = viewModel.uiState.value
        if (state.isSubmitting) return

        val intent = VoiceTopicInput.createRecognizerIntent(
            language = state.formState.language,
            prompt = getString(R.string.compose_voice_prompt),
        )
        val packageManager = requireContext().packageManager
        if (intent.resolveActivity(packageManager) == null) {
            AppSnackbar.show(binding.root, R.string.compose_voice_unavailable)
            return
        }
        try {
            voiceInputLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            AppSnackbar.show(binding.root, R.string.compose_voice_unavailable)
        }
    }

    private fun observeUiState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        renderUiState(state)
                    }
                }
                launch {
                    sharedTopicBus.topics.collect { topic ->
                        viewModel.onSharedTopicReceived(topic)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is ComposeEvent.BriefSubmitted -> {
                                val navController = findNavController()
                                if (navController.currentDestination?.id == R.id.composeFragment) {
                                    navController.navigate(
                                        R.id.action_compose_to_agent_progress,
                                        AgentBriefArgs.toBundle(event.brief),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderUiState(state: ComposeUiState) {
        val form = state.formState

        // Cập nhật text input khi có sự khác biệt (tránh con trỏ bị nhảy khi nhập)
        if (binding.etTopic.text?.toString() != form.topic) {
            binding.etTopic.setText(form.topic)
            binding.etTopic.setSelection(form.topic.length)
        }
        if (binding.etGoal.text?.toString() != form.goal) {
            binding.etGoal.setText(form.goal)
        }
        if (binding.etAudience.text?.toString() != form.audience) {
            binding.etAudience.setText(form.audience)
        }

        // Khôi phục text hiển thị của ô giọng văn khi màn hình được tạo lại (vd: đổi ngôn ngữ ở Cài đặt)
        val expectedToneLabel = ToneOption.ALL
            .firstOrNull { it.key == form.tone }
            ?.let { getString(it.labelRes) }
            .orEmpty()
        if (binding.actvTone.text?.toString() != expectedToneLabel) {
            binding.actvTone.setText(expectedToneLabel, false)
        }

        // Cập nhật lỗi
        binding.layoutTopic.error = form.topicError?.let { getString(it) }
        binding.layoutGoal.error = form.goalError?.let { getString(it) }
        binding.layoutAudience.error = form.audienceError?.let { getString(it) }
        binding.layoutTone.error = form.toneError?.let { getString(it) }

        if (form.channelsError != null) {
            binding.tvChannelsError.setText(form.channelsError)
            binding.tvChannelsError.visibility = View.VISIBLE
        } else {
            binding.tvChannelsError.visibility = View.GONE
        }

        // Cập nhật kênh đã chọn
        val fbChecked = form.selectedChannels.contains(ChannelType.FACEBOOK)
        if (binding.cbChannelFacebook.isChecked != fbChecked) {
            binding.cbChannelFacebook.isChecked = fbChecked
        }
        val liChecked = form.selectedChannels.contains(ChannelType.LINKEDIN)
        if (binding.cbChannelLinkedIn.isChecked != liChecked) {
            binding.cbChannelLinkedIn.isChecked = liChecked
        }

        // Cập nhật ngôn ngữ
        val targetRadioId = if (form.language == ContentLanguage.EN) R.id.rbLanguageEn else R.id.rbLanguageVi
        if (binding.rgLanguage.checkedRadioButtonId != targetRadioId) {
            binding.rgLanguage.check(targetRadioId)
        }

        renderUrlImport(state)
        binding.btnSuggestTopic.isEnabled = !state.isSubmitting

        // Cập nhật nút Tiếp tục
        binding.btnContinue.isEnabled = form.isFormValid && !state.isSubmitting && !state.urlImport.isLoading
        binding.btnContinue.setText(R.string.action_continue)
    }

    private fun renderUrlImport(state: ComposeUiState) {
        val urlImport = state.urlImport
        if (binding.switchUrlImport.isChecked != urlImport.isEnabled) {
            binding.switchUrlImport.isChecked = urlImport.isEnabled
        }
        binding.switchUrlImport.isEnabled = !state.isSubmitting
        binding.layoutUrlImport.visibility = if (urlImport.isEnabled) View.VISIBLE else View.GONE

        if (binding.etSourceUrl.text?.toString() != urlImport.url) {
            binding.etSourceUrl.setText(urlImport.url)
            binding.etSourceUrl.setSelection(urlImport.url.length)
        }
        binding.layoutSourceUrl.error = urlImport.urlError?.let { getString(it) }

        val status = urlImport.status
        val isLoading = status is UrlImportStatus.Loading
        binding.btnReadArticle.isEnabled = !isLoading && !state.isSubmitting
        binding.btnCancelReadArticle.visibility = if (isLoading) View.VISIBLE else View.GONE
        binding.layoutReadArticleLoading.visibility = if (isLoading) View.VISIBLE else View.GONE

        if (status is UrlImportStatus.Preview) {
            binding.cardSourcePreview.visibility = View.VISIBLE
            binding.tvSourceTitle.text = status.title
            binding.tvSourceSite.text = getString(R.string.compose_url_preview_site, status.siteName, status.sourceUrl)
            binding.tvSourceExcerpt.text = status.excerpt
            binding.tvSourceExcerpt.visibility = if (status.excerpt.isEmpty()) View.GONE else View.VISIBLE
        } else {
            binding.cardSourcePreview.visibility = View.GONE
        }

        if (status is UrlImportStatus.Error) {
            binding.layoutReadArticleError.visibility = View.VISIBLE
            binding.tvReadArticleError.text = errorMessage(status)
            binding.btnRetryReadArticle.isEnabled = !state.isSubmitting
        } else {
            binding.layoutReadArticleError.visibility = View.GONE
        }
    }

    private fun errorMessage(error: UrlImportStatus.Error): String {
        val messageRes = UrlImportErrorMessages.messageRes(error.failure)
        if (!UrlImportErrorMessages.showsHttpCode(error.failure)) return getString(messageRes)
        val code = error.httpCode ?: return getString(R.string.compose_url_error_unknown)
        return getString(messageRes, code)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
