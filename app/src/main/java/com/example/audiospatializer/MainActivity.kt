package com.example.audiospatializer

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.provider.Settings
import android.view.View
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
import com.example.audiospatializer.ui.HeadTrackingActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var topChrome: View
    private lateinit var deviceStatusRow: View
    private lateinit var deviceIcon: ImageView
    private lateinit var deviceName: TextView
    private lateinit var deviceMetaLine: TextView
    private lateinit var btnSystemSettings: MaterialButton

    private lateinit var spatialController: SpatialAudioController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        topChrome = findViewById(R.id.topChrome)
        deviceStatusRow = findViewById(R.id.deviceStatusRow)
        deviceIcon = findViewById(R.id.deviceIcon)
        deviceName = findViewById(R.id.deviceName)
        deviceMetaLine = findViewById(R.id.deviceMetaLine)
        btnSystemSettings = findViewById(R.id.btnSystemSettings)

        ViewCompat.setOnApplyWindowInsetsListener(topChrome) { view, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            view.updatePadding(top = top)
            insets
        }

        deviceStatusRow.setOnClickListener {
            startActivity(Intent(this, HeadTrackingActivity::class.java))
        }
        btnSystemSettings.setOnClickListener {
            openSpatialAudioSettings()
        }

        spatialController = SpatialAudioController(this)

        val viewPager = findViewById<ViewPager2>(R.id.viewPager)
        viewPager.adapter = MainPagerAdapter(this)
        viewPager.offscreenPageLimit = 2

        val tabLayout = findViewById<TabLayout>(R.id.tabLayout)
        TabLayoutMediator(tabLayout, viewPager) { tab, position ->
            tab.text = when (position) {
                0 -> getString(R.string.tab_realtime)
                1 -> getString(R.string.tab_musics)
                else -> getString(R.string.tab_convert)
            }
        }.attach()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                spatialController.state.collect { state ->
                    renderSpatialStatus(state)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        spatialController.refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        spatialController.release()
    }

    private fun renderSpatialStatus(state: SpatialAudioController.SpatialAudioState) {
        deviceName.text = state.deviceName.ifBlank { getString(R.string.speaker_device_name) }

        val iconRes = when {
            state.isHeadphoneConnected -> R.drawable.ic_headphones_24
            state.deviceType == SpatialAudioController.OutputDeviceType.SPEAKER -> R.drawable.ic_speaker_24
            else -> R.drawable.ic_headphones_off_24
        }
        deviceIcon.setImageResource(iconRes)

        val (statusText, tintAttr) = when {
            state.isSpatialAudioActive && state.isHeadTrackerAvailable ->
                getString(R.string.status_spatial_with_ht) to androidx.appcompat.R.attr.colorPrimary
            state.isSpatialAudioActive ->
                getString(R.string.status_spatial_active) to androidx.appcompat.R.attr.colorPrimary
            state.isSpatializerAvailable && !state.isSpatializerEnabled ->
                getString(R.string.status_spatial_disabled) to androidx.appcompat.R.attr.colorError
            else ->
                getString(R.string.status_spatial_standby) to com.google.android.material.R.attr.colorOnSurfaceVariant
        }

        deviceMetaLine.text = statusText
        val tintColor = MaterialColors.getColor(deviceIcon, tintAttr)
        deviceIcon.imageTintList = ColorStateList.valueOf(tintColor)
        deviceMetaLine.setTextColor(tintColor)
    }

    private fun openSpatialAudioSettings() {
        try {
            startActivity(Intent(Settings.ACTION_SOUND_SETTINGS))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }
}
