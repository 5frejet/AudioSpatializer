package com.example.audiospatializer.ui

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.example.audiospatializer.R
import com.example.audiospatializer.audio.HeadTrackingDeviceManager
import com.example.audiospatializer.databinding.FragmentHeadTrackingBinding
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch

/**
 * ヘッドトラッキング・デバイス情報画面（Material 3 Expressive）
 *
 * - 対応デバイスの接続状態表示
 * - システムSpatializer状態表示（Dynamic Color & Dark Mode完全対応）
 */
class HeadTrackingFragment : Fragment() {

    private var _binding: FragmentHeadTrackingBinding? = null
    private val binding get() = _binding!!

    private lateinit var deviceManager: HeadTrackingDeviceManager
    private var listenersRegistered = false

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            deviceManager.refreshStatus()
        } else {
            Toast.makeText(
                requireContext(),
                getString(R.string.head_tracking_permission_denied),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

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

        deviceManager = HeadTrackingDeviceManager(requireContext())

        setupToolbar()
        setupUI()
        checkPermissionsAndRefresh()
        observeStatus()
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            activity?.onBackPressedDispatcher?.onBackPressed()
        }
    }

    private fun setupUI() {
        ExpressiveMotion.attachPressSpring(binding.buttonRefresh, 0.96f)
        binding.buttonRefresh.setOnClickListener {
            ExpressiveMotion.springPop(binding.statusEmblemBg, 0.86f)
            checkPermissionsAndRefresh()
        }

        // API情報表示
        binding.textApiLevel.text =
            "Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})"

        // API 33+ 前提なので常に対応
        binding.textSpatializerSupport.text = getString(R.string.status_supported)
        binding.textHeadTrackerSupport.text = getString(R.string.status_supported)
    }

    private fun checkPermissionsAndRefresh() {
        when {
            ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED -> {
                deviceManager.refreshStatus()
            }
            else -> {
                bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
    }

    private fun observeStatus() {
        viewLifecycleOwner.lifecycleScope.launch {
            deviceManager.statusFlow.collect { status ->
                updateStatusUI(status)
            }
        }

        try {
            deviceManager.registerSpatializerListeners(
                ContextCompat.getMainExecutor(requireContext())
            )
            listenersRegistered = true
        } catch (_: Exception) {
            listenersRegistered = false
        }
    }

    private fun updateStatusUI(status: HeadTrackingDeviceManager.HeadTrackingStatus) {
        // 接続デバイス情報
        if (status.isDeviceConnected) {
            binding.cardConnectedDevice.visibility = View.VISIBLE
            binding.cardNoDevice.visibility = View.GONE
            binding.textDeviceName.text =
                status.connectedDeviceName ?: getString(R.string.headphone_unknown_device)

            val spatialLabel = getString(R.string.spatial_audio_supported)
            val trackingLabel = if (status.isHeadTrackingSupported) {
                getString(R.string.head_tracking_supported)
            } else {
                getString(R.string.head_tracking_not_supported)
            }
            binding.textDeviceCapabilities.text = "$spatialLabel · $trackingLabel"
        } else {
            binding.cardConnectedDevice.visibility = View.GONE
            binding.cardNoDevice.visibility = View.VISIBLE
        }

        // スピーカー空間オーディオ対応
        binding.cardSpeakerSpatial.visibility =
            if (status.speakerSpatialAudioSupported) View.VISIBLE else View.GONE

        // Spatializer状態
        binding.textSpatializerAvailable.text = if (status.isSpatializerAvailable) {
            getString(R.string.spatializer_available)
        } else {
            getString(R.string.spatializer_unavailable)
        }
        updateStatusIcon(binding.statusSpatializerAvailable, status.isSpatializerAvailable)

        binding.textSpatializerEnabled.text = if (status.isSpatializerEnabled) {
            getString(R.string.spatializer_enabled)
        } else {
            getString(R.string.spatializer_disabled)
        }
        updateStatusIcon(binding.statusSpatializerEnabled, status.isSpatializerEnabled)

        binding.textHeadTrackerAvailable.text = if (status.isHeadTrackerAvailable) {
            getString(R.string.head_tracker_available)
        } else {
            getString(R.string.head_tracker_unavailable)
        }
        updateStatusIcon(binding.statusHeadTrackerAvailable, status.isHeadTrackerAvailable)

        // イマーシブレベル
        val levelText = when (status.immersiveAudioLevel) {
            1 -> getString(R.string.immersive_multichannel)
            0 -> getString(R.string.immersive_none)
            -1 -> getString(R.string.immersive_other)
            else -> getString(R.string.immersive_unknown)
        }
        binding.textImmersiveLevel.text = levelText

        // 総合ステータス
        updateOverallStatus(status)
    }

    private fun updateStatusIcon(iconView: ImageView, isPositive: Boolean) {
        val colorAttr = if (isPositive) {
            androidx.appcompat.R.attr.colorPrimary
        } else {
            androidx.appcompat.R.attr.colorError
        }
        iconView.setImageResource(
            if (isPositive) R.drawable.ic_check_circle_24 else R.drawable.ic_error_24
        )
        iconView.imageTintList = ColorStateList.valueOf(MaterialColors.getColor(iconView, colorAttr))
    }

    private fun updateOverallStatus(status: HeadTrackingDeviceManager.HeadTrackingStatus) {
        val card = binding.cardOverallStatus
        val (titleRes, hintRes, iconRes, containerAttr, onContainerAttr, emblemAttr, onEmblemAttr) =
            when {
                status.isHeadTrackerAvailable -> StatusPalette(
                    R.string.overall_status_ready,
                    R.string.overall_status_ready_hint,
                    R.drawable.ic_spatial_tracking_24,
                    com.google.android.material.R.attr.colorPrimaryContainer,
                    com.google.android.material.R.attr.colorOnPrimaryContainer,
                    androidx.appcompat.R.attr.colorPrimary,
                    com.google.android.material.R.attr.colorOnPrimary
                )
                status.isSpatializerEnabled && status.isSpatializerAvailable -> StatusPalette(
                    R.string.overall_status_spatial_only,
                    R.string.overall_status_spatial_only_hint,
                    R.drawable.ic_spatial_audio_24,
                    com.google.android.material.R.attr.colorSecondaryContainer,
                    com.google.android.material.R.attr.colorOnSecondaryContainer,
                    com.google.android.material.R.attr.colorSecondary,
                    com.google.android.material.R.attr.colorOnSecondary
                )
                status.isDeviceConnected && !status.isSpatializerEnabled -> StatusPalette(
                    R.string.overall_status_disabled,
                    R.string.overall_status_disabled_hint,
                    R.drawable.ic_spatial_audio_off_24,
                    com.google.android.material.R.attr.colorErrorContainer,
                    com.google.android.material.R.attr.colorOnErrorContainer,
                    androidx.appcompat.R.attr.colorError,
                    com.google.android.material.R.attr.colorOnError
                )
                else -> StatusPalette(
                    R.string.overall_status_no_device,
                    R.string.overall_status_no_device_hint,
                    R.drawable.ic_headphones_off_24,
                    com.google.android.material.R.attr.colorSurfaceContainerHigh,
                    com.google.android.material.R.attr.colorOnSurface,
                    com.google.android.material.R.attr.colorSurfaceVariant,
                    com.google.android.material.R.attr.colorOnSurfaceVariant
                )
            }

        val containerColor = MaterialColors.getColor(card, containerAttr)
        val onContainerColor = MaterialColors.getColor(card, onContainerAttr)
        val emblemColor = MaterialColors.getColor(card, emblemAttr)
        val onEmblemColor = MaterialColors.getColor(card, onEmblemAttr)

        card.setCardBackgroundColor(containerColor)
        binding.textOverallStatus.setText(titleRes)
        binding.textOverallStatus.setTextColor(onContainerColor)
        binding.textOverallHint.setText(hintRes)
        binding.textOverallHint.setTextColor(onContainerColor)

        binding.statusEmblemBg.imageTintList = ColorStateList.valueOf(emblemColor)
        binding.statusIcon.setImageResource(iconRes)
        binding.statusIcon.imageTintList = ColorStateList.valueOf(onEmblemColor)
    }

    private data class StatusPalette(
        val titleRes: Int,
        val hintRes: Int,
        val iconRes: Int,
        val containerAttr: Int,
        val onContainerAttr: Int,
        val emblemAttr: Int,
        val onEmblemAttr: Int
    )

    override fun onResume() {
        super.onResume()
        deviceManager.refreshStatus()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        if (listenersRegistered) {
            deviceManager.unregisterSpatializerListeners()
            listenersRegistered = false
        }
        _binding = null
    }
}
