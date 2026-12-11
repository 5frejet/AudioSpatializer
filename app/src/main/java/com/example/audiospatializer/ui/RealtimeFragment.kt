package com.example.audiospatializer.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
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
import com.example.audiospatializer.service.SpotifyListenerService
import com.example.audiospatializer.util.FormatUtils
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.slider.Slider
import kotlinx.coroutines.launch

/**
 * リアルタイム5.1ch空間化プレーヤー画面 (Material 3 Expressive)
 *
 * - 6チャンネル実効レベルに連動するライブ仮想音場ビジュアライザー
 * - Immersive / Cinema / Studio プロファイルの即時切替
 * - 空間の広がり・残響・LFE低音のリアルタイム調整とシーク操作
 * - 再生状態で形状モーフィングする Expressive Play/Pause FAB
 */
class RealtimeFragment : Fragment() {

    private lateinit var soundfieldView: SpatialSoundfieldView
    private lateinit var fileNameText: TextView
    private lateinit var statusMetaText: TextView
    private lateinit var seekSection: View
    private lateinit var seekSlider: Slider
    private lateinit var positionText: TextView
    private lateinit var durationText: TextView
    private lateinit var warningCard: MaterialCardView
    private lateinit var warningText: TextView
    private lateinit var profileGroup: MaterialButtonToggleGroup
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

    private var spotifyCard: MaterialCardView? = null
    private var spotifyTrackText: TextView? = null
    private var spotifyArtistText: TextView? = null
    private var btnSpotifySync: MaterialButton? = null

