package com.example.audiospatializer.audio

import com.example.audiospatializer.BiquadFilter
import com.example.audiospatializer.LinkwitzRiley4Filter
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 空間オーディオ アップミックス DSP エンジン (Pure Kotlin / Zero Android Dependencies)
 *
 * Android 標準 Spatializer API (5.1ch / 7.1ch HRTF + Head Tracking) に最適化された
 * マルチチャンネル音場を生成する。
 *
 * 1. ステレオ音源向け空間化プロファイル (IMMERSIVE / CINEMA / STUDIO / FAST)
 *    - 適応型 Mid-Side コヒーレンス解析によるアクティブステアリング
 *    - 4次 Linkwitz-Riley (24 dB/oct) バス管理
 *    - 非対称 Haas 遅延 + Schroeder オールパス拡散器による自然な頭外定位
 * 2. バイノーラル録音向け強化空間オーディオモード (BINAURAL_ENHANCED)
 *    - ダミーヘッド / ASMR / バイノーラル録音の ITD (両耳間時間差)・ILD (両耳間音量差) を破壊せず保持
 *    - オールパス位相拡散や人工リバーブによる滲みを排し、耳元定位の鮮鋭さを維持
 *    - 低コヒーレンス環境音と ILD 方向性に応じたサイド/リア展開 + マイクロ遅延で Android Spatializer の
 *      頭外定位とヘッドトラッキングを最大限に引き出す
 *    - ピンナ帯域 (6.5kHz) と空気感 (10.5kHz) の位相整合コンター補正で立体感を強化
 */
