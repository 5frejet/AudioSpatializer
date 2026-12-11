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

/**
 * 統合 DSP エンジン [SpatialUpmixEngine] を使用してステレオ / バイノーラル音源を
 * Android 標準 Spatializer 対応のマルチチャンネル AAC/M4A へ変換するプロセッサ。
 */
class AudioProcessor(private val context: Context) {

    companion object {
        private const val TAG = "AudioProcessor"
        private const val DEFAULT_SAMPLE_RATE = 48000
        private const val DSP_CHUNK_FRAMES = 2048
        private const val ENCODER_FRAME_BUFFER_SIZE = 2048
        private const val CODEC_TIMEOUT_US = 25000L
        private const val FINAL_DRAIN_TIMEOUT_US = 80000L
    }

    enum class OutputMode {
        /** 2chバイノーラル（後方互換） */
        HRTF_BINAURAL,
        /** バイノーラル録音向け 強化5.1ch空間オーディオ (ITD/ILD保持 + ピンナ補正) */
        HRTF_BINAURAL_ENHANCED,
        /** 5.1chサラウンド標準（後方互換） */
        HRTF_SURROUND_5_1,
        /** 5.1chイマーシブ */
        HRTF_SURROUND_5_1_IMMERSIVE,
        /** 5.1chシネマ */
        HRTF_SURROUND_5_1_CINEMA,
        /** 5.1chスタジオ */
        HRTF_SURROUND_5_1_STUDIO,
        /** 7.1chサラウンド */
        HRTF_SURROUND_7_1,
        /** 5.1ch高速（後方互換） */
        HRTF_SURROUND_5_1_FAST
    }

    data class SpatialTuning(
        val intensity: Float = 0.78f,
        val ambience: Float? = null,
        val bassBoost: Float = 0.50f
    )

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
        OutputMode.HRTF_BINAURAL_ENHANCED -> ModeSpec(
            layout = SpatialUpmixEngine.ChannelLayout.SURROUND_5_1,
            profile = SpatialUpmixEngine.Profile.BINAURAL_ENHANCED,
            channelMask = AudioFormat.CHANNEL_OUT_5POINT1,
            bitrate = 320_000,
            fileLabel = "binaural_spatial"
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

    suspend fun processAudio(
        inputUri: Uri,
        outputMode: OutputMode = OutputMode.HRTF_SURROUND_5_1_IMMERSIVE,
        tuning: SpatialTuning = SpatialTuning(),
        progressCallback: (Int, String) -> Unit = { _, _ -> }
    ): ProcessResult? = withContext(Dispatchers.Default) {
        try {
            progressCallback(0, "準備中")
            val spec = specFor(outputMode)
            val outputFile = createOutputFile(inputUri, spec.fileLabel)

            val result = if (isWavSource(inputUri)) {
                processWavPipeline(inputUri, outputFile, outputMode, spec, tuning, progressCallback)
                    ?: processMediaCodecPipeline(inputUri, outputFile, outputMode, spec, tuning, progressCallback)
            } else {
                processMediaCodecPipeline(inputUri, outputFile, outputMode, spec, tuning, progressCallback)
            }

            if (result != null) {
                progressCallback(100, "完了")
            } else if (outputFile.exists() && outputFile.length() == 0L) {
                outputFile.delete()
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "Audio processing failed", e)
            null
        }
    }

    private fun isWavSource(uri: Uri): Boolean {
        val mime = runCatching { context.contentResolver.getType(uri)?.lowercase(Locale.ROOT) }.getOrNull()
        if (mime == "audio/wav" || mime == "audio/x-wav" || mime == "audio/wave") return true
        val displayName = resolveDisplayName(uri)?.lowercase(Locale.ROOT)
        return displayName?.endsWith(".wav") == true || uri.toString().lowercase(Locale.ROOT).endsWith(".wav")
    }

    private fun resolveDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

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
    // 共通 AAC エンコーダセッション（WAV / MediaCodec パイプライン共用）
    // =========================================================================

    private inner class AacEncodeSession(
        outputFile: File,
        private val sampleRate: Int,
        private val outChannels: Int,
        channelMask: Int,
        bitrate: Int
    ) {
        private val encoder: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(
                createAacFormat(sampleRate, outChannels, channelMask, bitrate),
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )
            start()
        }
        private val muxer: MediaMuxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private val bufferInfo = MediaCodec.BufferInfo()
        private val pcmBuffer = ShortArray(ENCODER_FRAME_BUFFER_SIZE * outChannels)

        private var pcmPos = 0
        private var encodedFrames = 0L
        private var trackIndex = -1
        private var muxerStarted = false

        fun writeInterleavedFloat(samples: FloatArray, frameCount: Int) {
            val sampleCount = frameCount * outChannels
            var idx = 0
            while (idx < sampleCount) {
                val toCopy = minOf(pcmBuffer.size - pcmPos, sampleCount - idx)
                for (k in 0 until toCopy) {
                    val s = samples[idx + k].coerceIn(-1f, 1f)
                    pcmBuffer[pcmPos + k] = (s * 32767f).toInt().toShort()
                }
                pcmPos += toCopy
                idx += toCopy

                if (pcmPos >= pcmBuffer.size) {
                    flushPcmBuffer()
                }
            }
        }

        fun finish() {
            if (pcmPos > 0) {
                flushPcmBuffer()
            }
            sendEosAndDrain()
        }

        fun release() {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
        }

        private fun flushPcmBuffer() {
            val ptsUs = (encodedFrames * 1_000_000L) / sampleRate
            var offset = 0
            while (offset < pcmPos) {
                val inIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = encoder.getInputBuffer(inIdx)!!
                    inBuf.clear()
                    inBuf.order(ByteOrder.LITTLE_ENDIAN)
                    val maxShorts = inBuf.capacity() / 2
                    val chunk = minOf(maxShorts, pcmPos - offset)
                    for (i in 0 until chunk) {
                        inBuf.putShort(pcmBuffer[offset + i])
                    }
                    encoder.queueInputBuffer(inIdx, 0, chunk * 2, ptsUs, 0)
                    offset += chunk
                }
                drainNonBlocking()
            }
            encodedFrames += pcmPos / outChannels
            pcmPos = 0
        }

