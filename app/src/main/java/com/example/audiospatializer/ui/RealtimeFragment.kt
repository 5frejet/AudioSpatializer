package com.example.audiospatializer.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.audiospatializer.R
import com.example.audiospatializer.audio.SpatialUpmixEngine
import com.example.audiospatializer.service.RealtimePlayerService
import com.example.audiospatializer.util.FormatUtils
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.slider.Slider
import kotlinx.coroutines.launch

/**
 * リアルタイム 5.1ch 空間オーディオ再生画面。
 *
 * Android 標準 Spatializer を通じて、通常ステレオおよびバイノーラル録音音源を
 * リアルタイム空間化して再生する。
 */
class RealtimeFragment : Fragment() {

    private lateinit var soundfieldView: SpatialSoundfieldView
    private lateinit var trackHeaderArea: View
    private lateinit var fileNameText: TextView
    private lateinit var statusMetaText: TextView
    private lateinit var seekSection: View
    private lateinit var seekSlider: Slider
    private lateinit var positionText: TextView
    private lateinit var durationText: TextView
    private lateinit var warningCard: MaterialCardView
    private lateinit var warningText: TextView
    private lateinit var profileGroup: ChipGroup
    private lateinit var profileDescText: TextView
    private lateinit var intensitySlider: Slider
    private lateinit var intensityValueText: TextView
    private lateinit var ambienceSlider: Slider
    private lateinit var ambienceValueText: TextView
    private lateinit var bassSlider: Slider
    private lateinit var bassValueText: TextView
    private lateinit var controlBar: MaterialCardView
    private lateinit var btnSelectFile: MaterialButton
    private lateinit var btnPlayPause: FloatingActionButton
    private lateinit var btnStop: MaterialButton