    private var service: RealtimePlayerService? = null
    private var bound = false
    private var isUserSeeking = false
    private var currentSpatializerActive = false
    private var currentHeadTrackingActive = false
    private var currentPlayerState = RealtimePlayerService.PlayerState.IDLE

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? RealtimePlayerService.LocalBinder
            service = localBinder?.getService()
            bound = true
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
    ): View? = inflater.inflate(R.layout.fragment_realtime, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        soundfieldView = view.findViewById(R.id.realtimeSoundfieldView)
        fileNameText = view.findViewById(R.id.fileNameText)
        statusMetaText = view.findViewById(R.id.statusMetaText)
        seekSection = view.findViewById(R.id.seekSection)
        seekSlider = view.findViewById(R.id.realtimeSeekSlider)
        positionText = view.findViewById(R.id.realtimePositionText)
        durationText = view.findViewById(R.id.realtimeDurationText)
        warningCard = view.findViewById(R.id.warningCard)
        warningText = view.findViewById(R.id.warningText)
        profileGroup = view.findViewById(R.id.realtimeProfileGroup)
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

        spotifyCard = view.findViewById(R.id.spotifyCard)
        spotifyTrackText = view.findViewById(R.id.spotifyTrackText)
        spotifyArtistText = view.findViewById(R.id.spotifyArtistText)
        btnSpotifySync = view.findViewById(R.id.btnSpotifySync)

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
                launch {
                    SpotifyListenerService.currentTrack.collect { track ->
                        updateSpotifyUI(track)
                    }
                }
            }
        }
    }

    private fun setupControls() {
        btnSelectFile.setOnClickListener {
            filePickerLauncher.launch(arrayOf("audio/*"))
        }

        btnPlayPause.setOnClickListener {
            service?.togglePlayPause()
        }

        btnStop.setOnClickListener {
            service?.stop()
        }

        btnSpotifySync?.setOnClickListener {
            checkNotificationListenerPermission()
        }

        profileGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val profile = when (checkedId) {
                R.id.btnProfileCinema -> SpatialUpmixEngine.Profile.CINEMA
                R.id.btnProfileStudio -> SpatialUpmixEngine.Profile.STUDIO
                else -> SpatialUpmixEngine.Profile.IMMERSIVE
            }
            service?.setSpatialProfile(profile)
            ambienceSlider.value = profile.defaultAmbience
            ambienceValueText.text = "${(profile.defaultAmbience * 100).toInt()}%"
            ExpressiveMotion.springPop(soundfieldView, 0.95f)
            updateSoundfieldPreview()
        }

        intensitySlider.addOnChangeListener { _, value, fromUser ->
            intensityValueText.text = "${(value * 100).toInt()}%"
            if (fromUser) service?.setIntensity(value)
            updateSoundfieldPreview()
        }

        ambienceSlider.addOnChangeListener { _, value, fromUser ->
            ambienceValueText.text = "${(value * 100).toInt()}%"
            if (fromUser) service?.setAmbience(value)
            updateSoundfieldPreview()
        }

        bassSlider.addOnChangeListener { _, value, fromUser ->
            bassValueText.text = "${(value * 100).toInt()}%"
            if (fromUser) service?.setBassBoost(value)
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

    private fun updateSoundfieldPreview() {
        soundfieldView.setPreviewConfig(
            intensity = intensitySlider.value,
            ambience = ambienceSlider.value,
            bassBoost = bassSlider.value,
            is71 = false,
            binaural = false
        )
    }

    private fun checkNotificationListenerPermission() {
        if (!SpotifyListenerService.isListenerEnabled(requireContext())) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("通知へのアクセス")
                .setMessage("外部音楽アプリの再生情報を取得するには、通知へのアクセスを許可してください。")
                .setPositiveButton("設定を開く") { _, _ ->
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
                .setNegativeButton("キャンセル", null)
                .show()
        } else {
            Toast.makeText(requireContext(), "通知アクセスは有効です", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateSpotifyUI(track: SpotifyListenerService.TrackInfo?) {
        spotifyCard?.visibility = if (track != null) View.VISIBLE else View.GONE
        if (track != null) {
            spotifyTrackText?.text = track.title
            spotifyArtistText?.text = track.artist
        }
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
                fileNameText.text = getString(R.string.placeholder_no_file_selected)
                statusMetaText.text = getString(R.string.placeholder_select_file_hint)
                seekSection.visibility = View.GONE
                btnPlayPause.isEnabled = false
                btnPlayPause.setImageResource(R.drawable.ic_play_24)
                btnStop.isEnabled = false
                soundfieldView.setChannelLevels(FloatArray(6), active = false)
            }
            RealtimePlayerService.PlayerState.LOADED -> {
                seekSection.visibility = View.VISIBLE
                btnPlayPause.isEnabled = true
                btnPlayPause.setImageResource(R.drawable.ic_play_24)
                btnStop.isEnabled = false
                refreshStatusMetaLine("準備完了")
                soundfieldView.setChannelLevels(FloatArray(6), active = false)
            }
            RealtimePlayerService.PlayerState.PLAYING -> {
                seekSection.visibility = View.VISIBLE
                btnPlayPause.isEnabled = true
                btnPlayPause.setImageResource(R.drawable.ic_pause_24)
                btnStop.isEnabled = true
                refreshStatusMetaLine("再生中 · 5.1ch 空間化")
            }
            RealtimePlayerService.PlayerState.PAUSED -> {
                seekSection.visibility = View.VISIBLE
                btnPlayPause.isEnabled = true
                btnPlayPause.setImageResource(R.drawable.ic_play_24)
                btnStop.isEnabled = true
                refreshStatusMetaLine("一時停止")
                soundfieldView.setChannelLevels(FloatArray(6), active = false)
            }
        }
    }

    private fun refreshStatusMetaLine(prefix: String) {
        val parts = mutableListOf(prefix)
        parts.add(if (currentSpatializerActive) "Spatializer 有効" else "Spatializer 待機")
        if (currentHeadTrackingActive) {
            parts.add("Head Tracking 対応")
        }
        statusMetaText.text = parts.joinToString(" · ")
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
                            updateUI(currentPlayerState)
                        }
                    }
                }
                launch {
                    svc.headTrackingActive.collect { active ->
                        currentHeadTrackingActive = active
                        if (currentPlayerState != RealtimePlayerService.PlayerState.IDLE) {
                            updateUI(currentPlayerState)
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
