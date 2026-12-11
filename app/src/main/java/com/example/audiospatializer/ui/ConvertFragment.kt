package com.example.audiospatializer.ui

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.audiospatializer.AudioProcessor
import com.example.audiospatializer.AudioSpatializerApp
import com.example.audiospatializer.R
import com.example.audiospatializer.audio.SpatialUpmixEngine
import com.example.audiospatializer.data.ConvertedTrack
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * オーディオ変換画面 (Material 3 Expressive)
 *
 * - 空間プロファイルチップ (Immersive / Cinema / Studio / 7.1ch / Fast)
 * - 空間幅 & 低音LFE の音響チューニングスライダー + 仮想音場マッププレビュー
 * - Material 3 Expressive Wavy LinearProgressIndicator による進捗表示
 */
class ConvertFragment : Fragment() {

    private lateinit var btnPick: MaterialButton
    private lateinit var selectedFileName: TextView
    private lateinit var selectedFileInfo: TextView
    private lateinit var btnClearFile: MaterialButton
    private lateinit var profileChipGroup: ChipGroup
    private lateinit var outputModeDescription: TextView
    private lateinit var outputModeCard: MaterialCardView
    private lateinit var progressCard: MaterialCardView
    private lateinit var convertPlaceholderCard: MaterialCardView
    private lateinit var fileSelectionCard: MaterialCardView
    private lateinit var actionButtonsContainer: MaterialCardView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var progressText: TextView
    private lateinit var progressPercentText: TextView
    private lateinit var statusIcon: ImageView
    private lateinit var btnStart: ExtendedFloatingActionButton
    private lateinit var btnCancel: MaterialButton
    private lateinit var soundfieldPreview: SpatialSoundfieldView
    private lateinit var widthSlider: Slider
    private lateinit var widthValueText: TextView
    private lateinit var bassSlider: Slider
    private lateinit var bassValueText: TextView

    private var selectedOutputMode: AudioProcessor.OutputMode = AudioProcessor.OutputMode.HRTF_SURROUND_5_1_IMMERSIVE
    private var selectedUri: Uri? = null
    private var conversionJob: Job? = null

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "audio_conversion_channel"
        private const val NOTIFICATION_ID = 1001

        private val _conversionProgress = MutableStateFlow(ConversionState())
        val conversionProgress = _conversionProgress.asStateFlow()

