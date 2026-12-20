package com.lttbdd.socialagent.feature.compose

import android.app.Activity
import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.ImageView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.core.view.isVisible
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
import com.lttbdd.socialagent.databinding.ItemImageInputBinding
import com.lttbdd.socialagent.feature.agent.AgentBriefArgs
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    /** Photo Picker (Issue #59): không cần quyền đọc bộ nhớ. */
    private val pickImagesLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(ImageImportUiState.MAX_IMAGES),
    ) { uris ->
        viewModel.onImagesPicked(uris.map { it.toString() })
    }

    /** Camera hệ thống ghi ảnh vào file tạm do ViewModel chuẩn bị (Issue #59). */
    private val takePictureLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        viewModel.onPhotoCaptured(success)
    }

    /** Ảnh xem trước đã giải mã (nhỏ) theo đường dẫn; xóa khi view bị hủy. */
    private val thumbnails = mutableMapOf<String, Bitmap>()

    /** Danh sách ảnh đang hiển thị, để chỉ dựng lại hàng ảnh khi danh sách đổi. */
    private var renderedImagePaths: List<String>? = null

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
        setupImageImportListeners()
        setupTopicSuggestions()
    }

    /** Nhập từ ảnh (Issue #59): bật/tắt, chọn/chụp ảnh, Đọc ảnh, Hủy, Thử lại, mở màn chọn model, sửa nội dung. */
    private fun setupImageImportListeners() {
        binding.tvImageImportHelp.text = getString(R.string.compose_image_import_help, ImageImportUiState.MAX_IMAGES)
        binding.switchImageImport.setOnCheckedChangeListener { _, isChecked ->
            viewModel.onImageImportToggled(isChecked)
        }
        binding.btnPickImages.setOnClickListener { launchImagePicker() }
        binding.btnTakePhoto.setOnClickListener { viewModel.onTakePhotoRequested() }
        binding.btnReadImages.setOnClickListener { viewModel.onReadImages() }
        binding.btnCancelReadImages.setOnClickListener { viewModel.onCancelReadImages() }
        binding.btnRetryReadImages.setOnClickListener { viewModel.onReadImages() }
        binding.btnOpenModelSelection.setOnClickListener { openModelSelection() }
        binding.etImageNotes.doAfterTextChanged {
            viewModel.onImageNotesChanged(it?.toString().orEmpty())
        }
    }

    private fun launchImagePicker() {
        try {
            pickImagesLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: ActivityNotFoundException) {
            AppSnackbar.show(binding.root, R.string.compose_image_error_unreadable)
        }
    }

    private fun launchCamera(uri: String) {
        try {
            takePictureLauncher.launch(uri.toUri())
        } catch (_: ActivityNotFoundException) {
            viewModel.onCameraUnavailable()
        }
    }

    /** Model đang chọn không đọc được ảnh: mở màn chọn model (F8). */
    private fun openModelSelection() {
        val navController = findNavController()
        if (navController.currentDestination?.id == R.id.composeFragment) {
            navController.navigate(R.id.action_compose_to_model_selection)
        }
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
                            is ComposeEvent.LaunchCamera -> launchCamera(event.uri)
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
        renderImageImport(state)
        binding.btnSuggestTopic.isEnabled = !state.isSubmitting

        // Cập nhật nút Tiếp tục
        binding.btnContinue.isEnabled = form.isFormValid && !state.isSubmitting && !state.urlImport.isLoading &&
            !state.imageImport.isBusy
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

    private fun renderImageImport(state: ComposeUiState) {
        val image = state.imageImport
        if (binding.switchImageImport.isChecked != image.isEnabled) {
            binding.switchImageImport.isChecked = image.isEnabled
        }
        binding.switchImageImport.isEnabled = !state.isSubmitting
        binding.layoutImageImport.isVisible = image.isEnabled

        val canAdd = image.canAddImages && !state.isSubmitting
        binding.btnPickImages.isEnabled = canAdd
        binding.btnTakePhoto.isEnabled = canAdd
        binding.tvImageCount.text = getString(
            R.string.compose_image_count,
            image.images.size,
            ImageImportUiState.MAX_IMAGES,
        )
        renderImagePreviews(image.images, removable = !image.isReading && !state.isSubmitting)
        binding.layoutImageProcessing.isVisible = image.processingCount > 0

        val message = image.message
        binding.tvImageImportMessage.isVisible = message != null
        if (message != null) {
            binding.tvImageImportMessage.text = if (message == R.string.compose_image_limit) {
                getString(message, ImageImportUiState.MAX_IMAGES)
            } else {
                getString(message)
            }
        }

        val reading = image.isReading
        binding.btnReadImages.isVisible = image.images.isNotEmpty() || reading
        binding.btnReadImages.isEnabled = image.canRead && !state.isSubmitting
        binding.btnCancelReadImages.isVisible = reading
        binding.layoutReadImagesLoading.isVisible = reading

        val status = image.status
        binding.layoutReadImagesError.isVisible = status is ImageReadStatus.Error
        if (status is ImageReadStatus.Error) {
            binding.tvReadImagesError.setText(ImageImportMessages.readErrorRes(status.failure))
            binding.btnRetryReadImages.isVisible =
                ImageImportMessages.canRetry(status.failure) && image.images.isNotEmpty()
            binding.btnRetryReadImages.isEnabled = image.canRead && !state.isSubmitting
            binding.btnOpenModelSelection.isVisible = ImageImportMessages.opensModelSelection(status.failure)
        }

        val notes = image.notes
        binding.layoutImageNotes.isVisible = notes != null
        if (notes != null) {
            binding.tvImageNotesInfo.text = resources.getQuantityString(
                R.plurals.compose_image_notes_info,
                image.readImageCount,
                image.readImageCount,
            )
            if (binding.etImageNotes.text?.toString() != notes) {
                binding.etImageNotes.setText(notes)
            }
            binding.etImageNotes.isEnabled = !state.isSubmitting
        }
        binding.layoutImageNotesField.error = image.notesError?.let { getString(it) }
    }

    /** Dựng lại hàng ảnh xem trước khi danh sách đổi; ảnh nhỏ được giải mã trên luồng IO. */
    private fun renderImagePreviews(paths: List<String>, removable: Boolean) {
        val container = binding.containerImagePreviews
        if (paths != renderedImagePaths) {
            renderedImagePaths = paths
            container.removeAllViews()
            thumbnails.keys.retainAll(paths.toSet())
            paths.forEachIndexed { index, path ->
                val item = ItemImageInputBinding.inflate(layoutInflater, container, false)
                item.ivImageInput.contentDescription = getString(R.string.compose_image_preview_cd, index + 1)
                item.btnRemoveImageInput.contentDescription = getString(R.string.compose_image_remove_cd, index + 1)
                item.btnRemoveImageInput.setOnClickListener { viewModel.onImageRemoved(path) }
                loadThumbnail(path, item.ivImageInput)
                container.addView(item.root)
            }
        }
        binding.scrollImagePreviews.isVisible = paths.isNotEmpty()
        for (index in 0 until container.childCount) {
            container.getChildAt(index).findViewById<View>(R.id.btnRemoveImageInput).isEnabled = removable
        }
    }

    private fun loadThumbnail(path: String, target: ImageView) {
        thumbnails[path]?.let { cached ->
            target.setImageBitmap(cached)
            return
        }
        val size = resources.getDimensionPixelSize(R.dimen.image_input_preview_size)
        viewLifecycleOwner.lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) { decodeThumbnail(path, size) } ?: return@launch
            thumbnails[path] = bitmap
            target.setImageBitmap(bitmap)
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
        thumbnails.clear()
        renderedImagePaths = null
        _binding = null
    }

    private companion object {
        /** Giải mã ảnh xem trước với cạnh ngắn vừa đủ [size] px; file hỏng hoặc đã bị xóa thì trả `null`. */
        fun decodeThumbnail(path: String, size: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (min(bounds.outWidth, bounds.outHeight) / (sample * 2) >= size) sample *= 2
            return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }
}
