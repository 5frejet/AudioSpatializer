package com.example.audiospatializer.audio

import com.example.audiospatializer.BiquadFilter
import com.example.audiospatializer.LinkwitzRiley4Filter
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 次世代 空間オーディオ アップミックス DSP エンジン (Pure Kotlin / Zero Android Dependencies)
 *
 * 従来実装の課題（IIR並列分割によるチャンク境界ノイズ、センター二重加算による音圧破綻、
 * フィルタ無しLFEによる中域混入、無遅延・無デコリレーションなリアによる頭内定位）を全面解消し、
 * Android Spatializer API (HRTF + Head Tracking) に最適化されたマルチチャンネル音場を生成する。
 *
 * 主なアルゴリズム構成:
 * 1. 適応型 Mid-Side コヒーレンス解析 (Active Matrix Steering)
 *    - 平滑化エネルギーエンベロープからチャンネル間相関 γ ∈ [-1, 1] を推定
 *    - 相関が高い成分（ボーカル・台詞）をセンターへ抽出し、フロントL/Rからエネルギー補償減算
 * 2. 4次 Linkwitz-Riley (24 dB/oct) バス管理
 *    - LFE を急峻な 105〜110Hz ローパスで分離し、中低域の濁りを完全排除
 *    - センターは 85Hz ハイパス、フロントは 30Hz サブソニックフィルタでヘッドルームを確保
 * 3. サラウンド帯域制限 + 非対称 Haas 遅延 + 2段 Schroeder オールパス位相デコリレーション
 *    - サラウンド帯域を 120Hz〜7.5kHz に整形（Dolby Pro Logic II 音響特性）
 *    - 左右非対称の先行音遅延 (11.5ms / 16.8ms) でコムフィルタ干渉を回避しつつ後方定位を形成
 *    - 互いに素な遅延長・逆極性フィードバックのオールパス拡散器で左右サラウンドの相関を低減し、
 *      Spatializer HRTF 再生時の自然な頭外定位・包囲感を実現
 * 4. 透過型 tanh ソフトリミッター
 *    - -1.1dBFS 以上を滑らかに圧縮し、音圧の高い現代音源でもデジタルクリップを防止
 */