class SpatialUpmixEngine(
    sampleRate: Int = 48000,
    profile: Profile = Profile.IMMERSIVE
) {

    enum class Profile(
        val defaultCenterGain: Float,
        val defaultSurroundGain: Float,
        val defaultSideGain: Float,
        val defaultLfeGain: Float,
        val defaultAmbience: Float,
        val defaultFrontWidth: Float,
        val lfeCutoffHz: Double,
        val surroundLowCutHz: Double,
        val surroundHighCutHz: Double,
        val useAllPassDiffuser: Boolean
    ) {
        /** バランスの取れた没入感・音楽向け標準プロファイル */
        IMMERSIVE(
            defaultCenterGain = 0.62f,
            defaultSurroundGain = 0.72f,
            defaultSideGain = 0.56f,
            defaultLfeGain = 0.48f,
            defaultAmbience = 0.36f,
            defaultFrontWidth = 0.16f,
            lfeCutoffHz = 110.0,
            surroundLowCutHz = 120.0,
            surroundHighCutHz = 7500.0,
            useAllPassDiffuser = true
        ),
        /** バイノーラル録音 (ダミーヘッド/ASMR/立体音響録音) 専用・強化空間オーディオモード */
        BINAURAL_ENHANCED(
            defaultCenterGain = 0.28f,
            defaultSurroundGain = 0.68f,
            defaultSideGain = 0.64f,
            defaultLfeGain = 0.32f,
            defaultAmbience = 0.24f,
            defaultFrontWidth = 0.06f,
            lfeCutoffHz = 80.0,
            surroundLowCutHz = 140.0,
            surroundHighCutHz = 11500.0,
            useAllPassDiffuser = false
        ),
        /** ボーカル・台詞の明確な定位と深いLFE・広い空間の映画/ライブ向け */
        CINEMA(
            defaultCenterGain = 0.80f,
            defaultSurroundGain = 0.78f,
            defaultSideGain = 0.62f,
            defaultLfeGain = 0.60f,
            defaultAmbience = 0.44f,
            defaultFrontWidth = 0.12f,
            lfeCutoffHz = 105.0,
            surroundLowCutHz = 110.0,
            surroundHighCutHz = 6800.0,
            useAllPassDiffuser = true
        ),
        /** 原音忠実・タイトな定位と控えめな残響のスタジオモニター向け */
        STUDIO(
            defaultCenterGain = 0.48f,
            defaultSurroundGain = 0.44f,
            defaultSideGain = 0.36f,
            defaultLfeGain = 0.34f,
            defaultAmbience = 0.14f,
            defaultFrontWidth = 0.08f,
            lfeCutoffHz = 95.0,
            surroundLowCutHz = 140.0,
            surroundHighCutHz = 8200.0,
            useAllPassDiffuser = true
        ),
        /** 軽量・高速処理（後方互換用） */
        FAST(
            defaultCenterGain = 0.58f,
            defaultSurroundGain = 0.62f,
            defaultSideGain = 0.48f,
            defaultLfeGain = 0.42f,
            defaultAmbience = 0.18f,
            defaultFrontWidth = 0.12f,
            lfeCutoffHz = 115.0,
            surroundLowCutHz = 130.0,
            surroundHighCutHz = 7000.0,
            useAllPassDiffuser = false
        )
    }

    enum class ChannelLayout(val channelCount: Int) {
        BINAURAL_2CH(2),
        SURROUND_5_1(6),
        SURROUND_7_1(8)
    }

    companion object {
        // 5.1ch / 7.1ch 共通チャンネル順序 (Android AudioFormat.CHANNEL_OUT_5POINT1 / 7POINT1_SURROUND)
        const val CH_FL = 0
        const val CH_FR = 1
        const val CH_FC = 2
        const val CH_LFE = 3
        const val CH_BL = 4
        const val CH_BR = 5
        const val CH_SL = 6
        const val CH_SR = 7

        private const val LIMITER_THRESHOLD = 0.88f
        private const val LIMITER_HEADROOM = 0.105f
        private const val EPSILON = 1e-9f

        // 通常ステレオ向け 非対称 Haas 遅延時間 (ms)
        private const val REAR_DELAY_L_MS = 11.5f
        private const val REAR_DELAY_R_MS = 16.8f
        private const val SIDE_DELAY_L_MS = 6.2f
        private const val SIDE_DELAY_R_MS = 9.1f

        // バイノーラル強化モード向け マイクロ遅延 (ms) — ITDを壊さず頭外空間を展開
        private const val BINAURAL_REAR_DELAY_L_MS = 2.8f
        private const val BINAURAL_REAR_DELAY_R_MS = 4.2f
        private const val BINAURAL_SIDE_DELAY_L_MS = 1.6f
        private const val BINAURAL_SIDE_DELAY_R_MS = 2.3f

        // Schroeder オールパス拡散器遅延 (ms, 互いに素な比率)
        private const val AP1_L_MS = 4.31f
        private const val AP2_L_MS = 7.19f
        private const val AP1_R_MS = 5.09f
        private const val AP2_R_MS = 8.43f

        // 初期反射クロスディレイ (ms)
        private const val ER_L_MS = 23.4f
        private const val ER_R_MS = 29.7f

        fun softLimit(sample: Float): Float {
            val absVal = abs(sample)
            if (absVal <= LIMITER_THRESHOLD) return sample
            val sign = if (sample >= 0f) 1f else -1f
            val excess = (absVal - LIMITER_THRESHOLD) / LIMITER_HEADROOM
            return sign * (LIMITER_THRESHOLD + LIMITER_HEADROOM * tanh(excess.toDouble()).toFloat())
        }
    }

    private var sampleRate: Int = sampleRate.coerceAtLeast(8000)
    private var profile: Profile = profile

    @Volatile
    private var intensity: Float = 0.75f
    @Volatile
    private var ambience: Float = profile.defaultAmbience
    @Volatile
    private var bassBoost: Float = 0.5f

    // 適応型コヒーレンス推定用エンベロープ状態
    private var envAlpha: Float = 0.001f
    private var binauralEnvAlpha: Float = 0.002f
    private var meterAttackAlpha: Float = 0.02f
    private var meterReleaseAlpha: Float = 0.002f
    private var midEnergy: Float = 0f
    private var sideEnergy: Float = 0f
    private var leftEnergy: Float = 0f
    private var rightEnergy: Float = 0f

    // DSPフィルタ群
    private lateinit var lfeLr4: LinkwitzRiley4Filter
    private lateinit var lfeFastLpf: BiquadFilter
    private lateinit var frontHpfL: BiquadFilter
    private lateinit var frontHpfR: BiquadFilter
    private lateinit var centerHpf: BiquadFilter
    private lateinit var surroundHpfL: BiquadFilter
    private lateinit var surroundHpfR: BiquadFilter
    private lateinit var surroundLpfL: BiquadFilter
    private lateinit var surroundLpfR: BiquadFilter
    private lateinit var sideHpfL: BiquadFilter
    private lateinit var sideHpfR: BiquadFilter
    private lateinit var sideLpfL: BiquadFilter
    private lateinit var sideLpfR: BiquadFilter
    private lateinit var binauralCrossLpfL: BiquadFilter
    private lateinit var binauralCrossLpfR: BiquadFilter

    // バイノーラル強化モード専用フィルタ (ピンナ帯域・空気感コンター・クリーン低域保護)
    private lateinit var binauralPinnaEqL: BiquadFilter
    private lateinit var binauralPinnaEqR: BiquadFilter
    private lateinit var binauralAirShelfL: BiquadFilter
    private lateinit var binauralAirShelfR: BiquadFilter
    private lateinit var binauralSubsonicL: BiquadFilter
    private lateinit var binauralSubsonicR: BiquadFilter

    // 遅延ライン & オールパス拡散器
    private lateinit var rearDelayL: DelayLine
    private lateinit var rearDelayR: DelayLine
    private lateinit var sideDelayL: DelayLine
    private lateinit var sideDelayR: DelayLine
    private lateinit var binauralRearDelayL: DelayLine
    private lateinit var binauralRearDelayR: DelayLine
    private lateinit var binauralSideDelayL: DelayLine
    private lateinit var binauralSideDelayR: DelayLine
    private lateinit var earlyRefDelayL: DelayLine
    private lateinit var earlyRefDelayR: DelayLine
    private lateinit var allPassL1: AllPassFilter
    private lateinit var allPassL2: AllPassFilter
    private lateinit var allPassR1: AllPassFilter
    private lateinit var allPassR2: AllPassFilter

    // リアルタイム6チャンネルレベルメーター [FL, FR, C, LFE, RL, RR]
    private val channelLevels = FloatArray(6)

    init {
        configureDsp(this.sampleRate, this.profile)
    }

    fun getSampleRate(): Int = sampleRate
    fun getProfile(): Profile = profile
    fun getIntensity(): Float = intensity
    fun getAmbience(): Float = ambience
    fun getBassBoost(): Float = bassBoost

    fun setSampleRate(newSampleRate: Int) {
        val safeRate = newSampleRate.coerceAtLeast(8000)
        if (safeRate != sampleRate) {
            sampleRate = safeRate
            configureDsp(sampleRate, profile)
        }
    }

    fun setProfile(newProfile: Profile, syncAmbience: Boolean = true) {
        val changed = newProfile != profile
        profile = newProfile
        if (syncAmbience) {
            ambience = newProfile.defaultAmbience
        }
        if (changed) {
            configureDsp(sampleRate, profile)
        }
    }

    fun setIntensity(value: Float) {
        intensity = value.coerceIn(0f, 1f)
    }

    fun setAmbience(value: Float) {
        ambience = value.coerceIn(0f, 1f)
    }

    fun setBassBoost(value: Float) {
        bassBoost = value.coerceIn(0f, 1f)
    }

    fun reset() {
        midEnergy = 0f
        sideEnergy = 0f
        leftEnergy = 0f
        rightEnergy = 0f
        channelLevels.fill(0f)

        lfeLr4.reset()
        lfeFastLpf.reset()
        frontHpfL.reset()
        frontHpfR.reset()
        centerHpf.reset()
        surroundHpfL.reset()
        surroundHpfR.reset()
        surroundLpfL.reset()
        surroundLpfR.reset()
        sideHpfL.reset()
        sideHpfR.reset()
        sideLpfL.reset()
        sideLpfR.reset()
        binauralCrossLpfL.reset()
        binauralCrossLpfR.reset()

        binauralPinnaEqL.reset()
        binauralPinnaEqR.reset()
        binauralAirShelfL.reset()
        binauralAirShelfR.reset()
        binauralSubsonicL.reset()
        binauralSubsonicR.reset()

        rearDelayL.reset()
        rearDelayR.reset()
        sideDelayL.reset()
        sideDelayR.reset()
        binauralRearDelayL.reset()
        binauralRearDelayR.reset()
        binauralSideDelayL.reset()
        binauralSideDelayR.reset()
        earlyRefDelayL.reset()
        earlyRefDelayR.reset()
        allPassL1.reset()
        allPassL2.reset()
        allPassR1.reset()
        allPassR2.reset()
    }

    fun getChannelLevelsSnapshot(): FloatArray = channelLevels.copyOf()

    private fun configureDsp(rate: Int, prof: Profile) {
        envAlpha = (1.0 - exp(-1.0 / (0.020 * rate))).toFloat()
        binauralEnvAlpha = (1.0 - exp(-1.0 / (0.010 * rate))).toFloat()
        meterAttackAlpha = (1.0 - exp(-1.0 / (0.012 * rate))).toFloat()
        meterReleaseAlpha = (1.0 - exp(-1.0 / (0.140 * rate))).toFloat()

        lfeLr4 = LinkwitzRiley4Filter(BiquadFilter.Type.LOWPASS, rate, prof.lfeCutoffHz)
        lfeFastLpf = BiquadFilter(BiquadFilter.Type.LOWPASS, rate).update(prof.lfeCutoffHz, 0.7071)

        frontHpfL = BiquadFilter(BiquadFilter.Type.HIGHPASS, rate).update(30.0, 0.7071)
        frontHpfR = BiquadFilter(BiquadFilter.Type.HIGHPASS, rate).update(30.0, 0.7071)
        centerHpf = BiquadFilter(BiquadFilter.Type.HIGHPASS, rate).update(85.0, 0.7071)

        surroundHpfL = BiquadFilter(BiquadFilter.Type.HIGHPASS, rate).update(prof.surroundLowCutHz, 0.7071)
        surroundHpfR = BiquadFilter(BiquadFilter.Type.HIGHPASS, rate).update(prof.surroundLowCutHz, 0.7071)
        surroundLpfL = BiquadFilter(BiquadFilter.Type.LOWPASS, rate).update(prof.surroundHighCutHz, 0.7071)
        surroundLpfR = BiquadFilter(BiquadFilter.Type.LOWPASS, rate).update(prof.surroundHighCutHz, 0.7071)

        sideHpfL = BiquadFilter(BiquadFilter.Type.HIGHPASS, rate).update(160.0, 0.7071)
        sideHpfR = BiquadFilter(BiquadFilter.Type.HIGHPASS, rate).update(160.0, 0.7071)
        sideLpfL = BiquadFilter(BiquadFilter.Type.LOWPASS, rate).update(10500.0, 0.7071)
        sideLpfR = BiquadFilter(BiquadFilter.Type.LOWPASS, rate).update(10500.0, 0.7071)

        binauralCrossLpfL = BiquadFilter(BiquadFilter.Type.LOWPASS, rate).update(700.0, 0.7071)
        binauralCrossLpfR = BiquadFilter(BiquadFilter.Type.LOWPASS, rate).update(700.0, 0.7071)

        // バイノーラル録音向け ピンナ定位コンター (6.5kHz +1.8dB) + 空気感シェルフ (10.5kHz +1.2dB)
        binauralPinnaEqL = BiquadFilter(BiquadFilter.Type.PEAKING, rate).update(6500.0, 0.9, 1.8)
        binauralPinnaEqR = BiquadFilter(BiquadFilter.Type.PEAKING, rate).update(6500.0, 0.9, 1.8)
        binauralAirShelfL = BiquadFilter(BiquadFilter.Type.HIGHSHELF, rate).update(10500.0, 0.7071, 1.2)
        binauralAirShelfR = BiquadFilter(BiquadFilter.Type.HIGHSHELF, rate).update(10500.0, 0.7071, 1.2)
        binauralSubsonicL = BiquadFilter(BiquadFilter.Type.HIGHPASS, rate).update(22.0, 0.7071)
        binauralSubsonicR = BiquadFilter(BiquadFilter.Type.HIGHPASS, rate).update(22.0, 0.7071)

        rearDelayL = DelayLine(msToSamples(REAR_DELAY_L_MS, rate))
        rearDelayR = DelayLine(msToSamples(REAR_DELAY_R_MS, rate))
        sideDelayL = DelayLine(msToSamples(SIDE_DELAY_L_MS, rate))
        sideDelayR = DelayLine(msToSamples(SIDE_DELAY_R_MS, rate))
        binauralRearDelayL = DelayLine(msToSamples(BINAURAL_REAR_DELAY_L_MS, rate))
        binauralRearDelayR = DelayLine(msToSamples(BINAURAL_REAR_DELAY_R_MS, rate))
        binauralSideDelayL = DelayLine(msToSamples(BINAURAL_SIDE_DELAY_L_MS, rate))
        binauralSideDelayR = DelayLine(msToSamples(BINAURAL_SIDE_DELAY_R_MS, rate))
        earlyRefDelayL = DelayLine(msToSamples(ER_L_MS, rate))
        earlyRefDelayR = DelayLine(msToSamples(ER_R_MS, rate))

        allPassL1 = AllPassFilter(msToSamples(AP1_L_MS, rate), 0.56f)
        allPassL2 = AllPassFilter(msToSamples(AP2_L_MS, rate), -0.48f)
        allPassR1 = AllPassFilter(msToSamples(AP1_R_MS, rate), -0.54f)
        allPassR2 = AllPassFilter(msToSamples(AP2_R_MS, rate), 0.50f)

        midEnergy = 0f
        sideEnergy = 0f
        leftEnergy = 0f
        rightEnergy = 0f
        channelLevels.fill(0f)
    }

    private fun msToSamples(ms: Float, rate: Int): Int {
        return (ms * rate / 1000f).toInt().coerceAtLeast(1)
    }

    fun processInterleaved(
        stereoInput: FloatArray,
        output: FloatArray,
        frameCount: Int,
        layout: ChannelLayout
    ) {
        when (layout) {
            ChannelLayout.BINAURAL_2CH -> processBinauralBlock(stereoInput, output, frameCount)
            ChannelLayout.SURROUND_5_1 -> {
                if (profile == Profile.BINAURAL_ENHANCED) {
                    process51BinauralEnhancedBlock(stereoInput, output, frameCount)
                } else {
                    process51Block(stereoInput, output, frameCount)
                }
            }
            ChannelLayout.SURROUND_7_1 -> {
                if (profile == Profile.BINAURAL_ENHANCED) {
                    process71BinauralEnhancedBlock(stereoInput, output, frameCount)
                } else {
                    process71Block(stereoInput, output, frameCount)
                }
            }
        }
    }

    /**
     * バイノーラル録音向け 強化5.1ch空間化パイプライン
     *
     * ダミーヘッド録音特有の ITD/ILD とトランジェント鮮鋭度を保護しつつ、
     * ILD方向性＋低コヒーレンス拡散成分を Android Spatializer 用の5.1ch音場へ展開する。
     */
    private fun process51BinauralEnhancedBlock(
        stereoInput: FloatArray,
        output: FloatArray,
        frameCount: Int
    ) {
        val prof = profile
        val curIntensity = intensity
        val curAmbience = ambience
        val curBassScale = 0.40f + bassBoost * 0.90f

        val contourMix = 0.65f * curIntensity
        val baseCenterGain = prof.defaultCenterGain * (0.45f + 0.55f * curIntensity)
        val baseSurroundGain = prof.defaultSurroundGain * (0.40f + 0.60f * curIntensity) * (0.65f + 0.70f * curAmbience)
        val baseLfeGain = prof.defaultLfeGain * curBassScale

        val alpha = binauralEnvAlpha
        var mE = midEnergy
        var sE = sideEnergy
        var lE = leftEnergy
        var rE = rightEnergy

        for (i in 0 until frameCount) {
            val inIdx = i * 2
            val rawL = binauralSubsonicL.process(stereoInput[inIdx])
            val rawR = binauralSubsonicR.process(stereoInput[inIdx + 1])

            // 1. 位相整合ピンナ存在感 & 空気感コンター補正（バイノーラル定位の手掛かりを鮮明化）
            val shapedL = binauralAirShelfL.process(binauralPinnaEqL.process(rawL))
            val shapedR = binauralAirShelfR.process(binauralPinnaEqR.process(rawR))
            val left = rawL + (shapedL - rawL) * contourMix
            val right = rawR + (shapedR - rawR) * contourMix

            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f

            // 2. 高速エンベロープによる ILD(左右バイアス) & 両耳間コヒーレンス解析
            mE += alpha * (mid * mid - mE)
            sE += alpha * (side * side - sE)
            lE += alpha * (left * left - lE)
            rE += alpha * (right * right - rE)

            val coherence = ((mE - sE) / (mE + sE + EPSILON)).coerceIn(-1f, 1f)
            val panBias = ((lE - rE) / (lE + rE + EPSILON)).coerceIn(-1f, 1f)

            // 強い正面コヒーレンス成分のみ控えめにセンターへアンカー（耳元定位の引き戻しを防止）
            val centerGate = ((coherence - 0.25f) / 0.75f).coerceIn(0f, 1f)
            val centerClean = centerHpf.process(mid)
            val center = centerClean * baseCenterGain * centerGate

            // 3. フロントL/R: 原音の ITD/ILD を最優先で保持し、センター減算を最小限に留める
            val frontCancel = center * 0.18f
            val frontL = left - frontCancel
            val frontR = right - frontCancel

            // 4. LFE: 80Hz以下の超低域のみクリーンに補強（低域のステレオITDを濁らせない）
            val lfe = lfeLr4.process(mid) * baseLfeGain

            // 5. ILD方向性連動 + ゼロスミア・マイクロ遅延サラウンド展開
            // 左耳優位なら左リアへ、右耳優位なら右リアへ自然に回り込ませ、逆側へのクロストークを遮断
            val leftPresence = (0.5f + panBias * 0.5f).coerceIn(0.05f, 1.0f)
            val rightPresence = (0.5f - panBias * 0.5f).coerceIn(0.05f, 1.0f)
            val diffuseFactor = (1.0f - coherence.coerceAtLeast(0f) * 0.65f).coerceIn(0.25f, 1.15f)

            // 差分成分 + 側方固有成分を帯域整形（オールパス位相拡散は使わず鮮鋭さを維持）
            val lateralL = (left - mid * 0.72f) * leftPresence + side * 0.25f * leftPresence
            val lateralR = (right - mid * 0.72f) * rightPresence - side * 0.25f * rightPresence

            val bandRearL = surroundLpfL.process(surroundHpfL.process(lateralL))
            val bandRearR = surroundLpfR.process(surroundHpfR.process(lateralR))

            val rearL = binauralRearDelayL.process(bandRearL) * baseSurroundGain * diffuseFactor
            val rearR = binauralRearDelayR.process(bandRearR) * baseSurroundGain * diffuseFactor

            val outFl = softLimit(frontL)
            val outFr = softLimit(frontR)
            val outFc = softLimit(center)
            val outLfe = softLimit(lfe)
            val outRl = softLimit(rearL)
            val outRr = softLimit(rearR)

            val outIdx = i * 6
            output[outIdx + CH_FL] = outFl
            output[outIdx + CH_FR] = outFr
            output[outIdx + CH_FC] = outFc
            output[outIdx + CH_LFE] = outLfe
            output[outIdx + CH_BL] = outRl
            output[outIdx + CH_BR] = outRr

            if ((i and 3) == 0) {
                updateMeter(CH_FL, abs(outFl))
                updateMeter(CH_FR, abs(outFr))
                updateMeter(CH_FC, abs(outFc))
                updateMeter(CH_LFE, abs(outLfe))
                updateMeter(CH_BL, abs(outRl))
                updateMeter(CH_BR, abs(outRr))
            }
        }

        midEnergy = mE
        sideEnergy = sE
        leftEnergy = lE
        rightEnergy = rE
    }

    /**
     * バイノーラル録音向け 強化7.1ch空間化パイプライン
     * 耳横の SL/SR へ極小遅延で側方定位を展開し、BL/BR へ後方空間アンビエンスを配置。
     */
    private fun process71BinauralEnhancedBlock(
        stereoInput: FloatArray,
        output: FloatArray,
        frameCount: Int
    ) {
        val prof = profile
        val curIntensity = intensity
        val curAmbience = ambience
        val curBassScale = 0.40f + bassBoost * 0.90f

        val contourMix = 0.65f * curIntensity
        val baseCenterGain = prof.defaultCenterGain * (0.45f + 0.55f * curIntensity)
        val baseSideGain = prof.defaultSideGain * (0.45f + 0.55f * curIntensity)
        val baseRearGain = prof.defaultSurroundGain * 0.72f * (0.40f + 0.60f * curIntensity) * (0.65f + 0.70f * curAmbience)
        val baseLfeGain = prof.defaultLfeGain * curBassScale

        val alpha = binauralEnvAlpha
        var mE = midEnergy
        var sE = sideEnergy
        var lE = leftEnergy
        var rE = rightEnergy

        for (i in 0 until frameCount) {
            val inIdx = i * 2
            val rawL = binauralSubsonicL.process(stereoInput[inIdx])
            val rawR = binauralSubsonicR.process(stereoInput[inIdx + 1])

            val shapedL = binauralAirShelfL.process(binauralPinnaEqL.process(rawL))
            val shapedR = binauralAirShelfR.process(binauralPinnaEqR.process(rawR))
            val left = rawL + (shapedL - rawL) * contourMix
            val right = rawR + (shapedR - rawR) * contourMix

            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f

            mE += alpha * (mid * mid - mE)
            sE += alpha * (side * side - sE)
            lE += alpha * (left * left - lE)
            rE += alpha * (right * right - rE)

            val coherence = ((mE - sE) / (mE + sE + EPSILON)).coerceIn(-1f, 1f)
            val panBias = ((lE - rE) / (lE + rE + EPSILON)).coerceIn(-1f, 1f)

            val centerGate = ((coherence - 0.25f) / 0.75f).coerceIn(0f, 1f)
            val center = centerHpf.process(mid) * baseCenterGain * centerGate

            val frontCancel = center * 0.18f
            val frontL = left - frontCancel
            val frontR = right - frontCancel
            val lfe = lfeLr4.process(mid) * baseLfeGain

            val leftPresence = (0.5f + panBias * 0.5f).coerceIn(0.05f, 1.0f)
            val rightPresence = (0.5f - panBias * 0.5f).coerceIn(0.05f, 1.0f)
            val diffuseFactor = (1.0f - coherence.coerceAtLeast(0f) * 0.65f).coerceIn(0.25f, 1.15f)

            // 側方 SL/SR: 耳横の近接バイノーラル定位を極小遅延で再現
            val sideRawL = sideLpfL.process(sideHpfL.process((left - mid * 0.78f) * leftPresence))
            val sideRawR = sideLpfR.process(sideHpfR.process((right - mid * 0.78f) * rightPresence))
            val sideL = binauralSideDelayL.process(sideRawL) * baseSideGain * diffuseFactor
            val sideR = binauralSideDelayR.process(sideRawR) * baseSideGain * diffuseFactor

            // 後方 BL/BR: 低コヒーレンス空間成分を後方へ配置
            val rearRawL = surroundLpfL.process(surroundHpfL.process(side * 0.80f * leftPresence))
            val rearRawR = surroundLpfR.process(surroundHpfR.process(-side * 0.80f * rightPresence))
            val rearL = binauralRearDelayL.process(rearRawL) * baseRearGain * diffuseFactor
            val rearR = binauralRearDelayR.process(rearRawR) * baseRearGain * diffuseFactor

            val outFl = softLimit(frontL)
            val outFr = softLimit(frontR)
            val outFc = softLimit(center)
            val outLfe = softLimit(lfe)
            val outBl = softLimit(rearL)
            val outBr = softLimit(rearR)
            val outSl = softLimit(sideL)
            val outSr = softLimit(sideR)

            val outIdx = i * 8
            output[outIdx + CH_FL] = outFl
            output[outIdx + CH_FR] = outFr
            output[outIdx + CH_FC] = outFc
            output[outIdx + CH_LFE] = outLfe
            output[outIdx + CH_BL] = outBl
            output[outIdx + CH_BR] = outBr
            output[outIdx + CH_SL] = outSl
            output[outIdx + CH_SR] = outSr

            if ((i and 3) == 0) {
                updateMeter(CH_FL, abs(outFl))
                updateMeter(CH_FR, abs(outFr))
                updateMeter(CH_FC, abs(outFc))
                updateMeter(CH_LFE, abs(outLfe))
                updateMeter(CH_BL, (abs(outBl) + abs(outSl)) * 0.65f)
                updateMeter(CH_BR, (abs(outBr) + abs(outSr)) * 0.65f)
            }
        }

        midEnergy = mE
        sideEnergy = sE
        leftEnergy = lE
        rightEnergy = rE
    }

    /**
     * 標準 5.1ch ステレオ → 5.1ch 処理本体
     */
    private fun process51Block(stereoInput: FloatArray, output: FloatArray, frameCount: Int) {
        val prof = profile
        val curIntensity = intensity
        val curAmbience = ambience
        val curBassScale = 0.45f + bassBoost * 1.10f
        val useDiffuser = prof.useAllPassDiffuser

        val baseCenterGain = prof.defaultCenterGain * (0.55f + 0.45f * curIntensity)
        val baseSurroundGain = prof.defaultSurroundGain * curIntensity
        val baseLfeGain = prof.defaultLfeGain * curBassScale
        val frontWidthBoost = prof.defaultFrontWidth * curIntensity
        val reflectionMix = curAmbience * 0.32f * curIntensity

        val alpha = envAlpha
        var mE = midEnergy
        var sE = sideEnergy
        var lE = leftEnergy
        var rE = rightEnergy

        for (i in 0 until frameCount) {
            val inIdx = i * 2
            val left = stereoInput[inIdx]
            val right = stereoInput[inIdx + 1]

            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f

            mE += alpha * (mid * mid - mE)
            sE += alpha * (side * side - sE)
            lE += alpha * (left * left - lE)
            rE += alpha * (right * right - rE)

            val coherence = ((mE - sE) / (mE + sE + EPSILON)).coerceIn(-1f, 1f)
            val centerSteering = ((coherence + 0.20f) / 1.20f).coerceIn(0.15f, 1f)
            val surroundSteering = (1.0f - coherence.coerceAtLeast(0f) * 0.45f).coerceIn(0.45f, 1.15f)
            val panBias = ((lE - rE) / (lE + rE + EPSILON)).coerceIn(-1f, 1f)

            val centerClean = centerHpf.process(mid)
            val center = centerClean * baseCenterGain * centerSteering

            val frontCancel = center * 0.52f
            val frontL = frontHpfL.process(left) - frontCancel + side * frontWidthBoost
            val frontR = frontHpfR.process(right) - frontCancel - side * frontWidthBoost

            val lfeFiltered = if (useDiffuser) lfeLr4.process(mid) else lfeFastLpf.process(mid)
            val lfe = lfeFiltered * baseLfeGain

            val leftBiasGain = (1.0f + panBias * 0.25f).coerceIn(0.75f, 1.25f)
            val rightBiasGain = (1.0f - panBias * 0.25f).coerceIn(0.75f, 1.25f)

            val rawSurrL = side * 0.90f * leftBiasGain
            val rawSurrR = -side * 0.90f * rightBiasGain

            val bandSurrL = surroundLpfL.process(surroundHpfL.process(rawSurrL))
            val bandSurrR = surroundLpfR.process(surroundHpfR.process(rawSurrR))

            val delayedL = rearDelayL.process(bandSurrL)
            val delayedR = rearDelayR.process(bandSurrR)

            val diffusedL: Float
            val diffusedR: Float
            if (useDiffuser) {
                val apL = allPassL2.process(allPassL1.process(delayedL))
                val apR = allPassR2.process(allPassR1.process(delayedR))
                val erL = earlyRefDelayL.process(apR + centerClean * 0.14f)
                val erR = earlyRefDelayR.process(apL + centerClean * 0.14f)
                diffusedL = apL + erL * reflectionMix
                diffusedR = apR + erR * reflectionMix
            } else {
                diffusedL = delayedL
                diffusedR = delayedR
            }

            val rearL = diffusedL * baseSurroundGain * surroundSteering
            val rearR = diffusedR * baseSurroundGain * surroundSteering

            val outFl = softLimit(frontL)
            val outFr = softLimit(frontR)
            val outFc = softLimit(center)
            val outLfe = softLimit(lfe)
            val outRl = softLimit(rearL)
            val outRr = softLimit(rearR)

            val outIdx = i * 6
            output[outIdx + CH_FL] = outFl
            output[outIdx + CH_FR] = outFr
            output[outIdx + CH_FC] = outFc
            output[outIdx + CH_LFE] = outLfe
            output[outIdx + CH_BL] = outRl
            output[outIdx + CH_BR] = outRr

            if ((i and 3) == 0) {
                updateMeter(CH_FL, abs(outFl))
                updateMeter(CH_FR, abs(outFr))
                updateMeter(CH_FC, abs(outFc))
                updateMeter(CH_LFE, abs(outLfe))
                updateMeter(CH_BL, abs(outRl))
                updateMeter(CH_BR, abs(outRr))
            }
        }

        midEnergy = mE
        sideEnergy = sE
        leftEnergy = lE
        rightEnergy = rE
    }

    /**
     * 標準 7.1ch ステレオ → 7.1ch (FL, FR, C, LFE, BL, BR, SL, SR) 処理本体
     */
    private fun process71Block(stereoInput: FloatArray, output: FloatArray, frameCount: Int) {
        val prof = profile
        val curIntensity = intensity
        val curAmbience = ambience
        val curBassScale = 0.45f + bassBoost * 1.10f
        val useDiffuser = prof.useAllPassDiffuser

        val baseCenterGain = prof.defaultCenterGain * (0.55f + 0.45f * curIntensity)
        val baseRearGain = prof.defaultSurroundGain * 0.82f * curIntensity
        val baseSideGain = prof.defaultSideGain * curIntensity
        val baseLfeGain = prof.defaultLfeGain * curBassScale
        val frontWidthBoost = prof.defaultFrontWidth * curIntensity
        val reflectionMix = curAmbience * 0.35f * curIntensity

        val alpha = envAlpha
        var mE = midEnergy
        var sE = sideEnergy
        var lE = leftEnergy
        var rE = rightEnergy

        for (i in 0 until frameCount) {
            val inIdx = i * 2
            val left = stereoInput[inIdx]
            val right = stereoInput[inIdx + 1]

            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f

            mE += alpha * (mid * mid - mE)
            sE += alpha * (side * side - sE)
            lE += alpha * (left * left - lE)
            rE += alpha * (right * right - rE)

            val coherence = ((mE - sE) / (mE + sE + EPSILON)).coerceIn(-1f, 1f)
            val centerSteering = ((coherence + 0.20f) / 1.20f).coerceIn(0.15f, 1f)
            val surroundSteering = (1.0f - coherence.coerceAtLeast(0f) * 0.45f).coerceIn(0.45f, 1.15f)
            val panBias = ((lE - rE) / (lE + rE + EPSILON)).coerceIn(-1f, 1f)

            val centerClean = centerHpf.process(mid)
            val center = centerClean * baseCenterGain * centerSteering

            val frontCancel = center * 0.50f
            val frontL = frontHpfL.process(left) - frontCancel + side * frontWidthBoost
            val frontR = frontHpfR.process(right) - frontCancel - side * frontWidthBoost

            val lfe = lfeLr4.process(mid) * baseLfeGain

            val leftBias = (1.0f + panBias * 0.35f).coerceIn(0.65f, 1.35f)
            val rightBias = (1.0f - panBias * 0.35f).coerceIn(0.65f, 1.35f)
            val sideRawL = sideLpfL.process(sideHpfL.process(side * 0.78f * leftBias + (left - mid) * 0.22f))
            val sideRawR = sideLpfR.process(sideHpfR.process(-side * 0.78f * rightBias + (right - mid) * 0.22f))
            val sideL = sideDelayL.process(sideRawL) * baseSideGain * surroundSteering
            val sideR = sideDelayR.process(sideRawR) * baseSideGain * surroundSteering

            val bandRearL = surroundLpfL.process(surroundHpfL.process(side * 0.85f))
            val bandRearR = surroundLpfR.process(surroundHpfR.process(-side * 0.85f))
            val delayedRearL = rearDelayL.process(bandRearL)
            val delayedRearR = rearDelayR.process(bandRearR)

            val rearDiffL = if (useDiffuser) {
                val ap = allPassL2.process(allPassL1.process(delayedRearL))
                ap + earlyRefDelayL.process(ap + centerClean * 0.12f) * reflectionMix
            } else delayedRearL

            val rearDiffR = if (useDiffuser) {
                val ap = allPassR2.process(allPassR1.process(delayedRearR))
                ap + earlyRefDelayR.process(ap + centerClean * 0.12f) * reflectionMix
            } else delayedRearR

            val rearL = rearDiffL * baseRearGain * surroundSteering
            val rearR = rearDiffR * baseRearGain * surroundSteering

            val outFl = softLimit(frontL)
            val outFr = softLimit(frontR)
            val outFc = softLimit(center)
            val outLfe = softLimit(lfe)
            val outBl = softLimit(rearL)
            val outBr = softLimit(rearR)
            val outSl = softLimit(sideL)
            val outSr = softLimit(sideR)

            val outIdx = i * 8
            output[outIdx + CH_FL] = outFl
            output[outIdx + CH_FR] = outFr
            output[outIdx + CH_FC] = outFc
            output[outIdx + CH_LFE] = outLfe
            output[outIdx + CH_BL] = outBl
            output[outIdx + CH_BR] = outBr
            output[outIdx + CH_SL] = outSl
            output[outIdx + CH_SR] = outSr

            if ((i and 3) == 0) {
                updateMeter(CH_FL, abs(outFl))
                updateMeter(CH_FR, abs(outFr))
                updateMeter(CH_FC, abs(outFc))
                updateMeter(CH_LFE, abs(outLfe))
                updateMeter(CH_BL, (abs(outBl) + abs(outSl)) * 0.65f)
                updateMeter(CH_BR, (abs(outBr) + abs(outSr)) * 0.65f)
            }
        }

        midEnergy = mE
        sideEnergy = sE
        leftEnergy = lE
        rightEnergy = rE
    }

    /**
     * 2ch バイノーラル拡張（後方互換用）
     */
    private fun processBinauralBlock(stereoInput: FloatArray, output: FloatArray, frameCount: Int) {
        val curIntensity = intensity
        val curAmbience = ambience
        val widthGain = 1.0f + 0.35f * curIntensity
        val crossfeedGain = 0.16f * curIntensity
        val ambientMix = 0.18f * curAmbience * curIntensity

        for (i in 0 until frameCount) {
            val left = stereoInput[i * 2]
            val right = stereoInput[i * 2 + 1]

            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f * widthGain

            val crossToL = binauralCrossLpfL.process(right) * crossfeedGain
            val crossToR = binauralCrossLpfR.process(left) * crossfeedGain

            val diffL = allPassL1.process(rearDelayL.process(side))
            val diffR = allPassR1.process(rearDelayR.process(-side))

            val outL = softLimit((mid + side) * 0.90f + crossToL + diffL * ambientMix)
            val outR = softLimit((mid - side) * 0.90f + crossToR + diffR * ambientMix)

            output[i * 2] = outL
            output[i * 2 + 1] = outR

            if ((i and 3) == 0) {
                updateMeter(CH_FL, abs(outL))
                updateMeter(CH_FR, abs(outR))
                updateMeter(CH_FC, abs(mid) * 0.7f)
                updateMeter(CH_LFE, abs(lfeFastLpf.process(mid)) * 0.6f)
                updateMeter(CH_BL, abs(diffL) * ambientMix * 2f)
                updateMeter(CH_BR, abs(diffR) * ambientMix * 2f)
            }
        }
    }

    private fun updateMeter(channel: Int, level: Float) {
        val prev = channelLevels[channel]
        val clamped = sqrt(level.coerceIn(0f, 1f))
        val coeff = if (clamped > prev) meterAttackAlpha * 4f else meterReleaseAlpha * 4f
        channelLevels[channel] = (prev + coeff.coerceAtMost(1f) * (clamped - prev)).coerceIn(0f, 1f)
    }

    private class DelayLine(delaySamples: Int) {
        private val buffer = FloatArray(delaySamples.coerceAtLeast(1))
        private var writeIndex = 0

        fun process(input: Float): Float {
            val delayed = buffer[writeIndex]
            buffer[writeIndex] = input
            writeIndex++
            if (writeIndex >= buffer.size) writeIndex = 0
            return delayed
        }

        fun reset() {
            buffer.fill(0f)
            writeIndex = 0
        }
    }

    private class AllPassFilter(delaySamples: Int, private val gain: Float) {
        private val buffer = FloatArray(delaySamples.coerceAtLeast(1))
        private var index = 0

        fun process(input: Float): Float {
            val buffered = buffer[index]
            val v = input + buffered * gain
            buffer[index] = v
            index++
            if (index >= buffer.size) index = 0
            return buffered - v * gain
        }

        fun reset() {
            buffer.fill(0f)
            index = 0
        }
    }
}