        private fun drainNonBlocking() {
            while (true) {
                val outIdx = encoder.dequeueOutputBuffer(bufferInfo, 0)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> startMuxerIfNeeded()
                    outIdx >= 0 -> {
                        writeEncodedSample(outIdx)
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        encoder.releaseOutputBuffer(outIdx, false)
                        if (isEos) break
                    }
                    else -> break
                }
            }
        }

        private fun sendEosAndDrain() {
            for (attempt in 0 until 20) {
                val inIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIdx >= 0) {
                    encoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
                drainNonBlocking()
            }

            var retries = 0
            while (retries < 120) {
                val outIdx = encoder.dequeueOutputBuffer(bufferInfo, FINAL_DRAIN_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> startMuxerIfNeeded()
                    outIdx >= 0 -> {
                        writeEncodedSample(outIdx)
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        encoder.releaseOutputBuffer(outIdx, false)
                        if (isEos) break
                    }
                    else -> retries++
                }
            }
        }

        private fun startMuxerIfNeeded() {
            if (!muxerStarted) {
                trackIndex = muxer.addTrack(encoder.outputFormat)
                muxer.start()
                muxerStarted = true
            }
        }

        private fun writeEncodedSample(outIdx: Int) {
            val outBuf = encoder.getOutputBuffer(outIdx) ?: return
            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (!isConfig && muxerStarted && trackIndex >= 0 && bufferInfo.size > 0) {
                outBuf.position(bufferInfo.offset)
                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
            }
        }
    }

    // =========================================================================
    // WAV パイプライン
    // =========================================================================

    private data class WavHeader(
        val audioFormat: Int,
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val dataSize: Long
    )

    private fun parseWavHeader(input: InputStream): WavHeader? {
        val riff = ByteArray(12)
        if (readFully(input, riff) != 12) return null
        if (String(riff, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(riff, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) return null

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
                    if (!skipBytes(input, chunkSize + (chunkSize and 1L))) return null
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
        val rawStream = context.contentResolver.openInputStream(inputUri) ?: return null
        val inputStream = BufferedInputStream(rawStream, 65536)
        var encodeSession: AacEncodeSession? = null

        try {
            val header = parseWavHeader(inputStream) ?: return null
            val bytesPerSample = header.bitsPerSample / 8
            val frameByteSize = bytesPerSample * header.channels
            if (frameByteSize <= 0) return null

            val totalFrames = (header.dataSize / frameByteSize).coerceAtLeast(1L)
            val outSampleRate = normalizeAacSampleRate(header.sampleRate)
            val outChannels = spec.layout.channelCount

            val engine = createEngine(outSampleRate, spec, tuning)
            encodeSession = AacEncodeSession(outputFile, outSampleRate, outChannels, spec.channelMask, spec.bitrate)

            val readBuffer = ByteArray(DSP_CHUNK_FRAMES * frameByteSize)
            val stereoFloat = FloatArray(DSP_CHUNK_FRAMES * 2)
            val outFloat = FloatArray(DSP_CHUNK_FRAMES * outChannels)

            var framesProcessed = 0L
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
                    } else left
                    stereoFloat[f * 2] = left
                    stereoFloat[f * 2 + 1] = right
                }

                engine.processInterleaved(stereoFloat, outFloat, framesRead, spec.layout)
                encodeSession.writeInterleavedFloat(outFloat, framesRead)

                framesProcessed += framesRead
                val progress = ((framesProcessed * 99L) / totalFrames).toInt().coerceIn(0, 99)
                if (progress > lastReportedProgress) {
                    lastReportedProgress = progress
                    progressCallback(progress, "空間化中")
                }
            }

            progressCallback(99, "仕上げ中")
            encodeSession.finish()

            return ProcessResult(
                file = outputFile,
                sampleRate = outSampleRate,
                channelCount = outChannels,
                frameCount = framesProcessed,
                outputMode = outputMode
            )
        } catch (e: Exception) {
            Log.e(TAG, "WAV pipeline error", e)
            return null
        } finally {
            runCatching { inputStream.close() }
            encodeSession?.release()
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
            16 -> (((buffer[offset + 1].toInt()) shl 8) or (buffer[offset].toInt() and 0xFF)).toShort().toFloat() / 32768f
            24 -> (((buffer[offset + 2].toInt()) shl 16) or ((buffer[offset + 1].toInt() and 0xFF) shl 8) or (buffer[offset].toInt() and 0xFF)) / 8388608f
            32 -> (((buffer[offset + 3].toInt()) shl 24) or ((buffer[offset + 2].toInt() and 0xFF) shl 16) or ((buffer[offset + 1].toInt() and 0xFF) shl 8) or (buffer[offset].toInt() and 0xFF)) / 2147483648f
            else -> 0f
        }
    }

    // =========================================================================
    // MediaCodec パイプライン (MP3 / AAC / FLAC / M4A / OGG)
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
        var encodeSession: AacEncodeSession? = null
        val afd = context.contentResolver.openAssetFileDescriptor(inputUri, "r") ?: return null

        try {
            extractor = MediaExtractor().apply {
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }

            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                if ((fmt.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || inputFormat == null) return null

            extractor.selectTrack(audioTrackIndex)
            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return null
            var inputChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            val rawSampleRate = if (inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else DEFAULT_SAMPLE_RATE
            val durationUs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inputFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            var activeSampleRate = normalizeAacSampleRate(rawSampleRate)
            val outChannels = spec.layout.channelCount

            decoder = MediaCodec.createDecoderByType(inputMime).apply {
                configure(inputFormat, null, null, 0)
                start()
            }

            encodeSession = AacEncodeSession(outputFile, activeSampleRate, outChannels, spec.channelMask, spec.bitrate)
            val engine = createEngine(activeSampleRate, spec, tuning)
            val decBufferInfo = MediaCodec.BufferInfo()

            val stereoChunk = FloatArray(DSP_CHUNK_FRAMES * 2)
            val outFloatChunk = FloatArray(DSP_CHUNK_FRAMES * outChannels)
            var chunkFrames = 0
            var inputDone = false
            var decoderDone = false
            var totalFrames = 0L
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

                        val framesInBuf = (decBufferInfo.size / 2) / inputChannels
                        for (f in 0 until framesInBuf) {
                            val base = f * inputChannels
                            val left = shortBuf.get(base).toFloat() * (1f / 32768f)
                            val right = if (inputChannels >= 2) {
                                shortBuf.get(base + 1).toFloat() * (1f / 32768f)
                            } else left
                            stereoChunk[chunkFrames * 2] = left
                            stereoChunk[chunkFrames * 2 + 1] = right
                            chunkFrames++

                            if (chunkFrames >= DSP_CHUNK_FRAMES) {
                                engine.processInterleaved(stereoChunk, outFloatChunk, chunkFrames, spec.layout)
                                encodeSession.writeInterleavedFloat(outFloatChunk, chunkFrames)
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

            if (chunkFrames > 0) {
                engine.processInterleaved(stereoChunk, outFloatChunk, chunkFrames, spec.layout)
                encodeSession.writeInterleavedFloat(outFloatChunk, chunkFrames)
                totalFrames += chunkFrames
            }

            progressCallback(99, "仕上げ中")
            encodeSession.finish()

            return ProcessResult(
                file = outputFile,
                sampleRate = activeSampleRate,
                channelCount = outChannels,
                frameCount = totalFrames,
                outputMode = outputMode
            )
        } catch (e: Exception) {
            Log.e(TAG, "MediaCodec pipeline error", e)
            return null
        } finally {
            runCatching { afd.close() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            encodeSession?.release()
            runCatching { extractor?.release() }
        }
    }

    private fun normalizeAacSampleRate(rate: Int): Int {
        val validRates = intArrayOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
        return if (rate in validRates) rate else if (rate >= 46000) 48000 else 44100
    }

    private fun createAacFormat(sampleRate: Int, channelCount: Int, channelMask: Int, bitrate: Int): MediaFormat {
        return MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_CHANNEL_MASK, channelMask)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, ENCODER_FRAME_BUFFER_SIZE * channelCount * 4)
        }
    }
}
