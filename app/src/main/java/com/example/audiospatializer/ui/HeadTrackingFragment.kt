package com.example.audiospatializer.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.media.Spatializer
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.audiospatializer.R
import com.example.audiospatializer.audio.SpatialAudioController
import com.example.audiospatializer.databinding.FragmentHeadTrackingBinding
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch

/**
 * Android 標準 Spatializer 状態確認画面。
 *
 * Bluetooth 権限や固定デバイス一覧を使わず、Android 13+ 標準の
 * Spatializer / AudioManager API のライブ状態を表示する。
 */
class HeadTrackingFragment : Fragment() {

    private var _binding: FragmentHeadTrackingBinding? = null
    private val binding get() = _binding!!

    private var spatialAudioController: SpatialAudioController? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHeadTrackingBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.toolbar.setNavigationOnClickListener {
            activity?.onBackPressedDispatcher?.onBackPressed()
        }

        binding.btnSystemSettings.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_SOUND_SETTINGS))
            }
        }

        val controller = SpatialAudioController(requireContext())
        spatialAudioController = controller

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.state.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: SpatialAudioController.SpatialAudioState) {
        val typeLabel = when (state.deviceType) {
            SpatialAudioController.OutputDeviceType.BLUETOOTH_LE_AUDIO -> getString(R.string.device_type_ble)
            SpatialAudioController.OutputDeviceType.BLUETOOTH_A2DP -> getString(R.string.device_type_a2dp)
            SpatialAudioController.OutputDeviceType.WIRED -> getString(R.string.device_type_wired)
            SpatialAudioController.OutputDeviceType.USB -> getString(R.string.device_type_usb)
            SpatialAudioController.OutputDeviceType.SPEAKER -> getString(R.string.device_type_speaker)
            SpatialAudioController.OutputDeviceType.OTHER -> getString(R.string.device_type_other)
        }
        binding.textOutputDevice.text = if (state.deviceName == typeLabel || state.deviceName.isBlank()) {
            typeLabel
        } else {
            "${state.deviceName} · $typeLabel"
        }

        setStateValue(
            binding.textSpatializerAvailable,
            state.isSpatializerAvailable,
            R.string.status_available,
            R.string.status_unavailable
        )
        setStateValue(
            binding.textSpatializerEnabled,
            state.isSpatializerEnabled,
            R.string.status_enabled,
            R.string.status_disabled
        )
        setStateValue(
            binding.textCanSpatialize51,
            state.canSpatialize51,
            R.string.status_supported,
            R.string.status_unsupported
        )
        setStateValue(
            binding.textCanSpatialize71,
            state.canSpatialize71,
            R.string.status_supported,
            R.string.status_unsupported
        )
        setStateValue(
            binding.textHeadTrackerAvailable,
            state.isHeadTrackerAvailable,
            R.string.status_available,
            R.string.status_unavailable
        )

        binding.textImmersiveLevel.text = when (state.immersiveAudioLevel) {
            Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_MULTICHANNEL -> getString(R.string.immersive_multichannel)
            Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE -> getString(R.string.immersive_none)
            else -> getString(R.string.immersive_other)
        }

        renderOverallSummary(state)
    }

    private fun setStateValue(
        view: TextView,
        positive: Boolean,
        positiveRes: Int,
        negativeRes: Int
    ) {
        view.setText(if (positive) positiveRes else negativeRes)
        val colorAttr = if (positive) {
            androidx.appcompat.R.attr.colorPrimary
        } else {
            com.google.android.material.R.attr.colorOnSurfaceVariant
        }
        view.setTextColor(MaterialColors.getColor(view, colorAttr))
    }

    private fun renderOverallSummary(state: SpatialAudioController.SpatialAudioState) {
        val card = binding.cardOverallStatus
        val (titleRes, hintRes, iconRes, containerAttr, onContainerAttr, badgeAttr, onBadgeAttr) = when {
            state.isSpatialAudioActive && state.isHeadTrackerAvailable -> SummaryPalette(
                R.string.overall_status_ready,
                R.string.overall_status_ready_hint,
                R.drawable.ic_spatial_tracking_24,
                com.google.android.material.R.attr.colorPrimaryContainer,
                com.google.android.material.R.attr.colorOnPrimaryContainer,
                androidx.appcompat.R.attr.colorPrimary,
                com.google.android.material.R.attr.colorOnPrimary
            )
            state.isSpatialAudioActive -> SummaryPalette(
                R.string.overall_status_spatial_only,
                R.string.overall_status_spatial_only_hint,
                R.drawable.ic_spatial_audio_24,
                com.google.android.material.R.attr.colorSecondaryContainer,
                com.google.android.material.R.attr.colorOnSecondaryContainer,
                com.google.android.material.R.attr.colorSecondary,
                com.google.android.material.R.attr.colorOnSecondary
            )
            state.isSpatializerAvailable && !state.isSpatializerEnabled -> SummaryPalette(
                R.string.overall_status_disabled,
                R.string.overall_status_disabled_hint,
                R.drawable.ic_spatial_audio_off_24,
                com.google.android.material.R.attr.colorErrorContainer,
                com.google.android.material.R.attr.colorOnErrorContainer,
                androidx.appcompat.R.attr.colorError,
                com.google.android.material.R.attr.colorOnError
            )
            else -> SummaryPalette(
                R.string.overall_status_standby,
                R.string.overall_status_standby_hint,
                R.drawable.ic_headphones_24,
                com.google.android.material.R.attr.colorSurfaceContainerLow,
                com.google.android.material.R.attr.colorOnSurface,
                com.google.android.material.R.attr.colorSurfaceVariant,
                com.google.android.material.R.attr.colorOnSurfaceVariant
            )
        }

        val containerColor = MaterialColors.getColor(card, containerAttr)
        val onContainerColor = MaterialColors.getColor(card, onContainerAttr)
        val badgeColor = MaterialColors.getColor(card, badgeAttr)
        val onBadgeColor = MaterialColors.getColor(card, onBadgeAttr)

        card.setCardBackgroundColor(containerColor)
        binding.textOverallStatus.setText(titleRes)
        binding.textOverallStatus.setTextColor(onContainerColor)
        binding.textOverallHint.setText(hintRes)
        binding.textOverallHint.setTextColor(onContainerColor)

        binding.statusIcon.setBackgroundColor(badgeColor)
        binding.statusIcon.setImageResource(iconRes)
        binding.statusIcon.imageTintList = ColorStateList.valueOf(onBadgeColor)
    }

    private data class SummaryPalette(
        val titleRes: Int,
        val hintRes: Int,
        val iconRes: Int,
        val containerAttr: Int,
        val onContainerAttr: Int,
        val badgeAttr: Int,
        val onBadgeAttr: Int
    )

    override fun onResume() {
        super.onResume()
        spatialAudioController?.refresh()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        spatialAudioController?.release()
        spatialAudioController = null
        _binding = null
    }
}
