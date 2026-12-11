/**
 * AudioProcessor.kt
 *
 * 統合 DSP エンジン [SpatialUpmixEngine] を使用してステレオ音源を高品位な
 * 2chバイノーラル / 5.1ch / 7.1ch 空間オーディオ (AAC/M4A) に変換するプロセッサ。
 *
 * 主な改善点:
 * - 連続ステート IIR/遅延処理によりチャンク境界のクリックノイズを完全排除
 * - 入力ファイルのサンプルレート (44.1kHz / 48kHz 等) を保持しピッチずれを防止
 * - RIFF チャンク走査による堅牢な WAV パーサ（拡張ヘッダ・24bit/32bit Float対応）
 * - ゼロアロケーション再利用バッファ & 正確なサンプル長エンコード
 * - チャンネル数に応じた最適 AAC ビットレート (2ch: 256k / 5.1ch: 320k / 7.1ch: 384k)
 */
package com.example.audiospatializer

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.example.audiospatializer.audio.SpatialUpmixEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.coroutineContext

class AudioProcessor(private val context: Context) {

    companion object {
        private const val TAG = "AudioProcessor"
        private const val DEFAULT_SAMPLE_RATE = 48000
        private const val DSP_CHUNK_FRAMES = 2048
        private const val ENCODER_FRAME_BUFFER_SIZE = 2048
        private const val CODEC_TIMEOUT_US = 25000L
        private const val FINAL_DRAIN_TIMEOUT_US = 80000L
    }

    /**
     * 出力モード列挙型
     */
    enum class OutputMode {
        /** 2chバイノーラル（ヘッドフォン向けクロスフィード+空間拡張） */
        HRTF_BINAURAL,
        /** 5.1chサラウンド標準（後方互換） */
        HRTF_SURROUND_5_1,
        /** 5.1chイマーシブ（適応型マトリクス + オールパスデコリレーション） */
        HRTF_SURROUND_5_1_IMMERSIVE,
        /** 5.1chシネマ（ボーカル定位強化 + 深層LFE + ワイドサラウンド） */
        HRTF_SURROUND_5_1_CINEMA,
        /** 5.1chスタジオ（原音忠実・タイト定位・控えめ残響） */
        HRTF_SURROUND_5_1_STUDIO,
        /** 7.1chサラウンド（FL/FR/C/LFE/BL/BR/SL/SR） */
        HRTF_SURROUND_7_1,
        /** 5.1ch高速（軽量LPF + 非対称Haas遅延 + ソフトリミッター） */
        HRTF_SURROUND_5_1_FAST
    }

    /**
     * 変換時の音響チューニングパラメータ
     */
    data class SpatialTuning(
        val intensity: Float = 0.78f,
        val ambience: Float? = null,
        val bassBoost: Float = 0.50f
    )

    /**
     * 処理結果データクラス
     */
    data class ProcessResult(
        val file: File,
        val sampleRate: Int,
        val channelCount: Int,
        val frameCount: Long,
        val outputMode: OutputMode
    )

    private data class ModeSpec(
        val layout: SpatialUpmixEngine.ChannelLayout,
        val profile: SpatialUpmixEngine.Profile,
        val channelMask: Int,
        val bitrate: Int,
        val fileLabel: String
    )