    private var service: RealtimePlayerService? = null
    private var bound = false
    private var isUserSeeking = false
    private var isSyncingControls = false
    private var currentProfile = SpatialUpmixEngine.Profile.IMMERSIVE
    private var currentSpatializerActive = false
    private var currentHeadTrackingActive = false
    private var currentPlayerState = RealtimePlayerService.PlayerState.IDLE

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? RealtimePlayerService.LocalBinder
            service = localBinder?.getService()
            bound = true
            syncControlsFromService()
            observeService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            try {
                requireContext().contentResolver.takePersistableUriPermission(
                    it,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            service?.loadFile(it)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_realtime, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        soundfieldView = view.findViewById(R.id.realtimeSoundfieldView)
        trackHeaderArea = view.findViewById(R.id.trackHeaderArea)
        fileNameText = view.findViewById(R.id.fileNameText)
        statusMetaText = view.findViewById(R.id.statusMetaText)
        seekSection = view.findViewById(R.id.seekSection)
        seekSlider = view.findViewById(R.id.realtimeSeekSlider)
        positionText = view.findViewById(R.id.realtimePositionText)
        durationText = view.findViewById(R.id.realtimeDurationText)
        warningCard = view.findViewById(R.id.warningCard)
        warningText = view.findViewById(R.id.warningText)
        profileGroup = view.findViewById(R.id.realtimeProfileGroup)
        profileDescText = view.findViewById(R.id.profileDescText)
        intensitySlider = view.findViewById(R.id.intensitySlider)
        intensityValueText = view.findViewById(R.id.intensityValueText)
        ambienceSlider = view.findViewById(R.id.ambienceSlider)
        ambienceValueText = view.findViewById(R.id.ambienceValueText)
        bassSlider = view.findViewById(R.id.bassSlider)
        bassValueText = view.findViewById(R.id.bassValueText)
        controlBar = view.findViewById(R.id.controlBar)
        btnSelectFile = view.findViewById(R.id.btnSelectFile)
        btnPlayPause = view.findViewById(R.id.btnPlayPause)
        btnStop = view.findViewById(R.id.btnStop)

        ExpressiveMotion.attachPressSpring(btnSelectFile, 0.92f)
        ExpressiveMotion.attachPressSpring(btnPlayPause, 0.92f)
        ExpressiveMotion.attachPressSpring(btnStop, 0.92f)

        val baseMargin = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(controlBar) { dock, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            dock.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = baseMargin + bottom
            }
            insets
        }

        setupControls()
        updateSoundfieldPreview()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    RealtimePlayerService.playerState.collect { state ->
                        currentPlayerState = state
                        updateUI(state)
                    }
                }
                launch {
                    RealtimePlayerService.errorMessage.collect { error ->
                        if (error != null) {
                            warningCard.visibility = View.VISIBLE
                            warningText.text = error
                        } else {
                            warningCard.visibility = View.GONE
                        }
                    }
                }
            }
        }
    }

    private fun setupControls() {
        val openPicker = View.OnClickListener {
            filePickerLauncher.launch(arrayOf("audio/*"))
        }
        btnSelectFile.setOnClickListener(openPicker)
        trackHeaderArea.setOnClickListener(openPicker)

        btnPlayPause.setOnClickListener {
            service?.togglePlayPause()
        }

        btnStop.setOnClickListener {
            service?.stop()
        }

        profileGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isSyncingControls) return@setOnCheckedStateChangeListener
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val profile = when (checkedId) {
                R.id.chipProfileBinaural -> SpatialUpmixEngine.Profile.BINAURAL_ENHANCED
                R.id.chipProfileCinema -> SpatialUpmixEngine.Profile.CINEMA
                R.id.chipProfileStudio -> SpatialUpmixEngine.Profile.STUDIO
                else -> SpatialUpmixEngine.Profile.IMMERSIVE
            }
            currentProfile = profile
            profileDescText.text = getProfileDescription(profile)
            service?.setSpatialProfile(profile)
            ambienceSlider.value = profile.defaultAmbience
            ambienceValueText.text = "${(profile.defaultAmbience * 100).toInt()}%"
            ExpressiveMotion.springPop(soundfieldView, 0.96f)
            updateSoundfieldPreview()
            if (currentPlayerState != RealtimePlayerService.PlayerState.IDLE) {
                updateUI(currentPlayerState)
            }
        }

        intensitySlider.addOnChangeListener { _, value, fromUser ->
            intensityValueText.text = "${(value * 100).toInt()}%"
            if (fromUser && !isSyncingControls) service?.setIntensity(value)
            updateSoundfieldPreview()
        }

        ambienceSlider.addOnChangeListener { _, value, fromUser ->
            ambienceValueText.text = "${(value * 100).toInt()}%"
            if (fromUser && !isSyncingControls) service?.setAmbience(value)
            updateSoundfieldPreview()
        }

        bassSlider.addOnChangeListener { _, value, fromUser ->
            bassValueText.text = "${(value * 100).toInt()}%"
            if (fromUser && !isSyncingControls) service?.setBassBoost(value)
            updateSoundfieldPreview()
        }

        seekSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                isUserSeeking = false
                service?.seekTo(slider.value.toLong())
            }
        })

        seekSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                positionText.text = FormatUtils.formatDuration(value.toLong())
            }
        }
    }

    private fun syncControlsFromService() {
        val svc = service ?: return
        isSyncingControls = true
        try {
            val profile = svc.spatialProfile.value
            currentProfile = profile
            val chipId = when (profile) {
                SpatialUpmixEngine.Profile.BINAURAL_ENHANCED -> R.id.chipProfileBinaural
                SpatialUpmixEngine.Profile.CINEMA -> R.id.chipProfileCinema
                SpatialUpmixEngine.Profile.STUDIO -> R.id.chipProfileStudio
                else -> R.id.chipProfileImmersive
            }
            profileGroup.check(chipId)
            profileDescText.text = getProfileDescription(profile)

            val intensity = svc.intensity.value.coerceIn(0f, 1f)
            val ambience = svc.ambience.value.coerceIn(0f, 1f)
            val bass = svc.bassBoost.value.coerceIn(0f, 1f)
            intensitySlider.value = intensity
            intensityValueText.text = "${(intensity * 100).toInt()}%"
            ambienceSlider.value = ambience
            ambienceValueText.text = "${(ambience * 100).toInt()}%"
            bassSlider.value = bass
            bassValueText.text = "${(bass * 100).toInt()}%"
            updateSoundfieldPreview()
        } finally {
            isSyncingControls = false
        }
    }

    private fun getProfileDescription(profile: SpatialUpmixEngine.Profile): String = when (profile) {
        SpatialUpmixEngine.Profile.BINAURAL_ENHANCED -> getString(R.string.output_mode_binaural_enhanced_desc)
        SpatialUpmixEngine.Profile.CINEMA -> getString(R.string.output_mode_cinema_desc)
        SpatialUpmixEngine.Profile.STUDIO -> getString(R.string.output_mode_studio_desc)
        else -> getString(R.string.output_mode_immersive_desc)
    }

    private fun updateSoundfieldPreview() {
        soundfieldView.setPreviewConfig(
            intensity = intensitySlider.value,
            ambience = ambienceSlider.value,
            bassBoost = bassSlider.value,
            is71 = false,
            binauralEnhanced = currentProfile == SpatialUpmixEngine.Profile.BINAURAL_ENHANCED
        )
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(requireContext(), RealtimePlayerService::class.java)
        requireContext().startService(intent)
        requireContext().bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (bound) {
            requireContext().unbindService(serviceConnection)
            bound = false
        }
    }

    private fun updateUI(state: RealtimePlayerService.PlayerState) {
        val isPlaying = state == RealtimePlayerService.PlayerState.PLAYING
        ExpressiveMotion.morphFabShape(btnPlayPause, isPlaying)

        when (state) {
            RealtimePlayerService.PlayerState.IDLE -> {
                fileNameText.text = getString(R.string.select_audio_file)
                statusMetaText.text = getString(R.string.tap_to_pick_file)
                seekSection.visibility = View.GONE
                btnPlayPause.isEnabled = false
                btnPlayPause.setImageResource(R.drawable.ic_play_24)
                btnPlayPause.contentDescription = getString(R.string.player_play)
                btnStop.isEnabled = false
                soundfieldView.setChannelLevels(FloatArray(6), active = false)
            }
            RealtimePlayerService.PlayerState.LOADED -> {
                seekSection.visibility = View.VISIBLE
                btnPlayPause.isEnabled = true
                btnPlayPause.setImageResource(R.drawable.ic_play_24)
                btnPlayPause.contentDescription = getString(R.string.player_play)
                btnStop.isEnabled = false
                refreshStatusMetaLine()
                soundfieldView.setChannelLevels(FloatArray(6), active = false)
            }
            RealtimePlayerService.PlayerState.PLAYING -> {
                seekSection.visibility = View.VISIBLE
                btnPlayPause.isEnabled = true
                btnPlayPause.setImageResource(R.drawable.ic_pause_24)
                btnPlayPause.contentDescription = getString(R.string.player_pause)
                btnStop.isEnabled = true
                refreshStatusMetaLine()
            }
            RealtimePlayerService.PlayerState.PAUSED -> {
                seekSection.visibility = View.VISIBLE
                btnPlayPause.isEnabled = true
                btnPlayPause.setImageResource(R.drawable.ic_play_24)
                btnPlayPause.contentDescription = getString(R.string.player_play)
                btnStop.isEnabled = true
                refreshStatusMetaLine()
                soundfieldView.setChannelLevels(FloatArray(6), active = false)
            }
        }
    }

    private fun refreshStatusMetaLine() {
        val modeLabel = if (currentProfile == SpatialUpmixEngine.Profile.BINAURAL_ENHANCED) {
            getString(R.string.notification_binaural_spatial)
        } else {
            getString(R.string.notification_51_spatial)
        }
        val spatialLabel = when {
            currentSpatializerActive && currentHeadTrackingActive -> getString(R.string.status_spatial_with_ht)
            currentSpatializerActive -> getString(R.string.status_spatial_active)
            else -> getString(R.string.status_spatial_standby)
        }
        statusMetaText.text = "$modeLabel · $spatialLabel"
    }

    private fun observeService() {
        val svc = service ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    svc.currentFileName.collect { name ->
                        if (name != null && currentPlayerState != RealtimePlayerService.PlayerState.IDLE) {
                            fileNameText.text = name
                        }
                    }
                }
                launch {
                    svc.spatializerActive.collect { active ->
                        currentSpatializerActive = active
                        if (currentPlayerState != RealtimePlayerService.PlayerState.IDLE) {
                            refreshStatusMetaLine()
                        }
                    }
                }
                launch {
                    svc.headTrackingActive.collect { active ->
                        currentHeadTrackingActive = active
                        if (currentPlayerState != RealtimePlayerService.PlayerState.IDLE) {
                            refreshStatusMetaLine()
                        }
                    }
                }
                launch {
                    svc.channelLevels.collect { levels ->
                        if (currentPlayerState == RealtimePlayerService.PlayerState.PLAYING) {
                            soundfieldView.setChannelLevels(levels, active = true)
                        }
                    }
                }
                launch {
                    svc.durationMsFlow.collect { dur ->
                        durationText.text = FormatUtils.formatDuration(dur)
                        if (dur > 0L) {
                            seekSlider.valueTo = dur.toFloat()
                        }
                    }
                }
                launch {
                    svc.positionMs.collect { pos ->
                        if (!isUserSeeking && seekSlider.valueTo > 0f) {
                            seekSlider.value = pos.toFloat().coerceIn(0f, seekSlider.valueTo)
                            positionText.text = FormatUtils.formatDuration(pos)
                        }
                    }
                }
            }
        }
    }
}
