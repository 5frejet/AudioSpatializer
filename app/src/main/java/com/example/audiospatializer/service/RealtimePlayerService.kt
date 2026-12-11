package com.example.audiospatializer.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.Spatializer
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.provider.OpenableColumns
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.example.audiospatializer.MainActivity
import com.example.audiospatializer.R
import com.example.audiospatializer.audio.SpatialAudioController
import com.example.audiospatializer.audio.SpatialUpmixEngine
import com.example.audiospatializer.audio.UpmixProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/**
 * Android 標準の Spatializer / AudioFocus / AudioTrack(5.1ch) を使った
 * リアルタイム空間オーディオ再生サービス。
 *
 * ステレオ / バイノーラル音源をリアルタイムに 5.1ch PCM へ展開し、
 * SPATIALIZATION_BEHAVIOR_AUTO 付きの AudioTrack で OS 標準 Spatializer へ渡す。
 */
class RealtimePlayerService : Service() {

    companion object {
        private const val TAG = "RealtimePlayerService"
        private const val NOTIFICATION_ID = 3001
        private const val CHANNEL_ID = "realtime_player_channel"

        private const val ACTION_PLAY = "com.example.audiospatializer.ACTION_PLAY"
        private const val ACTION_PAUSE = "com.example.audiospatializer.ACTION_PAUSE"
        private const val ACTION_STOP = "com.example.audiospatializer.ACTION_STOP"

        private val _playerState = MutableStateFlow(PlayerState.IDLE)
        val playerState: StateFlow<PlayerState> = _playerState.asStateFlow()

        private val _errorMessage = MutableStateFlow<String?>(null)
        val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()
    }

    enum class PlayerState { IDLE, LOADED, PLAYING, PAUSED }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var mediaExtractor: MediaExtractor? = null
    private var mediaCodec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var playbackJob: Job? = null
    private var isCodecStarted = false

    private val upmixProcessor = UpmixProcessor()
    private lateinit var audioManager: AudioManager
    private lateinit var spatializer: Spatializer
    private var notificationManager: NotificationManager? = null
    private var mediaSession: MediaSessionCompat? = null

    private val mediaAttributes = SpatialAudioController.createMediaAudioAttributes()
    private var audioFocusRequest: AudioFocusRequest? = null
    private var isNoisyReceiverRegistered = false

    private var currentUri: Uri? = null
    private var sampleRate = 48000
    private var inputChannelCount = 2
    private var durationMs: Long = 0
    private var currentPositionMs: Long = 0
    private val pendingSeekUs = AtomicLong(-1L)

    private val _currentFileName = MutableStateFlow<String?>(null)
    val currentFileName: StateFlow<String?> = _currentFileName.asStateFlow()

    private val _spatializerActive = MutableStateFlow(false)
    val spatializerActive: StateFlow<Boolean> = _spatializerActive.asStateFlow()

    private val _headTrackingActive = MutableStateFlow(false)
    val headTrackingActive: StateFlow<Boolean> = _headTrackingActive.asStateFlow()

    private val _spatialProfile = MutableStateFlow(SpatialUpmixEngine.Profile.IMMERSIVE)
    val spatialProfile: StateFlow<SpatialUpmixEngine.Profile> = _spatialProfile.asStateFlow()

    private val _intensity = MutableStateFlow(0.75f)
    val intensity: StateFlow<Float> = _intensity.asStateFlow()

    private val _ambience = MutableStateFlow(SpatialUpmixEngine.Profile.IMMERSIVE.defaultAmbience)
    val ambience: StateFlow<Float> = _ambience.asStateFlow()

    private val _bassBoost = MutableStateFlow(0.50f)
    val bassBoost: StateFlow<Float> = _bassBoost.asStateFlow()