    private fun specFor(mode: OutputMode): ModeSpec = when (mode) {
        OutputMode.HRTF_BINAURAL -> ModeSpec(
            layout = SpatialUpmixEngine.ChannelLayout.BINAURAL_2CH,
            profile = SpatialUpmixEngine.Profile.IMMERSIVE,
            channelMask = AudioFormat.CHANNEL_OUT_STEREO,
            bitrate = 256_000,
            fileLabel = "binaural"
        )
        OutputMode.HRTF_SURROUND_5_1 -> ModeSpec(
            layout = SpatialUpmixEngine.ChannelLayout.SURROUND_5_1,
            profile = SpatialUpmixEngine.Profile.IMMERSIVE,
            channelMask = AudioFormat.CHANNEL_OUT_5POINT1,
            bitrate = 320_000,
            fileLabel = "51ch"
        )
        OutputMode.HRTF_SURROUND_5_1_IMMERSIVE -> ModeSpec(
            layout = SpatialUpmixEngine.ChannelLayout.SURROUND_5_1,
            profile = SpatialUpmixEngine.Profile.IMMERSIVE,
            channelMask = AudioFormat.CHANNEL_OUT_5POINT1,
            bitrate = 320_000,
            fileLabel = "immersive"
        )
        OutputMode.HRTF_SURROUND_5_1_CINEMA -> ModeSpec(
            layout = SpatialUpmixEngine.ChannelLayout.SURROUND_5_1,
            profile = SpatialUpmixEngine.Profile.CINEMA,
            channelMask = AudioFormat.CHANNEL_OUT_5POINT1,
            bitrate = 320_000,
            fileLabel = "cinema"
        )
        OutputMode.HRTF_SURROUND_5_1_STUDIO -> ModeSpec(
            layout = SpatialUpmixEngine.ChannelLayout.SURROUND_5_1,
            profile = SpatialUpmixEngine.Profile.STUDIO,
            channelMask = AudioFormat.CHANNEL_OUT_5POINT1,
            bitrate = 320_000,
            fileLabel = "studio"
        )
        OutputMode.HRTF_SURROUND_7_1 -> ModeSpec(
            layout = SpatialUpmixEngine.ChannelLayout.SURROUND_7_1,
            profile = SpatialUpmixEngine.Profile.IMMERSIVE,
            channelMask = AudioFormat.CHANNEL_OUT_7POINT1_SURROUND,
            bitrate = 384_000,
            fileLabel = "71ch"
        )
        OutputMode.HRTF_SURROUND_5_1_FAST -> ModeSpec(
            layout = SpatialUpmixEngine.ChannelLayout.SURROUND_5_1,
            profile = SpatialUpmixEngine.Profile.FAST,
            channelMask = AudioFormat.CHANNEL_OUT_5POINT1,
            bitrate = 288_000,
            fileLabel = "fast"
        )
    }

    /**
     * オーディオ処理のメインエントリポイント
     */
    suspend fun processAudio(
        inputUri: Uri,
        outputMode: OutputMode = OutputMode.HRTF_SURROUND_5_1_IMMERSIVE,
        tuning: SpatialTuning = SpatialTuning(),
        progressCallback: (Int, String) -> Unit = { _, _ -> }
    ): ProcessResult? = withContext(Dispatchers.Default) {
        try {
            Log.d(TAG, "処理開始: mode=$outputMode, tuning=$tuning, input=$inputUri")
            progressCallback(0, "準備中")

            val spec = specFor(outputMode)
            val outputFile = createOutputFile(inputUri, spec.fileLabel)

            val isWav = isWavSource(inputUri)
            val result = if (isWav) {
                processWavPipeline(inputUri, outputFile, outputMode, spec, tuning, progressCallback)
                    ?: processMediaCodecPipeline(inputUri, outputFile, outputMode, spec, tuning, progressCallback)
            } else {
                processMediaCodecPipeline(inputUri, outputFile, outputMode, spec, tuning, progressCallback)
            }

            if (result != null) {
                progressCallback(100, "完了")
                Log.d(TAG, "処理完了: ${result.file.name} (${result.sampleRate}Hz, ${result.channelCount}ch)")
            } else {
                if (outputFile.exists() && outputFile.length() == 0L) {
                    outputFile.delete()
                }
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "処理エラー", e)
            null
        }
    }

    private fun isWavSource(uri: Uri): Boolean {
        val mime = try {
            context.contentResolver.getType(uri)?.lowercase(Locale.ROOT)
        } catch (_: Exception) {
            null
        }
        if (mime == "audio/wav" || mime == "audio/x-wav" || mime == "audio/wave") return true

        val displayName = resolveDisplayName(uri)?.lowercase(Locale.ROOT)
        if (displayName?.endsWith(".wav") == true) return true

        return uri.toString().lowercase(Locale.ROOT).endsWith(".wav")
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun createOutputFile(inputUri: Uri, modeLabel: String): File {
        val rawName = resolveDisplayName(inputUri)
            ?: inputUri.lastPathSegment?.substringAfterLast('/')
            ?: "output"
        val baseName = rawName.substringBeforeLast('.').replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "output" }
        val timestamp = SimpleDateFormat("yyyyMMddHHmm", Locale.getDefault()).format(Date())
        val outputDir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(outputDir, "${timestamp}_${baseName}_${modeLabel}.m4a")
    }

