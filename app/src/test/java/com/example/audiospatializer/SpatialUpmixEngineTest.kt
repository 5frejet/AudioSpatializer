package com.example.audiospatializer

import com.example.audiospatializer.audio.SpatialUpmixEngine
import com.example.audiospatializer.audio.UpmixProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * SpatialUpmixEngine および BiquadFilter の音響DSP検証ユニットテスト
 */
class SpatialUpmixEngineTest {

    private fun generateStereoSine(
        sampleRate: Int,
        frames: Int,
        freqHz: Double,
        ampL: Float,
        ampR: Float,
        phaseOffsetR: Double = 0.0
    ): FloatArray {
        val data = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val phase = 2.0 * PI * freqHz * i / sampleRate
            data[i * 2] = (sin(phase) * ampL).toFloat()
            data[i * 2 + 1] = (sin(phase + phaseOffsetR) * ampR).toFloat()
        }
        return data
    }

    private fun channelRms(buffer: FloatArray, channelCount: Int, channelIndex: Int, skipFrames: Int = 512): Double {
        val totalFrames = buffer.size / channelCount
        var sumSq = 0.0
        var count = 0
        for (f in skipFrames until totalFrames) {
            val s = buffer[f * channelCount + channelIndex].toDouble()
            sumSq += s * s
            count++
        }
        return if (count > 0) sqrt(sumSq / count) else 0.0
    }

    @Test
    fun lfeFilter_passesSubBass_andRejectsVocalsByOver40dB() {
        val sr = 48000
        val frames = 8192
        val engineBass = SpatialUpmixEngine(sr, SpatialUpmixEngine.Profile.IMMERSIVE)
        val engineVocal = SpatialUpmixEngine(sr, SpatialUpmixEngine.Profile.IMMERSIVE)

        val bassIn = generateStereoSine(sr, frames, 55.0, 0.7f, 0.7f)
        val vocalIn = generateStereoSine(sr, frames, 2000.0, 0.7f, 0.7f)

        val bassOut = FloatArray(frames * 6)
        val vocalOut = FloatArray(frames * 6)

        engineBass.processInterleaved(bassIn, bassOut, frames, SpatialUpmixEngine.ChannelLayout.SURROUND_5_1)
        engineVocal.processInterleaved(vocalIn, vocalOut, frames, SpatialUpmixEngine.ChannelLayout.SURROUND_5_1)

        val lfeBassRms = channelRms(bassOut, 6, SpatialUpmixEngine.CH_LFE, skipFrames = 2048)
        val lfeVocalRms = channelRms(vocalOut, 6, SpatialUpmixEngine.CH_LFE, skipFrames = 2048)

        assertTrue("Expected strong 55Hz LFE output, got $lfeBassRms", lfeBassRms > 0.15)
        // 4次 Linkwitz-Riley (24dB/oct) により 2kHz は 55Hz 比で 40dB 以上 (1/100以下) 減衰するはず
        assertTrue(
            "Expected 2kHz vocal rejection > 40dB in LFE, bass=$lfeBassRms vocal=$lfeVocalRms",
            lfeVocalRms < lfeBassRms * 0.01
        )
    }

    @Test
    fun adaptiveSteering_locksMonoToCenter_andSteersSideToSurrounds() {
        val sr = 48000
        val frames = 8192

        // 1. 純粋モノラル (ボーカル/台詞): センターへ強く定位、リアは小さく保たれる
        val monoEngine = SpatialUpmixEngine(sr, SpatialUpmixEngine.Profile.CINEMA)
        val monoIn = generateStereoSine(sr, frames, 600.0, 0.6f, 0.6f)
        val monoOut = FloatArray(frames * 6)
        monoEngine.processInterleaved(monoIn, monoOut, frames, SpatialUpmixEngine.ChannelLayout.SURROUND_5_1)

        val monoCenterRms = channelRms(monoOut, 6, SpatialUpmixEngine.CH_FC, 2048)
        val monoRearRms = channelRms(monoOut, 6, SpatialUpmixEngine.CH_BL, 2048)
        assertTrue("Mono signal should drive Center strongly ($monoCenterRms)", monoCenterRms > 0.20)
        assertTrue("Mono signal should not leak heavily to Rear (center=$monoCenterRms, rear=$monoRearRms)", monoRearRms < monoCenterRms * 0.25)

        // 2. 逆相ワイドステレオ (環境音/残響): センターはほぼ0、リアへ強く展開
        val wideEngine = SpatialUpmixEngine(sr, SpatialUpmixEngine.Profile.IMMERSIVE)
        val wideIn = generateStereoSine(sr, frames, 600.0, 0.6f, -0.6f)
        val wideOut = FloatArray(frames * 6)
        wideEngine.processInterleaved(wideIn, wideOut, frames, SpatialUpmixEngine.ChannelLayout.SURROUND_5_1)

        val wideCenterRms = channelRms(wideOut, 6, SpatialUpmixEngine.CH_FC, 2048)
        val wideRearRms = channelRms(wideOut, 6, SpatialUpmixEngine.CH_BL, 2048)
        assertTrue("Out-of-phase signal should have near-zero Center ($wideCenterRms)", wideCenterRms < 0.01)
        assertTrue("Out-of-phase signal should drive Rear strongly ($wideRearRms)", wideRearRms > 0.15)
    }

    @Test
    fun surroundDecorrelation_producesLowRearCrossCorrelation() {
        val sr = 48000
        val frames = 12000
        val engine = SpatialUpmixEngine(sr, SpatialUpmixEngine.Profile.IMMERSIVE)

        // 広帯域な複合ステレオ信号を生成
        val stereo = FloatArray(frames * 2)
        val freqs = doubleArrayOf(310.0, 577.0, 1123.0, 2341.0, 4111.0)
        for (i in 0 until frames) {
            var l = 0.0
            var r = 0.0
            for (k in freqs.indices) {
                val p = 2.0 * PI * freqs[k] * i / sr
                l += sin(p + k * 0.4) * 0.14
                r += sin(p + k * 1.9 + 0.7) * 0.14
            }
            stereo[i * 2] = l.toFloat()
            stereo[i * 2 + 1] = r.toFloat()
        }

        val out = FloatArray(frames * 6)
        engine.processInterleaved(stereo, out, frames, SpatialUpmixEngine.ChannelLayout.SURROUND_5_1)

        // Rear L と Rear R のゼロラグ正規化相互相関 (|IACC|) を計算
        var dot = 0.0
        var normL = 0.0
        var normR = 0.0
        for (f in 3000 until frames) {
            val rl = out[f * 6 + SpatialUpmixEngine.CH_BL].toDouble()
            val rr = out[f * 6 + SpatialUpmixEngine.CH_BR].toDouble()
            dot += rl * rr
            normL += rl * rl
            normR += rr * rr
        }
        val iacc = abs(dot) / (sqrt(normL * normR) + 1e-12)
        assertTrue("Expected decorrelated surrounds (|IACC| < 0.45), got $iacc", iacc < 0.45)
    }

    @Test
    fun chunkedProcessing_matchesSinglePassExactly_zeroBoundaryArtifacts() {
        val sr = 44100
        val totalFrames = 4096
        val input = generateStereoSine(sr, totalFrames, 440.0, 0.7f, 0.4f, phaseOffsetR = 0.9)

        val singleEngine = SpatialUpmixEngine(sr, SpatialUpmixEngine.Profile.IMMERSIVE)
        val singleOut = FloatArray(totalFrames * 6)
        singleEngine.processInterleaved(input, singleOut, totalFrames, SpatialUpmixEngine.ChannelLayout.SURROUND_5_1)

        val chunkEngine = SpatialUpmixEngine(sr, SpatialUpmixEngine.Profile.IMMERSIVE)
        val chunkOut = FloatArray(totalFrames * 6)
        val chunkSize = 1024
        val inChunk = FloatArray(chunkSize * 2)
        val outChunk = FloatArray(chunkSize * 6)

        for (c in 0 until 4) {
            System.arraycopy(input, c * chunkSize * 2, inChunk, 0, chunkSize * 2)
            chunkEngine.processInterleaved(inChunk, outChunk, chunkSize, SpatialUpmixEngine.ChannelLayout.SURROUND_5_1)
            System.arraycopy(outChunk, 0, chunkOut, c * chunkSize * 6, chunkSize * 6)
        }

        for (i in singleOut.indices) {
            assertEquals("Mismatch at sample $i", singleOut[i], chunkOut[i], 1e-6f)
        }
    }

    @Test
    fun softLimiter_preventsHardClippingAndNaNOnOverdrivenInput() {
        val sr = 48000
        val frames = 4096
        val engine = SpatialUpmixEngine(sr, SpatialUpmixEngine.Profile.CINEMA)
        engine.setIntensity(1.0f)
        engine.setBassBoost(1.0f)

        val hotInput = generateStereoSine(sr, frames, 80.0, 2.0f, -1.8f)
        val out = FloatArray(frames * 6)
        engine.processInterleaved(hotInput, out, frames, SpatialUpmixEngine.ChannelLayout.SURROUND_5_1)

        for (s in out) {
            assertTrue("Sample must be finite", s.isFinite())
            assertTrue("Soft limiter must keep sample strictly inside (-1, 1), got $s", abs(s) < 0.999f)
        }
    }

    @Test
    fun surround71_and_upmixProcessor_produceValidLevels() {
        val sr = 48000
        val frames = 4096
        val input = generateStereoSine(sr, frames, 880.0, 0.7f, 0.2f, phaseOffsetR = 1.2)

        val engine71 = SpatialUpmixEngine(sr, SpatialUpmixEngine.Profile.IMMERSIVE)
        val out71 = FloatArray(frames * 8)
        engine71.processInterleaved(input, out71, frames, SpatialUpmixEngine.ChannelLayout.SURROUND_7_1)

        val sideLRms = channelRms(out71, 8, SpatialUpmixEngine.CH_SL, 1024)
        val rearLRms = channelRms(out71, 8, SpatialUpmixEngine.CH_BL, 1024)
        assertTrue("7.1ch Side L should be active ($sideLRms)", sideLRms > 0.03)
        assertTrue("7.1ch Rear L should be active ($rearLRms)", rearLRms > 0.03)

        val processor = UpmixProcessor()
        processor.setSampleRate(sr)
        processor.setProfile(SpatialUpmixEngine.Profile.IMMERSIVE)
        val shortIn = ShortArray(frames * 2) { idx -> (input[idx] * 32767f).toInt().toShort() }
        val shortOut = processor.processTo51Short(shortIn)
        assertEquals(frames * 6, shortOut.size)

        val levels = processor.getChannelLevels()
        assertEquals(6, levels.size)
        assertTrue("Front L meter should respond to audio", levels[UpmixProcessor.CHANNEL_FL] > 0.1f)
    }
}
