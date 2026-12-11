package com.example.audiospatializer.audio

/**
 * リアルタイム ステレオ → 5.1ch アップミックスプロセッサ
 *
 * 内部的に統合 DSP エンジン [SpatialUpmixEngine] を使用し、
 * ゼロアロケーション再利用バッファにより低遅延・低GCでリアルタイム処理を行う。
 */
class UpmixProcessor {

    companion object {
        // 5.1ch チャンネル順序: FL, FR, FC, LFE, RL, RR
        const val CHANNEL_FL = SpatialUpmixEngine.CH_FL
        const val CHANNEL_FR = SpatialUpmixEngine.CH_FR
        const val CHANNEL_FC = SpatialUpmixEngine.CH_FC
        const val CHANNEL_LFE = SpatialUpmixEngine.CH_LFE
        const val CHANNEL_RL = SpatialUpmixEngine.CH_BL
        const val CHANNEL_RR = SpatialUpmixEngine.CH_BR
    }

    private val engine = SpatialUpmixEngine(
        sampleRate = 48000,
        profile = SpatialUpmixEngine.Profile.IMMERSIVE
    )

    // 再利用バッファ（リアルタイム再生中のGCスパイクを防止）
    private var scratchFloatIn = FloatArray(0)
    private var scratchFloatOut = FloatArray(0)
    private var scratchShortOut = ShortArray(0)

    fun setSampleRate(rate: Int) {
        engine.setSampleRate(rate)
    }

    fun setProfile(profile: SpatialUpmixEngine.Profile, syncAmbience: Boolean = true) {
        engine.setProfile(profile, syncAmbience)
    }

    fun setIntensity(value: Float) {
        engine.setIntensity(value)
    }

    fun setAmbience(value: Float) {
        engine.setAmbience(value)
    }

    fun setBassBoost(value: Float) {
        engine.setBassBoost(value)
    }

    fun getChannelLevels(): FloatArray = engine.getChannelLevelsSnapshot()

    /**
     * ステレオPCM (float, interleaved) → 5.1ch PCM (float, interleaved)
     */
    fun processTo51(stereoInput: FloatArray): FloatArray {
        val frameCount = stereoInput.size / 2
        val output = FloatArray(frameCount * 6)
        if (frameCount > 0) {
            engine.processInterleaved(
                stereoInput = stereoInput,
                output = output,
                frameCount = frameCount,
                layout = SpatialUpmixEngine.ChannelLayout.SURROUND_5_1
            )
        }
        return output
    }

    /**
     * Short配列版（AudioTrack リアルタイム出力用）
     * 返却配列サイズを正確に frameCount * 6 で返す。
     */
    fun processTo51Short(stereoInput: ShortArray): ShortArray {
        val frameCount = stereoInput.size / 2
        if (frameCount <= 0) return ShortArray(0)

        val neededIn = frameCount * 2
        val neededOut = frameCount * 6

        if (scratchFloatIn.size < neededIn) {
            scratchFloatIn = FloatArray(neededIn)
        }
        if (scratchFloatOut.size < neededOut) {
            scratchFloatOut = FloatArray(neededOut)
        }
        if (scratchShortOut.size != neededOut) {
            scratchShortOut = ShortArray(neededOut)
        }

        for (i in 0 until neededIn) {
            scratchFloatIn[i] = stereoInput[i] * (1f / 32768f)
        }

        engine.processInterleaved(
            stereoInput = scratchFloatIn,
            output = scratchFloatOut,
            frameCount = frameCount,
            layout = SpatialUpmixEngine.ChannelLayout.SURROUND_5_1
        )

        for (i in 0 until neededOut) {
            val clamped = scratchFloatOut[i].coerceIn(-1f, 1f)
            scratchShortOut[i] = (clamped * 32767f).toInt().toShort()
        }

        return scratchShortOut
    }

    fun reset() {
        engine.reset()
    }
}