    private fun createEngine(sampleRate: Int, spec: ModeSpec, tuning: SpatialTuning): SpatialUpmixEngine {
        return SpatialUpmixEngine(sampleRate = sampleRate, profile = spec.profile).apply {
            setIntensity(tuning.intensity)
            tuning.ambience?.let { setAmbience(it) }
            setBassBoost(tuning.bassBoost)
        }
    }

    // =========================================================================
    // WAV パイプライン (チャンク走査 + 連続ステートDSP)
    // =========================================================================

    private data class WavHeader(
        val audioFormat: Int, // 1 = PCM, 3 = IEEE Float
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val dataSize: Long
    )

    private fun parseWavHeader(input: InputStream): WavHeader? {
        val riff = ByteArray(12)
        if (readFully(input, riff) != 12) return null
        val riffId = String(riff, 0, 4, Charsets.US_ASCII)
        val waveId = String(riff, 8, 4, Charsets.US_ASCII)
        if (riffId != "RIFF" || waveId != "WAVE") return null

        var audioFormat = 1
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var fmtFound = false

        val chunkHeader = ByteArray(8)
        while (readFully(input, chunkHeader) == 8) {
            val chunkId = String(chunkHeader, 0, 4, Charsets.US_ASCII)
            val chunkSize = ByteBuffer.wrap(chunkHeader, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL

            when (chunkId) {
                "fmt " -> {
                    val fmtBytes = ByteArray(chunkSize.toInt().coerceAtLeast(16))
                    if (readFully(input, fmtBytes, chunkSize.toInt()) < 16) return null
                    val bb = ByteBuffer.wrap(fmtBytes).order(ByteOrder.LITTLE_ENDIAN)
                    audioFormat = bb.getShort(0).toInt() and 0xFFFF
                    channels = bb.getShort(2).toInt() and 0xFFFF
                    sampleRate = bb.getInt(4)
                    bitsPerSample = bb.getShort(14).toInt() and 0xFFFF
                    // WAVE_FORMAT_EXTENSIBLE (0xFFFE) の場合、サブフォーマットの先頭2バイトを参照
                    if (audioFormat == 0xFFFE && chunkSize >= 40) {
                        audioFormat = bb.getShort(24).toInt() and 0xFFFF
                    }
                    fmtFound = true
                    if ((chunkSize and 1L) != 0L) skipBytes(input, 1)
                }
                "data" -> {
                    if (!fmtFound || channels <= 0 || sampleRate <= 0 || bitsPerSample <= 0) return null
                    if (audioFormat != 1 && audioFormat != 3) return null
                    return WavHeader(audioFormat, channels, sampleRate, bitsPerSample, chunkSize)
                }
                else -> {
                    val toSkip = chunkSize + (chunkSize and 1L)
                    if (!skipBytes(input, toSkip)) return null
                }
            }
        }
        return null
    }

    private fun readFully(input: InputStream, dest: ByteArray, length: Int = dest.size): Int {
        var total = 0
        while (total < length) {
            val r = input.read(dest, total, length - total)
            if (r < 0) break
            total += r
        }
        return total
    }

    private fun skipBytes(input: InputStream, count: Long): Boolean {
        var remaining = count
        val scratch = ByteArray(4096)
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val read = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (read < 0) return false
                remaining -= read
            }
        }
        return true
    }

    private suspend fun processWavPipeline(
        inputUri: Uri,
        outputFile: File,
        outputMode: OutputMode,
        spec: ModeSpec,
        tuning: SpatialTuning,
        progressCallback: (Int, String) -> Unit
    ): ProcessResult? {
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var trackIndex = -1
        var muxerStarted = false

        val rawStream = context.contentResolver.openInputStream(inputUri) ?: return null
        val inputStream = BufferedInputStream(rawStream, 65536)

        try {
            val header = parseWavHeader(inputStream) ?: return null
            val bytesPerSample = header.bitsPerSample / 8
            val frameByteSize = bytesPerSample * header.channels
            if (frameByteSize <= 0) return null

            val totalFrames = (header.dataSize / frameByteSize).coerceAtLeast(1L)
            val outSampleRate = normalizeAacSampleRate(header.sampleRate)
            val outChannels = spec.layout.channelCount

            Log.d(TAG, "WAV解析: fmt=${header.audioFormat}, ${header.channels}ch, ${header.sampleRate}Hz (out=${outSampleRate}Hz), ${header.bitsPerSample}bit")

            val engine = createEngine(outSampleRate, spec, tuning)
            val encodeFormat = createAacFormat(outSampleRate, outChannels, spec.channelMask, spec.bitrate)
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val bufferInfo = MediaCodec.BufferInfo()
            val readBuffer = ByteArray(DSP_CHUNK_FRAMES * frameByteSize)
            val stereoFloat = FloatArray(DSP_CHUNK_FRAMES * 2)
            val outFloat = FloatArray(DSP_CHUNK_FRAMES * outChannels)
            val encoderPcm = ShortArray(ENCODER_FRAME_BUFFER_SIZE * outChannels)
            var encoderPos = 0

            var framesProcessed = 0L
            var encodedFrames = 0L
            var remainingDataBytes = header.dataSize
            var lastReportedProgress = -1

            while (coroutineContext.isActive && remainingDataBytes > 0) {
                val maxToRead = minOf(readBuffer.size.toLong(), remainingDataBytes).toInt()
                val alignedToRead = (maxToRead / frameByteSize) * frameByteSize
                if (alignedToRead <= 0) break

                val bytesRead = readFully(inputStream, readBuffer, alignedToRead)
                if (bytesRead < frameByteSize) break
                remainingDataBytes -= bytesRead

                val framesRead = bytesRead / frameByteSize
                for (f in 0 until framesRead) {
                    val frameBase = f * header.channels
                    val left = decodeWavSample(readBuffer, frameBase, bytesPerSample, header.bitsPerSample, header.audioFormat)
                    val right = if (header.channels >= 2) {
                        decodeWavSample(readBuffer, frameBase + 1, bytesPerSample, header.bitsPerSample, header.audioFormat)
                    } else {
                        left
                    }
                    stereoFloat[f * 2] = left
                    stereoFloat[f * 2 + 1] = right
                }

                // 連続ステートDSP処理（チャンク境界ノイズなし）
                engine.processInterleaved(stereoFloat, outFloat, framesRead, spec.layout)

                val sampleCount = framesRead * outChannels
                var idx = 0
                while (idx < sampleCount) {
                    val spaceLeft = encoderPcm.size - encoderPos
                    val toCopy = minOf(spaceLeft, sampleCount - idx)
                    for (k in 0 until toCopy) {
                        val s = outFloat[idx + k].coerceIn(-1f, 1f)
                        encoderPcm[encoderPos + k] = (s * 32767f).toInt().toShort()
                    }
                    encoderPos += toCopy
                    idx += toCopy

                    if (encoderPos >= encoderPcm.size) {
                        val ptsUs = (encodedFrames * 1_000_000L) / outSampleRate
                        val state = feedAndDrainEncoder(
                            encoder, muxer, encoderPcm, encoderPos, ptsUs, bufferInfo, trackIndex, muxerStarted
                        )
                        trackIndex = state.first
                        muxerStarted = state.second
                        encodedFrames += encoderPos / outChannels
                        encoderPos = 0
                    }
                }

                framesProcessed += framesRead
                val progress = ((framesProcessed * 99L) / totalFrames).toInt().coerceIn(0, 99)
                if (progress > lastReportedProgress) {
                    lastReportedProgress = progress
                    progressCallback(progress, "空間化中")
                }
            }

            if (encoderPos > 0) {
                val ptsUs = (encodedFrames * 1_000_000L) / outSampleRate
                val state = feedAndDrainEncoder(
                    encoder, muxer, encoderPcm, encoderPos, ptsUs, bufferInfo, trackIndex, muxerStarted
                )
                trackIndex = state.first
                muxerStarted = state.second
            }

            progressCallback(99, "仕上げ中")
            val finalState = finishEncoder(encoder, muxer, bufferInfo, trackIndex, muxerStarted)
            muxerStarted = finalState.second

            return ProcessResult(
                file = outputFile,
                sampleRate = outSampleRate,
                channelCount = outChannels,
                frameCount = framesProcessed,
                outputMode = outputMode
            )
        } catch (e: Exception) {
            Log.e(TAG, "WAVパイプラインエラー", e)
            return null
        } finally {
            try { inputStream.close() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    private fun decodeWavSample(
        buffer: ByteArray,
        sampleIndex: Int,
        bytesPerSample: Int,
        bitsPerSample: Int,
        audioFormat: Int
    ): Float {
        val offset = sampleIndex * bytesPerSample
        if (audioFormat == 3 && bitsPerSample == 32) {
            val bits = (buffer[offset].toInt() and 0xFF) or
                ((buffer[offset + 1].toInt() and 0xFF) shl 8) or
                ((buffer[offset + 2].toInt() and 0xFF) shl 16) or
                ((buffer[offset + 3].toInt() and 0xFF) shl 24)
            return Float.fromBits(bits).coerceIn(-1f, 1f)
        }
        return when (bitsPerSample) {
            8 -> ((buffer[offset].toInt() and 0xFF) - 128) / 128f
            16 -> {
                val low = buffer[offset].toInt() and 0xFF
                val high = buffer[offset + 1].toInt()
                ((high shl 8) or low).toShort().toFloat() / 32768f
            }
            24 -> {
                val low = buffer[offset].toInt() and 0xFF
                val mid = buffer[offset + 1].toInt() and 0xFF
                val high = buffer[offset + 2].toInt()
                ((high shl 16) or (mid shl 8) or low) / 8388608f
            }
            32 -> {
                val b0 = buffer[offset].toInt() and 0xFF
                val b1 = buffer[offset + 1].toInt() and 0xFF
                val b2 = buffer[offset + 2].toInt() and 0xFF
                val b3 = buffer[offset + 3].toInt()
                ((b3 shl 24) or (b2 shl 16) or (b1 shl 8) or b0) / 2147483648f
            }
            else -> 0f
        }
    }

    // =========================================================================
    // MediaCodec パイプライン (MP3 / AAC / FLAC / M4A / OGG 等)
    // =========================================================================

    private suspend fun processMediaCodecPipeline(
        inputUri: Uri,
        outputFile: File,
        outputMode: OutputMode,
        spec: ModeSpec,
        tuning: SpatialTuning,
        progressCallback: (Int, String) -> Unit
    ): ProcessResult? {
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var trackIndex = -1
        var muxerStarted = false

        val afd = context.contentResolver.openAssetFileDescriptor(inputUri, "r") ?: return null

        try {
            extractor = MediaExtractor().apply {
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }

            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }

            if (audioTrackIndex < 0 || inputFormat == null) {
                Log.e(TAG, "オーディオトラックが見つかりません")
                return null
            }

            extractor.selectTrack(audioTrackIndex)
            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return null
            var inputChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            val rawSampleRate = if (inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                DEFAULT_SAMPLE_RATE
            }
            val durationUs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inputFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            var activeSampleRate = normalizeAacSampleRate(rawSampleRate)
            val outChannels = spec.layout.channelCount

            Log.d(TAG, "MediaCodec入力: $inputMime, ${inputChannels}ch, ${rawSampleRate}Hz -> 出力 ${activeSampleRate}Hz ${outChannels}ch")

            decoder = MediaCodec.createDecoderByType(inputMime).apply {
                configure(inputFormat, null, null, 0)
                start()
            }

            val encodeFormat = createAacFormat(activeSampleRate, outChannels, spec.channelMask, spec.bitrate)
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val engine = createEngine(activeSampleRate, spec, tuning)
            val decBufferInfo = MediaCodec.BufferInfo()
            val encBufferInfo = MediaCodec.BufferInfo()

            val stereoChunk = FloatArray(DSP_CHUNK_FRAMES * 2)
            val outFloatChunk = FloatArray(DSP_CHUNK_FRAMES * outChannels)
            val encoderPcm = ShortArray(ENCODER_FRAME_BUFFER_SIZE * outChannels)
            var chunkFrames = 0
            var encoderPos = 0

            var inputDone = false
            var decoderDone = false
            var totalFrames = 0L
            var encodedFrames = 0L
            var lastReportedProgress = -1

            while (coroutineContext.isActive && !decoderDone) {
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(decBufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx >= 0 -> {
                        val outBuf = decoder.getOutputBuffer(outIdx)!!
                        outBuf.position(decBufferInfo.offset)
                        outBuf.limit(decBufferInfo.offset + decBufferInfo.size)
                        outBuf.order(ByteOrder.LITTLE_ENDIAN)
                        val shortBuf = outBuf.asShortBuffer()

                        val totalSamplesInBuf = decBufferInfo.size / 2
                        val framesInBuf = totalSamplesInBuf / inputChannels

                        for (f in 0 until framesInBuf) {
                            val base = f * inputChannels
                            val left = shortBuf.get(base).toFloat() * (1f / 32768f)
                            val right = if (inputChannels >= 2) {
                                shortBuf.get(base + 1).toFloat() * (1f / 32768f)
                            } else {
                                left
                            }
                            stereoChunk[chunkFrames * 2] = left
                            stereoChunk[chunkFrames * 2 + 1] = right
                            chunkFrames++

                            if (chunkFrames >= DSP_CHUNK_FRAMES) {
                                engine.processInterleaved(stereoChunk, outFloatChunk, chunkFrames, spec.layout)
                                val sampleCount = chunkFrames * outChannels
                                var k = 0
                                while (k < sampleCount) {
                                    val copyLen = minOf(encoderPcm.size - encoderPos, sampleCount - k)
                                    for (j in 0 until copyLen) {
                                        val s = outFloatChunk[k + j].coerceIn(-1f, 1f)
                                        encoderPcm[encoderPos + j] = (s * 32767f).toInt().toShort()
                                    }
                                    encoderPos += copyLen
                                    k += copyLen

                                    if (encoderPos >= encoderPcm.size) {
                                        val ptsUs = (encodedFrames * 1_000_000L) / activeSampleRate
                                        val state = feedAndDrainEncoder(
                                            encoder, muxer, encoderPcm, encoderPos, ptsUs, encBufferInfo, trackIndex, muxerStarted
                                        )
                                        trackIndex = state.first
                                        muxerStarted = state.second
                                        encodedFrames += encoderPos / outChannels
                                        encoderPos = 0
                                    }
                                }
                                totalFrames += chunkFrames
                                chunkFrames = 0
                            }
                        }

                        val decPtsUs = decBufferInfo.presentationTimeUs
                        val isEos = (decBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        decoder.releaseOutputBuffer(outIdx, false)

                        if (durationUs > 0) {
                            val progress = ((decPtsUs * 99L) / durationUs).toInt().coerceIn(0, 99)
                            if (progress > lastReportedProgress) {
                                lastReportedProgress = progress
                                progressCallback(progress, "空間化中")
                            }
                        }

                        if (isEos) decoderDone = true
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = decoder.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            inputChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            val detectedRate = normalizeAacSampleRate(newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE))
                            if (detectedRate != activeSampleRate) {
                                activeSampleRate = detectedRate
                                engine.setSampleRate(activeSampleRate)
                            }
                        }
                    }
                }
            }

            // 残りフレームをフラッシュ
            if (chunkFrames > 0) {
                engine.processInterleaved(stereoChunk, outFloatChunk, chunkFrames, spec.layout)
                val sampleCount = chunkFrames * outChannels
                var k = 0
                while (k < sampleCount) {
                    val copyLen = minOf(encoderPcm.size - encoderPos, sampleCount - k)
                    for (j in 0 until copyLen) {
                        val s = outFloatChunk[k + j].coerceIn(-1f, 1f)
                        encoderPcm[encoderPos + j] = (s * 32767f).toInt().toShort()
                    }
                    encoderPos += copyLen
                    k += copyLen

                    if (encoderPos >= encoderPcm.size) {
                        val ptsUs = (encodedFrames * 1_000_000L) / activeSampleRate
                        val state = feedAndDrainEncoder(
                            encoder, muxer, encoderPcm, encoderPos, ptsUs, encBufferInfo, trackIndex, muxerStarted
                        )
                        trackIndex = state.first
                        muxerStarted = state.second
                        encodedFrames += encoderPos / outChannels
                        encoderPos = 0
                    }
                }
                totalFrames += chunkFrames
            }

            if (encoderPos > 0) {
                val ptsUs = (encodedFrames * 1_000_000L) / activeSampleRate
                val state = feedAndDrainEncoder(
                    encoder, muxer, encoderPcm, encoderPos, ptsUs, encBufferInfo, trackIndex, muxerStarted
                )
                trackIndex = state.first
                muxerStarted = state.second
            }

            progressCallback(99, "仕上げ中")
            val finalState = finishEncoder(encoder, muxer, encBufferInfo, trackIndex, muxerStarted)
            muxerStarted = finalState.second

            return ProcessResult(
                file = outputFile,
                sampleRate = activeSampleRate,
                channelCount = outChannels,
                frameCount = totalFrames,
                outputMode = outputMode
            )
        } catch (e: Exception) {
            Log.e(TAG, "MediaCodec処理エラー", e)
            return null
        } finally {
            try { afd.close() } catch (_: Exception) {}
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor?.release() } catch (_: Exception) {}
        }
    }

    // =========================================================================
    // AAC エンコーダ & Muxer ヘルパー
    // =========================================================================

    private fun normalizeAacSampleRate(rate: Int): Int {
        val validRates = intArrayOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
        if (rate in validRates) return rate
        return if (rate >= 46000) 48000 else 44100
    }

    private fun createAacFormat(sampleRate: Int, channelCount: Int, channelMask: Int, bitrate: Int): MediaFormat {
        return MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_CHANNEL_MASK, channelMask)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, ENCODER_FRAME_BUFFER_SIZE * channelCount * 4)
        }
    }

    private fun feedAndDrainEncoder(
        encoder: MediaCodec,
        muxer: MediaMuxer,
        pcm: ShortArray,
        sampleCount: Int,
        ptsUs: Long,
        bufferInfo: MediaCodec.BufferInfo,
        currentTrackIndex: Int,
        currentMuxerStarted: Boolean
    ): Pair<Int, Boolean> {
        var trackIndex = currentTrackIndex
        var muxerStarted = currentMuxerStarted

        var offset = 0
        while (offset < sampleCount) {
            val inIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
            if (inIdx >= 0) {
                val inBuf = encoder.getInputBuffer(inIdx)!!
                inBuf.clear()
                inBuf.order(ByteOrder.LITTLE_ENDIAN)
                val maxShorts = inBuf.capacity() / 2
                val chunk = minOf(maxShorts, sampleCount - offset)
                for (i in 0 until chunk) {
                    inBuf.putShort(pcm[offset + i])
                }
                encoder.queueInputBuffer(inIdx, 0, chunk * 2, ptsUs, 0)
                offset += chunk
            }
            val drained = drainEncoderNonBlocking(encoder, muxer, bufferInfo, trackIndex, muxerStarted)
            trackIndex = drained.first
            muxerStarted = drained.second
        }
        return Pair(trackIndex, muxerStarted)
    }

    private fun drainEncoderNonBlocking(
        encoder: MediaCodec,
        muxer: MediaMuxer,
        bufferInfo: MediaCodec.BufferInfo,
        currentTrackIndex: Int,
        currentMuxerStarted: Boolean
    ): Pair<Int, Boolean> {
        var trackIndex = currentTrackIndex
        var muxerStarted = currentMuxerStarted

        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(bufferInfo, 0)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = encoder.getOutputBuffer(outIdx)!!
                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (!isConfig && muxerStarted && trackIndex >= 0 && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                    }
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    encoder.releaseOutputBuffer(outIdx, false)
                    if (isEos) break
                }
                else -> break
            }
        }
        return Pair(trackIndex, muxerStarted)
    }

    private fun finishEncoder(
        encoder: MediaCodec,
        muxer: MediaMuxer,
        bufferInfo: MediaCodec.BufferInfo,
        currentTrackIndex: Int,
        currentMuxerStarted: Boolean
    ): Pair<Int, Boolean> {
        var trackIndex = currentTrackIndex
        var muxerStarted = currentMuxerStarted

        // EOS送信
        var eosQueued = false
        for (attempt in 0 until 20) {
            val inIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
            if (inIdx >= 0) {
                encoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                eosQueued = true
                break
            }
            val drained = drainEncoderNonBlocking(encoder, muxer, bufferInfo, trackIndex, muxerStarted)
            trackIndex = drained.first
            muxerStarted = drained.second
        }
        if (!eosQueued) {
            Log.w(TAG, "エンコーダEOSキュー失敗")
        }

        // 完全ドレイン
        var retries = 0
        while (retries < 120) {
            val outIdx = encoder.dequeueOutputBuffer(bufferInfo, FINAL_DRAIN_TIMEOUT_US)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = encoder.getOutputBuffer(outIdx)!!
                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (!isConfig && muxerStarted && trackIndex >= 0 && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                    }
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    encoder.releaseOutputBuffer(outIdx, false)
                    if (isEos) break
                }
                else -> retries++
            }
        }
        return Pair(trackIndex, muxerStarted)
    }
}