    private val _channelLevels = MutableStateFlow(FloatArray(6))
    val channelLevels: StateFlow<FloatArray> = _channelLevels.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMsFlow = MutableStateFlow(0L)
    val durationMsFlow: StateFlow<Long> = _durationMsFlow.asStateFlow()

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pause()
            }
        }
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> audioTrack?.setVolume(0.25f)
            AudioManager.AUDIOFOCUS_GAIN -> audioTrack?.setVolume(1.0f)
        }
    }

    private val spatializerStateListener = object : Spatializer.OnSpatializerStateChangedListener {
        override fun onSpatializerEnabledChanged(spat: Spatializer, enabled: Boolean) = checkSpatializerState()
        override fun onSpatializerAvailableChanged(spat: Spatializer, available: Boolean) = checkSpatializerState()
    }

    private val headTrackerListener = Spatializer.OnHeadTrackerAvailableListener { _, _ ->
        checkSpatializerState()
    }

    inner class LocalBinder : Binder() {
        fun getService(): RealtimePlayerService = this@RealtimePlayerService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        spatializer = audioManager.spatializer
        notificationManager = getSystemService(NotificationManager::class.java)

        audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(mediaAttributes)
            .setOnAudioFocusChangeListener(audioFocusChangeListener)
            .build()

        runCatching {
            spatializer.addOnSpatializerStateChangedListener(mainExecutor, spatializerStateListener)
            spatializer.addOnHeadTrackerAvailableListener(mainExecutor, headTrackerListener)
        }

        createNotificationChannel()
        setupMediaSession()
        checkSpatializerState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> play()
            ACTION_PAUSE -> pause()
            ACTION_STOP -> {
                stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stop()
        runCatching { spatializer.removeOnSpatializerStateChangedListener(spatializerStateListener) }
        runCatching { spatializer.removeOnHeadTrackerAvailableListener(headTrackerListener) }
        mediaSession?.release()
        mediaSession = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.realtime_spatial_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.realtime_spatial_channel_desc)
            setShowBadge(false)
        }
        notificationManager?.createNotificationChannel(channel)
    }

    private fun setupMediaSession() {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaSession = MediaSessionCompat(this, "RealtimePlayer").apply {
            setSessionActivity(pendingIntent)
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onStop() = stop()
                override fun onSeekTo(pos: Long) = seekTo(pos)
            })
            isActive = true
        }
    }

    private fun updateNotification() {
        val isPlaying = _playerState.value == PlayerState.PLAYING
        val playPauseAction = if (isPlaying) {
            NotificationCompat.Action(
                R.drawable.ic_pause_24,
                getString(R.string.player_pause),
                PendingIntent.getService(
                    this, 0,
                    Intent(this, RealtimePlayerService::class.java).apply { action = ACTION_PAUSE },
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
        } else {
            NotificationCompat.Action(
                R.drawable.ic_play_24,
                getString(R.string.player_play),
                PendingIntent.getService(
                    this, 0,
                    Intent(this, RealtimePlayerService::class.java).apply { action = ACTION_PLAY },
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
        }

        val stopAction = NotificationCompat.Action(
            R.drawable.ic_stop_24,
            getString(R.string.realtime_stop),
            PendingIntent.getService(
                this, 0,
                Intent(this, RealtimePlayerService::class.java).apply { action = ACTION_STOP },
                PendingIntent.FLAG_IMMUTABLE
            )
        )

        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val albumArt = currentUri?.let { uri ->
            runCatching {
                MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(this, uri)
                    retriever.embeddedPicture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                }
            }.getOrNull()
        }

        val modeLabel = if (_spatialProfile.value == SpatialUpmixEngine.Profile.BINAURAL_ENHANCED) {
            getString(R.string.notification_binaural_spatial)
        } else {
            getString(R.string.notification_51_spatial)
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_spatial_audio_24)
            .setContentTitle(_currentFileName.value ?: "Unknown")
            .setContentText(modeLabel)
            .setLargeIcon(albumArt)
            .setContentIntent(contentIntent)
            .addAction(playPauseAction)
            .addAction(stopAction)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1)
            )
            .setOngoing(isPlaying)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (isPlaying) {
            startForeground(NOTIFICATION_ID, notification)
        } else {
            notificationManager?.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun updateMediaSessionState() {
        val state = when (_playerState.value) {
            PlayerState.PLAYING -> PlaybackStateCompat.STATE_PLAYING
            PlayerState.PAUSED -> PlaybackStateCompat.STATE_PAUSED
            PlayerState.LOADED -> PlaybackStateCompat.STATE_STOPPED
            else -> PlaybackStateCompat.STATE_NONE
        }

        val playbackState = PlaybackStateCompat.Builder()
            .setState(state, currentPositionMs, 1f)
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_STOP or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_SEEK_TO
            )
            .build()

        mediaSession?.setPlaybackState(playbackState)
    }

    private fun updateMediaSessionMetadata() {
        val metadata = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, _currentFileName.value ?: "Unknown")
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "Spatial Audio")
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
            .build()
        mediaSession?.setMetadata(metadata)
    }

    fun loadFile(uri: Uri) {
        stop()

        try {
            currentUri = uri
            _currentFileName.value = getFileName(uri)

            durationMs = runCatching {
                MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(this, uri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                }
            }.getOrDefault(0L)

            mediaExtractor = MediaExtractor().apply {
                setDataSource(this@RealtimePlayerService, uri, null)
            }

            val trackIndex = findAudioTrack(mediaExtractor!!)
            if (trackIndex < 0) throw IllegalStateException("オーディオトラックが見つかりません")

            mediaExtractor?.selectTrack(trackIndex)
            val format = mediaExtractor?.getTrackFormat(trackIndex)
                ?: throw IllegalStateException("フォーマット取得失敗")

            sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            inputChannelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (durationMs <= 0L && format.containsKey(MediaFormat.KEY_DURATION)) {
                durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
            }
            _durationMsFlow.value = durationMs
            _positionMs.value = 0L
            currentPositionMs = 0L

            val mime = format.getString(MediaFormat.KEY_MIME) ?: "audio/mpeg"
            format.setInteger(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT, 99)

            upmixProcessor.setSampleRate(sampleRate)
            upmixProcessor.setProfile(_spatialProfile.value, syncAmbience = false)
            upmixProcessor.setIntensity(_intensity.value)
            upmixProcessor.setAmbience(_ambience.value)
            upmixProcessor.setBassBoost(_bassBoost.value)

            mediaCodec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
            }

            setupAudioTrack()

            _playerState.value = PlayerState.LOADED
            _errorMessage.value = null
            updateMediaSessionMetadata()
            updateMediaSessionState()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load file", e)
            _errorMessage.value = "読み込み失敗: ${e.message}"
            _playerState.value = PlayerState.IDLE
        }
    }

    private fun setupAudioTrack() {
        val format = SpatialAudioController.create51AudioFormat(sampleRate)
        val bufferSize = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_5POINT1,
            AudioFormat.ENCODING_PCM_16BIT
        ) * 4

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(mediaAttributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        checkSpatializerState()
    }

    fun togglePlayPause() {
        when (_playerState.value) {
            PlayerState.LOADED, PlayerState.PAUSED -> play()
            PlayerState.PLAYING -> pause()
            else -> Unit
        }
    }

    fun play() {
        if (_playerState.value != PlayerState.LOADED && _playerState.value != PlayerState.PAUSED) return

        val focusResult = audioFocusRequest?.let { audioManager.requestAudioFocus(it) }
            ?: AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return

        try {
            if (!isNoisyReceiverRegistered) {
                registerReceiver(
                    becomingNoisyReceiver,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    Context.RECEIVER_NOT_EXPORTED
                )
                isNoisyReceiverRegistered = true
            }

            if (!isCodecStarted) {
                mediaCodec?.start()
                isCodecStarted = true
            }

            audioTrack?.setVolume(1.0f)
            audioTrack?.play()
            _playerState.value = PlayerState.PLAYING
            startPlaybackLoop()

            updateMediaSessionState()
            updateNotification()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start playback", e)
            _errorMessage.value = "再生失敗: ${e.message}"
        }
    }

    fun pause() {
        if (_playerState.value != PlayerState.PLAYING) return

        playbackJob?.cancel()
        playbackJob = null
        audioTrack?.pause()
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        unregisterNoisyReceiver()

        _playerState.value = PlayerState.PAUSED
        _channelLevels.value = FloatArray(6)

        updateMediaSessionState()
        updateNotification()
    }

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceIn(0L, durationMs.coerceAtLeast(0L))
        currentPositionMs = clamped
        _positionMs.value = clamped
        pendingSeekUs.set(clamped * 1000L)
        if (_playerState.value == PlayerState.LOADED || _playerState.value == PlayerState.PAUSED) {
            runCatching {
                mediaExtractor?.seekTo(clamped * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                if (isCodecStarted) mediaCodec?.flush()
                audioTrack?.flush()
                upmixProcessor.reset()
                pendingSeekUs.set(-1L)
            }
        }
        updateMediaSessionState()
    }

    fun stop() {
        playbackJob?.cancel()
        playbackJob = null
        pendingSeekUs.set(-1L)
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        unregisterNoisyReceiver()

        runCatching {
            audioTrack?.stop()
            audioTrack?.release()
        }
        audioTrack = null

        runCatching {
            mediaCodec?.stop()
            mediaCodec?.release()
        }
        mediaCodec = null
        isCodecStarted = false

        runCatching { mediaExtractor?.release() }
        mediaExtractor = null

        upmixProcessor.reset()
        _playerState.value = PlayerState.IDLE
        _channelLevels.value = FloatArray(6)
        currentPositionMs = 0L
        _positionMs.value = 0L
        _durationMsFlow.value = 0L

        stopForeground(STOP_FOREGROUND_REMOVE)
        updateMediaSessionState()
    }

    private fun unregisterNoisyReceiver() {
        if (isNoisyReceiverRegistered) {
            runCatching { unregisterReceiver(becomingNoisyReceiver) }
            isNoisyReceiverRegistered = false
        }
    }

    fun setSpatialProfile(profile: SpatialUpmixEngine.Profile) {
        _spatialProfile.value = profile
        _ambience.value = profile.defaultAmbience
        upmixProcessor.setProfile(profile, syncAmbience = true)
        if (_playerState.value == PlayerState.PLAYING || _playerState.value == PlayerState.PAUSED) {
            updateNotification()
        }
    }

    fun setIntensity(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        _intensity.value = clamped
        upmixProcessor.setIntensity(clamped)
    }

    fun setAmbience(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        _ambience.value = clamped
        upmixProcessor.setAmbience(clamped)
    }

    fun setBassBoost(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        _bassBoost.value = clamped
        upmixProcessor.setBassBoost(clamped)
    }

    private fun startPlaybackLoop() {
        playbackJob = serviceScope.launch(Dispatchers.IO) {
            val extractor = mediaExtractor ?: return@launch
            val codec = mediaCodec ?: return@launch
            val track = audioTrack ?: return@launch

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var pcmScratch = ByteArray(0)
            var lastMeterEmitMs = 0L

            try {
                while (isActive && !outputDone && _playerState.value == PlayerState.PLAYING) {
                    val targetSeekUs = pendingSeekUs.getAndSet(-1L)
                    if (targetSeekUs >= 0L) {
                        extractor.seekTo(targetSeekUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        codec.flush()
                        track.flush()
                        upmixProcessor.reset()
                        inputDone = false
                    }

                    if (!inputDone) {
                        val inputIndex = codec.dequeueInputBuffer(10000)
                        if (inputIndex >= 0) {
                            val inputBuffer = codec.getInputBuffer(inputIndex)
                            if (inputBuffer != null) {
                                val sampleSize = extractor.readSampleData(inputBuffer, 0)
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    codec.queueInputBuffer(inputIndex, 0, sampleSize, extractor.sampleTime, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10000)
                    if (outputIndex >= 0) {
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }

                        val outputBuffer = codec.getOutputBuffer(outputIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            if (pcmScratch.size < bufferInfo.size) {
                                pcmScratch = ByteArray(bufferInfo.size)
                            }
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.get(pcmScratch, 0, bufferInfo.size)

                            val stereoData = convertToStereoShort(pcmScratch, bufferInfo.size, inputChannelCount)
                            val surroundData = upmixProcessor.processTo51Short(stereoData)
                            track.write(surroundData, 0, surroundData.size)

                            val posMs = (bufferInfo.presentationTimeUs / 1000L).coerceAtLeast(0L)
                            currentPositionMs = posMs

                            val now = System.currentTimeMillis()
                            if (now - lastMeterEmitMs >= 33L) {
                                lastMeterEmitMs = now
                                _positionMs.value = posMs
                                _channelLevels.value = upmixProcessor.getChannelLevels()
                            }
                        }
                        codec.releaseOutputBuffer(outputIndex, false)
                    } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val newFormat = codec.outputFormat
                        if (newFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            inputChannelCount = newFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (newFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            val rate = newFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (rate != sampleRate) {
                                sampleRate = rate
                                upmixProcessor.setSampleRate(rate)
                            }
                        }
                    }
                }

                if (outputDone) stop()
            } catch (e: Exception) {
                Log.e(TAG, "Playback error", e)
                _errorMessage.value = "再生エラー: ${e.message}"
                stop()
            }
        }
    }

    private fun convertToStereoShort(pcmData: ByteArray, sizeBytes: Int, channelCount: Int): ShortArray {
        val totalShorts = sizeBytes / 2
        val shortBuffer = ByteBuffer.wrap(pcmData, 0, sizeBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val samples = ShortArray(totalShorts)
        shortBuffer.get(samples)

        return when (channelCount) {
            1 -> ShortArray(totalShorts * 2).also { stereo ->
                for (i in 0 until totalShorts) {
                    stereo[i * 2] = samples[i]
                    stereo[i * 2 + 1] = samples[i]
                }
            }
            2 -> samples
            else -> {
                val frameCount = totalShorts / channelCount
                ShortArray(frameCount * 2).also { stereo ->
                    for (i in 0 until frameCount) {
                        val base = i * channelCount
                        stereo[i * 2] = samples[base]
                        stereo[i * 2 + 1] = if (channelCount > 1) samples[base + 1] else samples[base]
                    }
                }
            }
        }
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) return i
        }
        return -1
    }

    private fun getFileName(uri: Uri): String? = contentResolver.query(uri, null, null, null, null)?.use { c ->
        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (c.moveToFirst() && idx >= 0) c.getString(idx) else null
    }

    private fun checkSpatializerState() {
        val format51 = SpatialAudioController.create51AudioFormat(sampleRate)
        val canSpatialize = runCatching {
            spatializer.immersiveAudioLevel != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE &&
                spatializer.isAvailable &&
                spatializer.isEnabled &&
                spatializer.canBeSpatialized(mediaAttributes, format51)
        }.getOrDefault(false)
        _spatializerActive.value = canSpatialize
        _headTrackingActive.value = runCatching { spatializer.isHeadTrackerAvailable }.getOrDefault(false)
    }
}