        private var activeJob: Job? = null
    }

    data class ConversionState(
        val isConverting: Boolean = false,
        val progress: Int = 0,
        val stage: String = "",
        val fileName: String? = null,
        val result: ConversionResult? = null
    )

    enum class ConversionResult { SUCCESS, FAILED, CANCELLED }

    private val isConverting: Boolean
        get() = _conversionProgress.value.isConverting

    private lateinit var pickLauncher: ActivityResultLauncher<Intent>
    private lateinit var notificationPermissionLauncher: ActivityResultLauncher<String>

    private lateinit var audioProcessor: AudioProcessor

    private val repository by lazy {
        (requireActivity().application as AudioSpatializerApp).repository
    }

    private val notificationManager by lazy {
        requireContext().getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioProcessor = AudioProcessor(requireContext())

        notificationPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { /* ignore */ }

        pickLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                result.data?.data?.let { uri ->
                    try {
                        val flags = (result.data?.flags ?: 0) and
                            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                        if (flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
                            requireContext().contentResolver.takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        }
                    } catch (_: Exception) {}
                    setSelectedFile(uri)
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? = inflater.inflate(R.layout.fragment_convert, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        initViews(view)
        setupInsets(view)
        setupListeners()
        createNotificationChannel()
        requestNotificationPermissionIfNeeded()
        observeConversionState()
        updateSoundfieldPreview()
        updateUIState()
    }

    private fun initViews(view: View) {
        btnPick = view.findViewById(R.id.btnPick)
        selectedFileName = view.findViewById(R.id.selectedFileName)
        selectedFileInfo = view.findViewById(R.id.selectedFileInfo)
        btnClearFile = view.findViewById(R.id.btnClearFile)
        profileChipGroup = view.findViewById(R.id.profileChipGroup)
        outputModeDescription = view.findViewById(R.id.outputModeDescription)
        outputModeCard = view.findViewById(R.id.outputModeCard)
        progressCard = view.findViewById(R.id.progressCard)
        convertPlaceholderCard = view.findViewById(R.id.convertPlaceholderCard)
        fileSelectionCard = view.findViewById(R.id.fileSelectionCard)
        actionButtonsContainer = view.findViewById(R.id.actionButtonsContainer)
        progressBar = view.findViewById(R.id.progressBar)
        progressText = view.findViewById(R.id.progressText)
        progressPercentText = view.findViewById(R.id.progressPercentText)
        statusIcon = view.findViewById(R.id.statusIcon)
        btnStart = view.findViewById(R.id.btnStart)
        btnCancel = view.findViewById(R.id.btnCancel)
        soundfieldPreview = view.findViewById(R.id.convertSoundfieldPreview)
        widthSlider = view.findViewById(R.id.convertWidthSlider)
        widthValueText = view.findViewById(R.id.convertWidthValue)
        bassSlider = view.findViewById(R.id.convertBassSlider)
        bassValueText = view.findViewById(R.id.convertBassValue)

        ExpressiveMotion.attachPressSpring(btnPick, 0.92f)
        ExpressiveMotion.attachPressSpring(btnStart, 0.96f)
        ExpressiveMotion.attachPressSpring(btnCancel, 0.92f)
        ExpressiveMotion.attachPressSpring(convertPlaceholderCard, 0.97f)
    }

    private fun setupInsets(view: View) {
        val baseMargin = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(actionButtonsContainer) { dock, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            dock.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = baseMargin + bottom
            }
            insets
        }
    }

    private fun setupListeners() {
        btnPick.setOnClickListener { openPicker() }
        convertPlaceholderCard.setOnClickListener { openPicker() }
        btnClearFile.setOnClickListener { clearSelectedFile() }
        btnStart.setOnClickListener { startConversion() }
        btnCancel.setOnClickListener { cancelConversion() }

        profileChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            selectedOutputMode = when (checkedId) {
                R.id.chipModeCinema -> AudioProcessor.OutputMode.HRTF_SURROUND_5_1_CINEMA
                R.id.chipModeStudio -> AudioProcessor.OutputMode.HRTF_SURROUND_5_1_STUDIO
                R.id.chipMode71 -> AudioProcessor.OutputMode.HRTF_SURROUND_7_1
                R.id.chipModeFast -> AudioProcessor.OutputMode.HRTF_SURROUND_5_1_FAST
                else -> AudioProcessor.OutputMode.HRTF_SURROUND_5_1_IMMERSIVE
            }
            outputModeDescription.text = when (selectedOutputMode) {
                AudioProcessor.OutputMode.HRTF_SURROUND_5_1_CINEMA -> getString(R.string.output_mode_cinema_desc)
                AudioProcessor.OutputMode.HRTF_SURROUND_5_1_STUDIO -> getString(R.string.output_mode_studio_desc)
                AudioProcessor.OutputMode.HRTF_SURROUND_7_1 -> getString(R.string.output_mode_71_desc)
                AudioProcessor.OutputMode.HRTF_SURROUND_5_1_FAST -> getString(R.string.output_mode_fast_desc)
                else -> getString(R.string.output_mode_immersive_desc)
            }
            ExpressiveMotion.springPop(soundfieldPreview, 0.94f)
            updateSoundfieldPreview()
            updateUIState()
        }

        widthSlider.addOnChangeListener { _, value, _ ->
            widthValueText.text = "${(value * 100).toInt()}%"
            updateSoundfieldPreview()
        }

        bassSlider.addOnChangeListener { _, value, _ ->
            bassValueText.text = "${(value * 100).toInt()}%"
            updateSoundfieldPreview()
        }
    }

    private fun updateSoundfieldPreview() {
        val ambience = when (selectedOutputMode) {
            AudioProcessor.OutputMode.HRTF_SURROUND_5_1_CINEMA -> SpatialUpmixEngine.Profile.CINEMA.defaultAmbience
            AudioProcessor.OutputMode.HRTF_SURROUND_5_1_STUDIO -> SpatialUpmixEngine.Profile.STUDIO.defaultAmbience
            AudioProcessor.OutputMode.HRTF_SURROUND_5_1_FAST -> SpatialUpmixEngine.Profile.FAST.defaultAmbience
            else -> SpatialUpmixEngine.Profile.IMMERSIVE.defaultAmbience
        }
        soundfieldPreview.setPreviewConfig(
            intensity = widthSlider.value,
            ambience = ambience,
            bassBoost = bassSlider.value,
            is71 = selectedOutputMode == AudioProcessor.OutputMode.HRTF_SURROUND_7_1,
            binaural = selectedOutputMode == AudioProcessor.OutputMode.HRTF_BINAURAL
        )
    }

    private fun observeConversionState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                conversionProgress.collect { state ->
                    updateUIFromState(state)
                }
            }
        }
    }

    private fun updateUIFromState(state: ConversionState) {
        if (!isAdded) return

        val clampedProgress = state.progress.coerceIn(0, 100)
        progressBar.setProgressCompat(clampedProgress, true)
        progressPercentText.text = "${clampedProgress}%"

        when {
            state.result == ConversionResult.SUCCESS -> {
                progressText.text = getString(R.string.status_done)
                statusIcon.setImageResource(R.drawable.ic_check_circle_24)
                statusIcon.visibility = View.VISIBLE
                progressBar.setProgressCompat(100, true)
                progressPercentText.text = "100%"
            }
            state.result == ConversionResult.FAILED -> {
                progressText.text = getString(R.string.status_failed)
                statusIcon.setImageResource(R.drawable.ic_error_24)
                statusIcon.visibility = View.VISIBLE
            }
            state.result == ConversionResult.CANCELLED -> {
                progressText.text = getString(R.string.status_cancelled)
                statusIcon.visibility = View.GONE
                progressBar.setProgressCompat(0, true)
                progressPercentText.text = "0%"
            }
            state.isConverting -> {
                statusIcon.visibility = View.GONE
                progressText.text = state.stage.ifEmpty { getString(R.string.status_spatializing) }
            }
        }

        updateUIState()
    }

    private fun updateUIState() {
        val hasFile = selectedUri != null

        fileSelectionCard.visibility = if (hasFile) View.VISIBLE else View.GONE
        convertPlaceholderCard.visibility = if (hasFile || isConverting) View.GONE else View.VISIBLE
        progressCard.visibility = if (hasFile || isConverting) View.VISIBLE else View.GONE

        btnStart.isEnabled = hasFile && !isConverting
        btnCancel.isEnabled = isConverting
        btnPick.isEnabled = !isConverting
        btnClearFile.isEnabled = !isConverting

        outputModeCard.alpha = if (!isConverting) 1f else 0.6f
        for (i in 0 until profileChipGroup.childCount) {
            profileChipGroup.getChildAt(i).isEnabled = !isConverting
        }
        widthSlider.isEnabled = !isConverting
        bassSlider.isEnabled = !isConverting

        val state = _conversionProgress.value
        if (!isConverting && state.result == null) {
            if (hasFile) {
                progressText.text = getString(R.string.status_file_selected)
            } else {
                progressText.text = getString(R.string.status_ready)
            }
            statusIcon.visibility = View.GONE
            progressBar.progress = 0
            progressPercentText.text = "0%"
        }
    }

    private fun openPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "audio/wav", "audio/x-wav",
                    "audio/flac", "audio/x-flac",
                    "audio/aac", "audio/mp4", "audio/m4a",
                    "audio/mpeg", "audio/mp3"
                )
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        pickLauncher.launch(intent)
    }

    private fun setSelectedFile(uri: Uri) {
        selectedUri = uri
        _conversionProgress.value = ConversionState()

        val cursor = requireContext().contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)

                val name = if (nameIndex >= 0) it.getString(nameIndex) else "Unknown"
                val size = if (sizeIndex >= 0) it.getLong(sizeIndex) else 0L

                selectedFileName.text = name
                selectedFileInfo.text = formatFileSize(size)
            }
        }

        updateUIState()
        ExpressiveMotion.springPop(fileSelectionCard, 0.94f)
    }

    private fun clearSelectedFile() {
        selectedUri = null
        _conversionProgress.value = ConversionState()
        updateUIState()
    }

    private fun formatFileSize(bytes: Long): String {
        return when {
            bytes >= 1024 * 1024 -> getString(R.string.file_size_format, bytes / (1024f * 1024f))
            bytes >= 1024 -> getString(R.string.file_size_kb_format, bytes / 1024f)
            else -> "$bytes B"
        }
    }

    private fun startConversion() {
        val uri = selectedUri ?: return
        val selectedMode = selectedOutputMode
        val tuning = AudioProcessor.SpatialTuning(
            intensity = widthSlider.value,
            bassBoost = bassSlider.value
        )

        _conversionProgress.value = ConversionState(
            isConverting = true,
            progress = 0,
            stage = getString(R.string.status_preparing),
            fileName = selectedFileName.text.toString()
        )

        updateUIState()
        showProgressNotification(0, getString(R.string.status_preparing))

        val app = requireActivity().application as AudioSpatializerApp
        activeJob = app.applicationScope.launch {
            val result = withContext(Dispatchers.IO) {
                audioProcessor.processAudio(uri, selectedMode, tuning) { percent, stage ->
                    _conversionProgress.value = _conversionProgress.value.copy(
                        progress = percent.coerceIn(0, 100),
                        stage = stage
                    )
                    showProgressNotification(percent, stage)
                }
            }

            notificationManager.cancel(NOTIFICATION_ID)

            val success = result != null
            if (success) {
                result?.let { saveConvertedMetadata(it) }
            }

            _conversionProgress.value = ConversionState(
                isConverting = false,
                progress = if (success) 100 else 0,
                stage = "",
                fileName = result?.file?.name,
                result = if (success) ConversionResult.SUCCESS else ConversionResult.FAILED
            )

            showCompletionNotification(result?.file?.name, success)

            if (isAdded) {
                val message = if (success) {
                    getString(R.string.conversion_success, result!!.file.name)
                } else {
                    getString(R.string.conversion_failed)
                }
                view?.let {
                    Snackbar.make(it, message, Snackbar.LENGTH_LONG)
                        .setAnchorView(actionButtonsContainer)
                        .show()
                }
            }

            activeJob = null
        }

        conversionJob = activeJob
    }

    private fun cancelConversion() {
        activeJob?.cancel()
        activeJob = null
        conversionJob = null

        notificationManager.cancel(NOTIFICATION_ID)

        _conversionProgress.value = ConversionState(
            isConverting = false,
            progress = 0,
            stage = "",
            result = ConversionResult.CANCELLED
        )

        updateUIState()

        view?.let {
            Snackbar.make(it, getString(R.string.status_cancelled), Snackbar.LENGTH_SHORT)
                .setAnchorView(actionButtonsContainer)
                .show()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.conversion_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.conversion_notification_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun showProgressNotification(progress: Int, stage: String) {
        if (!isAdded) return
        val title = getString(R.string.conversion_notification_title)
        val text = if (progress in 1 until 100) {
            getString(R.string.status_converting_with_percent, progress)
        } else {
            stage
        }

        val notification = NotificationCompat.Builder(requireContext(), NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_transform_24)
            .setOngoing(true)
            .setProgress(100, progress, progress == 0)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setSilent(true)
            .build()

        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun showCompletionNotification(fileName: String?, success: Boolean) {
        val ctx = context ?: return
        val title = ctx.getString(R.string.conversion_notification_title)
        val text = if (success && fileName != null) {
            ctx.getString(R.string.conversion_success, fileName)
        } else {
            ctx.getString(R.string.conversion_failed)
        }

        val notification = NotificationCompat.Builder(ctx, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(
                if (success) R.drawable.ic_check_circle_24
                else R.drawable.ic_error_24
            )
            .setOngoing(false)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        notificationManager.notify(NOTIFICATION_ID + 1, notification)
    }

    private suspend fun saveConvertedMetadata(result: AudioProcessor.ProcessResult) {
        val durationMs = if (result.sampleRate > 0) {
            (result.frameCount * 1000L) / result.sampleRate
        } else {
            0L
        }
        val track = ConvertedTrack(
            displayName = result.file.name,
            filePath = result.file.absolutePath,
            durationMs = durationMs,
            sampleRate = result.sampleRate,
            channelCount = result.channelCount,
            fileSizeBytes = result.file.length(),
            outputMode = result.outputMode.name
        )
        repository.save(track)
    }
}
