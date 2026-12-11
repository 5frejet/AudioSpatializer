package com.example.audiospatializer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Biquadフィルタ（双二次フィルタ）実装
 *
 * IIR（無限インパルス応答）フィルタ。Direct Form II Transposed 形式で
 * 数値的安定性を確保し、LFEクロスオーバー、帯域制限、位相デコリレーション（All-Pass）、
 * トーン補正（Shelf / Peaking）に利用する。
 *
 * 参考: Audio EQ Cookbook by Robert Bristow-Johnson
 */
class BiquadFilter(private val type: Type, private var sampleRate: Int) {

    enum class Type {
        LOWPASS,
        HIGHPASS,
        BANDPASS,
        ALLPASS,
        LOWSHELF,
        HIGHSHELF,
        PEAKING
    }

    // Direct Form II Transposed 係数
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0

    // 左右独立の状態変数
    private var z1L = 0.0
    private var z2L = 0.0
    private var z1R = 0.0
    private var z2R = 0.0

    private var lastCutoffHz = 1000.0
    private var lastQ = 0.7071067811865476
    private var lastGainDb = 0.0

    fun setSampleRate(newSampleRate: Int): BiquadFilter {
        if (newSampleRate > 0 && newSampleRate != sampleRate) {
            sampleRate = newSampleRate
            update(lastCutoffHz, lastQ, lastGainDb)
        }
        return this
    }

    fun reset() {
        z1L = 0.0
        z2L = 0.0
        z1R = 0.0
        z2R = 0.0
    }

    /**
     * フィルタ係数を更新
     *
     * @param cutoffHz 中心・カットオフ周波数 (Hz)
     * @param q Q値 (Butterworth = 0.7071)
     * @param gainDb シェルフ/ピーキング用ゲイン (dB)
     */
    fun update(cutoffHz: Double, q: Double = 0.7071067811865476, gainDb: Double = 0.0): BiquadFilter {
        val safeRate = sampleRate.coerceAtLeast(8000)
        val clampedFreq = cutoffHz.coerceIn(10.0, safeRate * 0.45)
        val safeQ = q.coerceIn(0.1, 20.0)

        lastCutoffHz = clampedFreq
        lastQ = safeQ
        lastGainDb = gainDb

        val w0 = 2.0 * PI * clampedFreq / safeRate
        val cosw0 = cos(w0)
        val sinw0 = sin(w0)
        val alpha = sinw0 / (2.0 * safeQ)
        val aGain = 10.0.pow(gainDb / 40.0)

        when (type) {
            Type.LOWPASS -> {
                val norm = 1.0 + alpha
                b0 = ((1.0 - cosw0) * 0.5) / norm
                b1 = (1.0 - cosw0) / norm
                b2 = ((1.0 - cosw0) * 0.5) / norm
                a1 = (-2.0 * cosw0) / norm
                a2 = (1.0 - alpha) / norm
            }
            Type.HIGHPASS -> {
                val norm = 1.0 + alpha
                b0 = ((1.0 + cosw0) * 0.5) / norm
                b1 = (-(1.0 + cosw0)) / norm
                b2 = ((1.0 + cosw0) * 0.5) / norm
                a1 = (-2.0 * cosw0) / norm
                a2 = (1.0 - alpha) / norm
            }
            Type.BANDPASS -> {
                // Constant 0 dB peak gain bandpass
                val norm = 1.0 + alpha
                b0 = alpha / norm
                b1 = 0.0
                b2 = -alpha / norm
                a1 = (-2.0 * cosw0) / norm
                a2 = (1.0 - alpha) / norm
            }
            Type.ALLPASS -> {
                val norm = 1.0 + alpha
                b0 = (1.0 - alpha) / norm
                b1 = (-2.0 * cosw0) / norm
                b2 = (1.0 + alpha) / norm
                a1 = (-2.0 * cosw0) / norm
                a2 = (1.0 - alpha) / norm
            }
            Type.LOWSHELF -> {
                val twoSqrtAAlpha = 2.0 * sqrt(aGain) * alpha
                val norm = (aGain + 1.0) + (aGain - 1.0) * cosw0 + twoSqrtAAlpha
                b0 = (aGain * ((aGain + 1.0) - (aGain - 1.0) * cosw0 + twoSqrtAAlpha)) / norm
                b1 = (2.0 * aGain * ((aGain - 1.0) - (aGain + 1.0) * cosw0)) / norm
                b2 = (aGain * ((aGain + 1.0) - (aGain - 1.0) * cosw0 - twoSqrtAAlpha)) / norm
                a1 = (-2.0 * ((aGain - 1.0) + (aGain + 1.0) * cosw0)) / norm
                a2 = ((aGain + 1.0) + (aGain - 1.0) * cosw0 - twoSqrtAAlpha) / norm
            }
            Type.HIGHSHELF -> {
                val twoSqrtAAlpha = 2.0 * sqrt(aGain) * alpha
                val norm = (aGain + 1.0) - (aGain - 1.0) * cosw0 + twoSqrtAAlpha
                b0 = (aGain * ((aGain + 1.0) + (aGain - 1.0) * cosw0 + twoSqrtAAlpha)) / norm
                b1 = (-2.0 * aGain * ((aGain - 1.0) + (aGain + 1.0) * cosw0)) / norm
                b2 = (aGain * ((aGain + 1.0) + (aGain - 1.0) * cosw0 - twoSqrtAAlpha)) / norm
                a1 = (2.0 * ((aGain - 1.0) - (aGain + 1.0) * cosw0)) / norm
                a2 = ((aGain + 1.0) - (aGain - 1.0) * cosw0 - twoSqrtAAlpha) / norm
            }
            Type.PEAKING -> {
                val norm = 1.0 + alpha / aGain
                b0 = (1.0 + alpha * aGain) / norm
                b1 = (-2.0 * cosw0) / norm
                b2 = (1.0 - alpha * aGain) / norm
                a1 = (-2.0 * cosw0) / norm
                a2 = (1.0 - alpha / aGain) / norm
            }
        }

        reset()
        return this
    }

