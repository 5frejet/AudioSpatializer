package com.example.audiospatializer

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewpager2.widget.ViewPager2
import com.example.audiospatializer.audio.SpatialAudioController
import com.example.audiospatializer.ui.ExpressiveMotion
import com.example.audiospatializer.ui.HeadTrackingActivity
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * メインアクティビティ (Material 3 Expressive)
 *
 * Edge-to-Edge レイアウト、Dynamic Color 対応デバイスステータスカード、
 * ピル型エクスプレッシブタブスイッチャーを管理する。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var appBar: AppBarLayout
    private lateinit var deviceCard: MaterialCardView
    private lateinit var deviceIconBg: ImageView
    private lateinit var deviceIcon: ImageView
    private lateinit var deviceName: TextView
    private lateinit var deviceMetaLine: TextView
    private lateinit var btnDeviceAction: MaterialButton

    private lateinit var spatialController: SpatialAudioController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        appBar = findViewById(R.id.appBar)
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)

        // Edge-to-Edge インセット適用（ステータスバー分のトップパディング）
        ViewCompat.setOnApplyWindowInsetsListener(appBar) { view, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            view.updatePadding(top = top)
            insets
        }

        deviceCard = findViewById(R.id.deviceCard)
        deviceIconBg = findViewById(R.id.deviceIconBg)
        deviceIcon = findViewById(R.id.deviceIcon)
        deviceName = findViewById(R.id.deviceName)
        deviceMetaLine = findViewById(R.id.deviceMetaLine)
        btnDeviceAction = findViewById(R.id.btnDeviceAction)

        ExpressiveMotion.attachPressSpring(deviceCard, 0.97f)
        ExpressiveMotion.attachPressSpring(btnDeviceAction, 0.93f)

        deviceCard.setOnClickListener {
            startActivity(Intent(this, HeadTrackingActivity::class.java))
        }

        spatialController = SpatialAudioController(this)

        val viewPager = findViewById<ViewPager2>(R.id.viewPager)
        viewPager.adapter = MainPagerAdapter(this)
        viewPager.offscreenPageLimit = 2

        val tabLayout = findViewById<TabLayout>(R.id.tabLayout)
        val tabIcons = intArrayOf(
            R.drawable.ic_transform_24,
            R.drawable.ic_music_note_24,
            R.drawable.ic_spatial_audio_24
        )
        TabLayoutMediator(tabLayout, viewPager) { tab, position ->
            tab.text = when (position) {
                0 -> getString(R.string.tab_convert)
                1 -> getString(R.string.tab_musics)
                else -> getString(R.string.tab_realtime)
            }
            tab.setIcon(tabIcons[position])
        }.attach()

        // 選択・非選択タブのアイコンティントをMaterial 3 Expressiveトークンに同期
        val selectedColor = MaterialColors.getColor(tabLayout, com.google.android.material.R.attr.colorOnPrimaryContainer)
        val unselectedColor = MaterialColors.getColor(tabLayout, com.google.android.material.R.attr.colorOnSurfaceVariant)
        tabLayout.tabIconTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
            intArrayOf(selectedColor, unselectedColor)
        )

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                spatialController.headphoneInfo
                    .combine(spatialController.speakerSpatialInfo) { headphone, speaker ->
                        Pair(headphone, speaker)
                    }
                    .collect { (headphone, speaker) ->
                        updateDeviceCard(headphone, speaker)
                    }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        spatialController.refreshState()
        spatialController.refreshHeadphoneInfo()
        spatialController.refreshSpeakerInfo()
    }

    override fun onDestroy() {
        super.onDestroy()
        spatialController.release()
    }

    private fun updateDeviceCard(
        headphone: SpatialAudioController.HeadphoneInfo,
        speaker: SpatialAudioController.SpeakerSpatialInfo
    ) {
        when {
            headphone.isConnected -> showHeadphoneConnectedState(headphone)
            speaker.supportsSpatialAudio -> showTransauralSupportedState()
            else -> showNoDeviceState()
        }
    }

    private fun applyIconTonalColors(bgAttr: Int, fgAttr: Int) {
        val bg = MaterialColors.getColor(deviceIconBg, bgAttr)
        val fg = MaterialColors.getColor(deviceIcon, fgAttr)
        deviceIconBg.imageTintList = ColorStateList.valueOf(bg)
        deviceIcon.imageTintList = ColorStateList.valueOf(fg)
    }

    private fun showHeadphoneConnectedState(headphone: SpatialAudioController.HeadphoneInfo) {
        deviceIcon.setImageResource(R.drawable.ic_headphones_24)
        applyIconTonalColors(
            com.google.android.material.R.attr.colorPrimaryContainer,
            com.google.android.material.R.attr.colorOnPrimaryContainer
        )

        deviceName.text = headphone.deviceName ?: getString(R.string.headphone_unknown_device)

        val spatialLabel = if (headphone.supportsSpatialAudio) {
            getString(R.string.spatial_audio_supported)
        } else {
            getString(R.string.spatial_audio_not_supported)
        }
        val trackingLabel = if (headphone.supportsHeadTracking) {
            getString(R.string.head_tracking_supported)
        } else {
            getString(R.string.head_tracking_not_supported)
        }
        deviceMetaLine.text = "$spatialLabel · $trackingLabel"

        btnDeviceAction.text = getString(R.string.btn_settings)
        btnDeviceAction.setOnClickListener {
            openSpatializerSettings()
        }
    }

    private fun showTransauralSupportedState() {
        deviceIcon.setImageResource(R.drawable.ic_speaker_24)
        applyIconTonalColors(
            com.google.android.material.R.attr.colorTertiaryContainer,
            com.google.android.material.R.attr.colorOnTertiaryContainer
        )

        deviceName.text = "${Build.MANUFACTURER} ${Build.MODEL}"
        deviceMetaLine.text = getString(R.string.speaker_spatial_audio_supported)

        btnDeviceAction.text = getString(R.string.btn_settings)
        btnDeviceAction.setOnClickListener {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
    }

    private fun showNoDeviceState() {
        deviceIcon.setImageResource(R.drawable.ic_headphones_off_24)
        applyIconTonalColors(
            com.google.android.material.R.attr.colorErrorContainer,
            com.google.android.material.R.attr.colorOnErrorContainer
        )

        deviceName.text = getString(R.string.no_headphone_connected)
        deviceMetaLine.text = getString(R.string.badge_transaural_not_supported)

        btnDeviceAction.text = getString(R.string.btn_connect)
        btnDeviceAction.setOnClickListener {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
    }

    private fun openSpatializerSettings() {
        try {
            startActivity(Intent(Settings.ACTION_SOUND_SETTINGS))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }
}
