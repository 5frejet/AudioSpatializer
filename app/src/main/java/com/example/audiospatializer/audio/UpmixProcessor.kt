package com.example.audiospatializer.audio

import android.util.Log

/**
 * ステレオ → 5.1ch/7.1ch アップミックスプロセッサ
 * 
 * C++ネイティブエンジン (UpmixDsp) を使用して高速処理を行う。
 */
class UpmixProcessor {
    
    companion object {
        private const val TAG = "UpmixProcessor"
        
        // 5.1ch チャンネル順序: FL, FR, FC, LFE, RL, RR
        const val CHANNEL_FL = 0
        const val CHANNEL_FR = 1
        const val CHANNEL_FC = 2
        const val CHANNEL_LFE = 3
        const val CHANNEL_RL = 4
        const val CHANNEL_RR = 5
        
        init {
            try {
                System.loadLibrary("audio_engine")
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Failed to load native library", e)
            }
        }
    }
    
    private var nativeHandle: Long = 0
    
    init {
        nativeHandle = createNativeEngine()
    }
    
    /**
     * サンプルレートを設定
     */
    fun setSampleRate(rate: Int) {
        if (nativeHandle != 0L) {
            setSampleRate(nativeHandle, rate)
        }
    }
    
    /**
     * 空間化強度を設定（0.0〜1.0）
     */
    fun setIntensity(value: Float) {
        if (nativeHandle != 0L) {
            setIntensity(nativeHandle, value)
        }
    }
    
    /**
     * ステレオPCM (float, interleaved) → 5.1ch PCM (float, interleaved)
     * 
     * @param stereoInput ステレオ入力 [L0, R0, L1, R1, ...]
     * @return 5.1ch出力 [FL0, FR0, FC0, LFE0, RL0, RR0, FL1, FR1, ...]
     */
    fun processTo51(stereoInput: FloatArray): FloatArray {
        if (nativeHandle == 0L) return FloatArray(0)
        
        val frameCount = stereoInput.size / 2
        val output = FloatArray(frameCount * 6)
        
        processFloat(nativeHandle, stereoInput, output)
        
        return output
    }
    
    /**
     * Short配列版（AudioRecord/AudioTrack用）
     * 
     * @param stereoInput ステレオ入力 [L0, R0, L1, R1, ...]
     * @return 5.1ch出力 [FL0, FR0, FC0, LFE0, RL0, RR0, ...]
     */
    fun processTo51Short(stereoInput: ShortArray): ShortArray {
        if (nativeHandle == 0L) return ShortArray(0)
        
        val frameCount = stereoInput.size / 2
        val output = ShortArray(frameCount * 6)
        
        processShort(nativeHandle, stereoInput, output)
        
        return output
    }
    
    /**
     * 遅延バッファをリセット
     */
    fun reset() {
        if (nativeHandle != 0L) {
            reset(nativeHandle)
        }
    }
    
    /**
     * リソース解放
     */
    fun release() {
        if (nativeHandle != 0L) {
            deleteNativeEngine(nativeHandle)
            nativeHandle = 0
        }
    }
    
    protected fun finalize() {
        release()
    }
    
    // Native methods
    private external fun createNativeEngine(): Long
    private external fun deleteNativeEngine(handle: Long)
    private external fun setSampleRate(handle: Long, rate: Int)
    private external fun setIntensity(handle: Long, intensity: Float)
    private external fun reset(handle: Long)
    private external fun processFloat(handle: Long, input: FloatArray, output: FloatArray)
    private external fun processShort(handle: Long, input: ShortArray, output: ShortArray)
}