class SpatialUpmixEngine(
    sampleRate: Int = 48000,
    profile: Profile = Profile.IMMERSIVE
) {

    /**
     * 空間音響プロファイル
     */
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
        /** 軽量・高速処理（2次LPF + 非対称Haas遅延 + ソフトリミッター） */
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

        // 非対称 Haas 遅延時間 (ms)
        private const val REAR_DELAY_L_MS = 11.5f
        private const val REAR_DELAY_R_MS = 16.8f
        private const val SIDE_DELAY_L_MS = 6.2f
        private const val SIDE_DELAY_R_MS = 9.1f

        // Schroeder オールパス拡散器遅延 (ms, 互いに素な比率)
        private const val AP1_L_MS = 4.31f
        private const val AP2_L_MS = 7.19f
        private const val AP1_R_MS = 5.09f
        private const val AP2_R_MS = 8.43f

        // 初期反射クロスディレイ (ms)
        private const val ER_L_MS = 23.4f
        private const val ER_R_MS = 29.7f

        /**
         * 透過型 tanh ソフトリミッター
         * threshold 以下は完全線形、以上は漸近的に 0.985 へソフトクリップ
         */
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

    // ユーザー調整可能パラメータ (0.0 .. 1.0)
    @Volatile
    private var intensity: Float = 0.75f
    @Volatile
    private var ambience: Float = profile.defaultAmbience
    @Volatile
    private var bassBoost: Float = 0.5f

    // 適応型コヒーレンス推定用エンベロープ状態
    private var envAlpha: Float = 0.001f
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

    // 遅延ライン & オールパス拡散器
    private lateinit var rearDelayL: DelayLine
    private lateinit var rearDelayR: DelayLine
    private lateinit var sideDelayL: DelayLine
    private lateinit var sideDelayR: DelayLine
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

        rearDelayL.reset()
        rearDelayR.reset()
        sideDelayL.reset()
        sideDelayR.reset()
        earlyRefDelayL.reset()
        earlyRefDelayR.reset()
        allPassL1.reset()
        allPassL2.reset()
        allPassR1.reset()
        allPassR2.reset()
    }

    /**
     * 現在の6チャンネル実効値レベル [FL, FR, C, LFE, RL, RR] (0.0..1.0) をコピーして返す
     */
    fun getChannelLevelsSnapshot(): FloatArray {
        return channelLevels.copyOf()
    }

    private fun configureDsp(rate: Int, prof: Profile) {
        // 20ms エンベロープ平滑化時定数
        envAlpha = (1.0 - exp(-1.0 / (0.020 * rate))).toFloat()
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
        sideLpfL = BiquadFilter(BiquadFilter.Type.LOWPASS, rate).update(8500.0, 0.7071)
        sideLpfR = BiquadFilter(BiquadFilter.Type.LOWPASS, rate).update(8500.0, 0.7071)

        binauralCrossLpfL = BiquadFilter(BiquadFilter.Type.LOWPASS, rate).update(700.0, 0.7071)
        binauralCrossLpfR = BiquadFilter(BiquadFilter.Type.LOWPASS, rate).update(700.0, 0.7071)

        rearDelayL = DelayLine(msToSamples(REAR_DELAY_L_MS, rate))
        rearDelayR = DelayLine(msToSamples(REAR_DELAY_R_MS, rate))
        sideDelayL = DelayLine(msToSamples(SIDE_DELAY_L_MS, rate))
        sideDelayR = DelayLine(msToSamples(SIDE_DELAY_R_MS, rate))
        earlyRefDelayL = DelayLine(msToSamples(ER_L_MS, rate))
        earlyRefDelayR = DelayLine(msToSamples(ER_R_MS, rate))

        // 逆極性のオールパス拡散器ペアで左右サラウンドの位相を直交化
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

    /**
     * ステレオインターリーブ配列をマルチチャンネル出力へゼロアロケーション処理
     *
     * @param stereoInput ステレオ入力 [L0, R0, L1, R1, ...]
     * @param output 出力バッファ (サイズ >= frameCount * layout.channelCount)
     * @param frameCount 処理フレーム数
     * @param layout 出力チャンネル構成 (2ch / 5.1ch / 7.1ch)
     */
    fun processInterleaved(
        stereoInput: FloatArray,
        output: FloatArray,
        frameCount: Int,
        layout: ChannelLayout
    ) {
        when (layout) {
            ChannelLayout.BINAURAL_2CH -> processBinauralBlock(stereoInput, output, frameCount)
            ChannelLayout.SURROUND_5_1 -> process51Block(stereoInput, output, frameCount)
            ChannelLayout.SURROUND_7_1 -> process71Block(stereoInput, output, frameCount)
        }
    }

    /**
     * 5.1ch ステレオ → 5.1ch 処理本体
     */
    private fun process51Block(stereoInput: FloatArray, output: FloatArray, frameCount: Int) {
        val prof = profile
        val curIntensity = intensity
        val curAmbience = ambience
        val curBassScale = 0.45f + bassBoost * 1.10f // 0.45x .. 1.55x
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

            // 1. 適応型エネルギー & コヒーレンス推定
            mE += alpha * (mid * mid - mE)
            sE += alpha * (side * side - sE)
            lE += alpha * (left * left - lE)
            rE += alpha * (right * right - rE)

            val coherence = ((mE - sE) / (mE + sE + EPSILON)).coerceIn(-1f, 1f)
            // 相関が高いほどセンター定位を強化（ボーカル/モノラル保護）
            val centerSteering = ((coherence + 0.20f) / 1.20f).coerceIn(0.15f, 1f)
            // 相関が低い（ステレオ広がりが大きい）ほどサラウンドを拡張
            val surroundSteering = (1.0f - coherence.coerceAtLeast(0f) * 0.45f).coerceIn(0.45f, 1.15f)
            // 左右パンバイアス (-1..+1)
            val panBias = ((lE - rE) / (lE + rE + EPSILON)).coerceIn(-1f, 1f)

            // 2. センター抽出（85Hz HPFで低域濁り防止）
            val centerClean = centerHpf.process(mid)
            val center = centerClean * baseCenterGain * centerSteering

            // 3. フロントL/R（センター抽出分のエネルギーを補償減算して音圧過多を防止）
            val frontCancel = center * 0.52f
            val frontL = frontHpfL.process(left) - frontCancel + side * frontWidthBoost
            val frontR = frontHpfR.process(right) - frontCancel - side * frontWidthBoost

            // 4. LFE抽出（通常は4次LR4 24dB/oct、FASTは2次Butterworth LPF）
            val lfeFiltered = if (useDiffuser) lfeLr4.process(mid) else lfeFastLpf.process(mid)
            val lfe = lfeFiltered * baseLfeGain

            // 5. サラウンド信号生成（アンビエント/差分成分ベース、純粋モノラルではリーク最小化）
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
                // 初期反射（クロスチャンネル拡散でホール感・頭外定位を強化）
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

            // 6. ソフトリミッター & 書き込み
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

            // 7. リアルタイムメーター更新（4フレーム間引きで負荷最小化）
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
     * 7.1ch ステレオ → 7.1ch (FL, FR, C, LFE, BL, BR, SL, SR) 処理本体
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

            // サイドチャンネル: 側方パン成分 + 中高域帯域制限 + 短めの非対称遅延
            val leftBias = (1.0f + panBias * 0.35f).coerceIn(0.65f, 1.35f)
            val rightBias = (1.0f - panBias * 0.35f).coerceIn(0.65f, 1.35f)
            val sideRawL = sideLpfL.process(sideHpfL.process(side * 0.78f * leftBias + (left - mid) * 0.22f))
            val sideRawR = sideLpfR.process(sideHpfR.process(-side * 0.78f * rightBias + (right - mid) * 0.22f))
            val sideL = sideDelayL.process(sideRawL) * baseSideGain * surroundSteering
            val sideR = sideDelayR.process(sideRawR) * baseSideGain * surroundSteering

            // リアチャンネル: より深い遅延 + オールパス拡散 + 初期反射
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
     * 2ch バイノーラル拡張（ヘッドホン向けクロスフィード + 初期反射 + 空間幅拡張）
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

            // 頭部シャドウイングを模擬したローパス・クロスフィード
            val crossToL = binauralCrossLpfL.process(right) * crossfeedGain
            val crossToR = binauralCrossLpfR.process(left) * crossfeedGain

            // 拡散アンビエンス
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

    /**
     * 固定長リングバッファ遅延ライン（ゼロアロケーション）
     */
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

    /**
     * Schroeder 1次オールパス拡散フィルタ
     * 振幅特性は全周波数で完全にフラット (|H(e^jω)| = 1) のまま位相を拡散する。
     */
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