    /**
     * 高速モノラル処理（単一チャンネル専用インスタンス向け）
     */
    fun process(input: Float): Float {
        val x = input.toDouble()
        val y = b0 * x + z1L
        z1L = b1 * x - a1 * y + z2L
        z2L = b2 * x - a2 * y
        return y.toFloat()
    }

    /**
     * 単一サンプルを処理（左右状態選択）
     */
    fun processMono(input: Float, isLeft: Boolean): Float {
        val x = input.toDouble()
        return if (isLeft) {
            val y = b0 * x + z1L
            z1L = b1 * x - a1 * y + z2L
            z2L = b2 * x - a2 * y
            y.toFloat()
        } else {
            val y = b0 * x + z1R
            z1R = b1 * x - a1 * y + z2R
            z2R = b2 * x - a2 * y
            y.toFloat()
        }
    }

    /**
     * ステレオバッファを一括処理
     */
    fun processStereo(inputL: FloatArray, inputR: FloatArray, outL: FloatArray, outR: FloatArray, n: Int) {
        for (i in 0 until n) {
            val xL = inputL[i].toDouble()
            val yL = b0 * xL + z1L
            z1L = b1 * xL - a1 * yL + z2L
            z2L = b2 * xL - a2 * yL
            outL[i] = yL.toFloat()

            val xR = inputR[i].toDouble()
            val yR = b0 * xR + z1R
            z1R = b1 * xR - a1 * yR + z2R
            z2R = b2 * xR - a2 * yR
            outR[i] = yR.toFloat()
        }
    }
}

/**
 * 4次 Linkwitz-Riley フィルタ（24 dB/oct）
 * 2段の2次 Butterworth (Q = 0.7071) を直列接続して急峻なロールオフと
 * 良好な位相整合を実現。主にLFEサブウーファー抽出に使用。
 */
class LinkwitzRiley4Filter(
    type: BiquadFilter.Type,
    sampleRate: Int,
    cutoffHz: Double
) {
    private val stage1 = BiquadFilter(type, sampleRate).update(cutoffHz, BUTTERWORTH_Q)
    private val stage2 = BiquadFilter(type, sampleRate).update(cutoffHz, BUTTERWORTH_Q)

    companion object {
        private const val BUTTERWORTH_Q = 0.7071067811865476
    }

    fun update(sampleRate: Int, cutoffHz: Double) {
        stage1.setSampleRate(sampleRate)
        stage2.setSampleRate(sampleRate)
        stage1.update(cutoffHz, BUTTERWORTH_Q)
        stage2.update(cutoffHz, BUTTERWORTH_Q)
    }

    fun process(input: Float): Float {
        return stage2.process(stage1.process(input))
    }

    fun reset() {
        stage1.reset()
        stage2.reset()
    }
}
