package com.example.audiospatializer.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.Spatializer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.audiospatializer.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor

/**
 * Android 13+ (API 33+) 標準の Spatializer / AudioManager API のみを用いた
 * 空間オーディオ状態コントローラー。
 *
 * 固定ホワイトリストや非公開APIに依存せず、OS標準のルーティング情報と
 * Spatializer.canBeSpatialized / isAvailable / isEnabled / isHeadTrackerAvailable
 * をリアルタイム監視する。
 */
class SpatialAudioController(private val context: Context) {

    enum class OutputDeviceType {
        BLUETOOTH_LE_AUDIO,
        BLUETOOTH_A2DP,
        WIRED,
        USB,
        SPEAKER,
        OTHER
    }

    data class SpatialAudioState(
        val deviceName: String = "",
        val deviceType: OutputDeviceType = OutputDeviceType.SPEAKER,
        val isHeadphoneConnected: Boolean = false,
        val isSpatializerAvailable: Boolean = false,
        val isSpatializerEnabled: Boolean = false,
        val canSpatialize51: Boolean = false,
        val canSpatialize71: Boolean = false,
        val isHeadTrackerAvailable: Boolean = false,
        val immersiveAudioLevel: Int = Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE
    ) {
        /** Android標準Spatializerの4条件を満たし5.1ch空間化がアクティブに機能する状態 */
        val isSpatialAudioActive: Boolean
            get() = immersiveAudioLevel != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE &&
                isSpatializerAvailable &&
                isSpatializerEnabled &&
                canSpatialize51
    }

    companion object {
        private const val TAG = "SpatialAudioController"

        fun createMediaAudioAttributes(): AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_AUTO)
            .build()

        fun create51AudioFormat(sampleRate: Int = 48000): AudioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
            .build()

        fun create71AudioFormat(sampleRate: Int = 48000): AudioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
            .build()
    }

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val spatializer: Spatializer = audioManager.spatializer
    private val mainExecutor: Executor = context.mainExecutor
    private val mainHandler = Handler(Looper.getMainLooper())

    private val mediaAttributes = createMediaAudioAttributes()
    private val format51 = create51AudioFormat()
    private val format71 = create71AudioFormat()

    private val _state = MutableStateFlow(SpatialAudioState())
    val state: StateFlow<SpatialAudioState> = _state.asStateFlow()

    private val headTrackerListener = Spatializer.OnHeadTrackerAvailableListener { _, _ ->
        refresh()
    }

    private val spatializerStateListener = object : Spatializer.OnSpatializerStateChangedListener {
        override fun onSpatializerEnabledChanged(spat: Spatializer, enabled: Boolean) {
            refresh()
        }

        override fun onSpatializerAvailableChanged(spat: Spatializer, available: Boolean) {
            refresh()
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refresh()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refresh()
        }
    }

    init {
        try {
            spatializer.addOnHeadTrackerAvailableListener(mainExecutor, headTrackerListener)
            spatializer.addOnSpatializerStateChangedListener(mainExecutor, spatializerStateListener)
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register spatializer/audio listeners", e)
        }
        refresh()
    }

    fun refresh() {
        val activeDevice = resolveActiveMediaOutputDevice()
        val deviceType = classifyDeviceType(activeDevice)
        val isHeadphone = deviceType in setOf(
            OutputDeviceType.BLUETOOTH_LE_AUDIO,
            OutputDeviceType.BLUETOOTH_A2DP,
            OutputDeviceType.WIRED,
            OutputDeviceType.USB
        )

        val deviceName = resolveDeviceName(activeDevice, deviceType)

        val level = runCatching { spatializer.immersiveAudioLevel }
            .getOrDefault(Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE)
        val available = runCatching { spatializer.isAvailable }.getOrDefault(false)
        val enabled = runCatching { spatializer.isEnabled }.getOrDefault(false)
        val headTrackerAvailable = runCatching { spatializer.isHeadTrackerAvailable }.getOrDefault(false)
        val can51 = runCatching { spatializer.canBeSpatialized(mediaAttributes, format51) }.getOrDefault(false)
        val can71 = runCatching { spatializer.canBeSpatialized(mediaAttributes, format71) }.getOrDefault(false)

        _state.value = SpatialAudioState(
            deviceName = deviceName,
            deviceType = deviceType,
            isHeadphoneConnected = isHeadphone,
            isSpatializerAvailable = available,
            isSpatializerEnabled = enabled,
            canSpatialize51 = can51,
            canSpatialize71 = can71,
            isHeadTrackerAvailable = headTrackerAvailable,
            immersiveAudioLevel = level
        )
    }

    private fun resolveActiveMediaOutputDevice(): AudioDeviceInfo? {
        // Android 13+ 標準 API: メディア再生に実際にルーティングされる出力デバイスを取得
        val routed = runCatching {
            audioManager.getAudioDevicesForAttributes(mediaAttributes)
        }.getOrNull()

        if (!routed.isNullOrEmpty()) {
            return routed.firstOrNull { it.isSink } ?: routed.first()
        }

        // フォールバック: 出力デバイス一覧から優先順位で選択
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isSink }
        return outputs.maxByOrNull { devicePriority(it.type) }
    }

    private fun devicePriority(type: Int): Int = when (type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> 5
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> 4
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> 3
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> 2
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 1
        else -> 0
    }

    private fun classifyDeviceType(device: AudioDeviceInfo?): OutputDeviceType = when (device?.type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> OutputDeviceType.BLUETOOTH_LE_AUDIO
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> OutputDeviceType.BLUETOOTH_A2DP
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> OutputDeviceType.WIRED
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> OutputDeviceType.USB
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, null -> OutputDeviceType.SPEAKER
        else -> OutputDeviceType.OTHER
    }

    private fun resolveDeviceName(device: AudioDeviceInfo?, type: OutputDeviceType): String {
        val rawName = device?.productName?.toString()?.trim().orEmpty()
        return when {
            type == OutputDeviceType.SPEAKER -> context.getString(R.string.speaker_device_name)
            rawName.isNotEmpty() && !rawName.equals(Build.MODEL, ignoreCase = true) -> rawName
            type == OutputDeviceType.WIRED -> context.getString(R.string.device_type_wired)
            type == OutputDeviceType.USB -> context.getString(R.string.device_type_usb)
            rawName.isNotEmpty() -> rawName
            else -> context.getString(R.string.headphone_unknown_device)
        }
    }

    fun release() {
        runCatching { spatializer.removeOnHeadTrackerAvailableListener(headTrackerListener) }
        runCatching { spatializer.removeOnSpatializerStateChangedListener(spatializerStateListener) }
        runCatching { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) }
    }
}
