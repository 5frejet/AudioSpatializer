package com.example.audiospatializer.audio

/**
 * AI/DSPハイブリッドアップミックスエンジンのJNIラッパー
 */
class AiUpmixEngine {

    private var engineHandle: Long = 0

    companion object {
        init {
            System.loadLibrary("audio_engine")
        }
    }

    init {
        engineHandle = createEngine()
    }

    /**
     * ステレオ入力を5.1chにアップミックス
     * @param input ステレオ入力 (L, R, L, R...)
     * @param output 5.1ch出力 (FL, FR, C, LFE, BL, BR...)
     * @param numFrames フレーム数
     * @return 成功した場合true
     */
    fun process(input: FloatArray, output: FloatArray, numFrames: Int): Boolean {
        if (engineHandle == 0L) return false
        return process(engineHandle, input, output, numFrames)
    }

    /**
     * エンジンを解放
     */
    fun release() {
        if (engineHandle != 0L) {
            deleteEngine(engineHandle)
            engineHandle = 0
        }
    }

    private external fun createEngine(): Long
    private external fun deleteEngine(engineHandle: Long)
    private external fun process(engineHandle: Long, input: FloatArray, output: FloatArray, numFrames: Int): Boolean
}
