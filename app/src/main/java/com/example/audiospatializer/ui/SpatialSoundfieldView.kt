package com.example.audiospatializer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Material 3 Expressive 5.1ch / 7.1ch 仮想音場ビジュアライザー
 *
 * ITU-R BS.775 に基づくスピーカー配置 (FL / C / FR / LFE / RL / RR + 7.1ch SL / SR) を
 * Material 3 Expressive のダイナミックカラートークンで有機的に描画。
 * - リアルタイム再生時: 各チャンネルのRMSエネルギーに応じて音場波紋とノードが脈動
 * - 変換設定・待機時: 空間幅・残響・LFE・プロファイルに応じた音場広がりをプレビュー表示
 */
class SpatialSoundfieldView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val displayedLevels = FloatArray(6) { 0.30f }
    private val targetLevels = FloatArray(6) { 0.30f }

    private var isLiveMode = false
    private var is71Channel = false
    private var isBinaural = false
    private var previewWidth = 0.75f
    private var previewAmbience = 0.36f
    private var previewBass = 0.50f

    // テーマから解決される Material 3 カラー
    private val colorPrimary = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary, Color.BLUE)
    private val colorOnPrimary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnPrimary, Color.WHITE)
    private val colorPrimaryContainer = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimaryContainer, Color.LTGRAY)
    private val colorTertiary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorTertiary, Color.CYAN)
    private val colorOnTertiary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnTertiary, Color.WHITE)
    private val colorSecondary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSecondary, Color.GRAY)
    private val colorOutlineVariant = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant, Color.LTGRAY)
    private val colorOnSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, Color.BLACK)
    private val colorSurfaceContainerHighest = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorSurfaceContainerHighest,
        Color.DKGRAY
    )

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.25f)
    }

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val spokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }

    private val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val listenerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textSize = dp(10.5f)
    }

    private val subLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textSize = dp(9.5f)
    }

    private data class SpeakerNode(
        val label: String,
        val angleDeg: Double, // 0° = 上(正面), 時計回り
        val radiusRatio: Float,
        val levelIndex: Int,
        val isAccent: Boolean = false
    )

    private val nodes51 = listOf(
        SpeakerNode("C", 0.0, 0.80f, 2),
        SpeakerNode("FL", -34.0, 0.82f, 0),
        SpeakerNode("FR", 34.0, 0.82f, 1),
        SpeakerNode("RL", -122.0, 0.82f, 4, isAccent = true),
        SpeakerNode("RR", 122.0, 0.82f, 5, isAccent = true)
    )

    private val nodes71 = listOf(
        SpeakerNode("C", 0.0, 0.80f, 2),
        SpeakerNode("FL", -32.0, 0.82f, 0),
        SpeakerNode("FR", 32.0, 0.82f, 1),
        SpeakerNode("SL", -90.0, 0.84f, 4, isAccent = true),
        SpeakerNode("SR", 90.0, 0.84f, 5, isAccent = true),
        SpeakerNode("BL", -138.0, 0.82f, 4, isAccent = true),
        SpeakerNode("BR", 138.0, 0.82f, 5, isAccent = true)
    )

    private val nodes2ch = listOf(
        SpeakerNode("L", -52.0, 0.78f, 0),
        SpeakerNode("R", 52.0, 0.78f, 1)
    )

    /**
     * リアルタイム6チャンネルレベル [FL, FR, C, LFE, RL, RR] を反映
     */
    fun setChannelLevels(levels: FloatArray, active: Boolean) {
        isLiveMode = active
        if (active && levels.size >= 6) {
            for (i in 0 until 6) {
                targetLevels[i] = levels[i].coerceIn(0f, 1f)
            }
        } else {
            applyPreviewTargets()
        }
        postInvalidateOnAnimation()
    }

    /**
     * プレビュー設定を更新（スライダー・プロファイル変更時に音場を視覚化）
     */
    fun setPreviewConfig(
        intensity: Float,
        ambience: Float,
        bassBoost: Float,
        is71: Boolean = false,
        binaural: Boolean = false
    ) {
        previewWidth = intensity.coerceIn(0f, 1f)
        previewAmbience = ambience.coerceIn(0f, 1f)
        previewBass = bassBoost.coerceIn(0f, 1f)
        is71Channel = is71
        isBinaural = binaural
        if (!isLiveMode) {
            applyPreviewTargets()
        }
        invalidate()
    }

    private fun applyPreviewTargets() {
        targetLevels[0] = 0.45f + previewWidth * 0.35f // FL
        targetLevels[1] = 0.45f + previewWidth * 0.35f // FR
        targetLevels[2] = 0.40f + (1f - previewAmbience * 0.3f) * 0.35f // C
        targetLevels[3] = 0.25f + previewBass * 0.65f // LFE
        targetLevels[4] = 0.20f + previewWidth * 0.55f + previewAmbience * 0.25f // RL
        targetLevels[5] = 0.20f + previewWidth * 0.55f + previewAmbience * 0.25f // RR
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // スムージング補間
        var needsNextFrame = false
        for (i in 0 until 6) {
            val diff = targetLevels[i] - displayedLevels[i]
            if (kotlin.math.abs(diff) > 0.005f) {
                displayedLevels[i] += diff * 0.28f
                needsNextFrame = true
            } else {
                displayedLevels[i] = targetLevels[i]
            }
        }

        val cx = width * 0.5f
        val cy = height * 0.52f
        val maxRadius = min(width, height) * 0.42f

        // 1. 空間音場の同心円リング（Expressiveな階層感）
        val outerExpand = 0.88f + previewAmbience * 0.12f
        ringPaint.color = ColorUtils.setAlphaComponent(colorOutlineVariant, 110)
        canvas.drawCircle(cx, cy, maxRadius * outerExpand, ringPaint)

        ringPaint.color = ColorUtils.setAlphaComponent(colorOutlineVariant, 75)
        canvas.drawCircle(cx, cy, maxRadius * 0.54f, ringPaint)

        // 2. アンビエンス＆LFEの呼吸するフィールド波紋
        val lfeLevel = displayedLevels[3]
        val lfeRadius = maxRadius * (0.28f + lfeLevel * 0.36f)
        haloPaint.color = ColorUtils.setAlphaComponent(colorTertiary, (26 + (lfeLevel * 48).toInt()).coerceIn(18, 84))
        canvas.drawCircle(cx, cy, lfeRadius, haloPaint)

        // 3. 各スピーカーノードの描画
        val activeNodes = when {
            isBinaural -> nodes2ch
            is71Channel -> nodes71
            else -> nodes51
        }

        for (node in activeNodes) {
            val level = displayedLevels[node.levelIndex].coerceIn(0f, 1f)
            val rad = Math.toRadians(node.angleDeg - 90.0)
            val dist = maxRadius * node.radiusRatio
            val nx = cx + (cos(rad) * dist).toFloat()
            val ny = cy + (sin(rad) * dist).toFloat()

            val baseColor = if (node.isAccent) colorTertiary else colorPrimary
            val textColor = if (node.isAccent) colorOnTertiary else colorOnPrimary

            // リスナー中心からの音響レイライン
            spokePaint.color = ColorUtils.setAlphaComponent(baseColor, (32 + (level * 110).toInt()).coerceIn(24, 150))
            canvas.drawLine(cx, cy, nx, ny, spokePaint)

            // エネルギーハロー
            val haloR = dp(16f) + level * dp(15f)
            haloPaint.color = ColorUtils.setAlphaComponent(baseColor, (36 + (level * 74).toInt()).coerceIn(28, 120))
            canvas.drawCircle(nx, ny, haloR, haloPaint)

            // スピーカーノード本体
            val nodeR = dp(13.5f) + level * dp(3.5f)
            nodePaint.color = baseColor
            canvas.drawCircle(nx, ny, nodeR, nodePaint)

            // ラベル
            labelPaint.color = textColor
            val textOffset = (labelPaint.descent() + labelPaint.ascent()) * 0.5f
            canvas.drawText(node.label, nx, ny - textOffset, labelPaint)
        }

        // 4. LFE バッジ（低域サブウーファー）
        if (!isBinaural) {
            val lfeY = cy + maxRadius * 0.44f
            val lfePillW = dp(24f) + lfeLevel * dp(5f)
            val lfePillH = dp(10.5f)
            nodePaint.color = ColorUtils.setAlphaComponent(colorTertiary, (170 + (lfeLevel * 85).toInt()).coerceIn(170, 255))
            canvas.drawRoundRect(
                cx - lfePillW,
                lfeY - lfePillH,
                cx + lfePillW,
                lfeY + lfePillH,
                lfePillH,
                lfePillH,
                nodePaint
            )
            labelPaint.color = colorOnTertiary
            val lfeTextOffset = (labelPaint.descent() + labelPaint.ascent()) * 0.5f
            canvas.drawText("LFE", cx, lfeY - lfeTextOffset, labelPaint)
        }

        // 5. 中央リスナーアイコン（ヘッド位置＋正面ポインター）
        val listenerR = dp(18f)
        listenerFillPaint.color = colorSurfaceContainerHighest
        canvas.drawCircle(cx, cy, listenerR, listenerFillPaint)

        ringPaint.color = colorPrimary
        ringPaint.strokeWidth = dp(2.2f)
        canvas.drawCircle(cx, cy, listenerR, ringPaint)
        ringPaint.strokeWidth = dp(1.25f)

        // 正面方向ドット
        nodePaint.color = colorPrimary
        canvas.drawCircle(cx, cy - listenerR, dp(3.5f), nodePaint)

        // 中央テキスト (5.1 / 7.1 / 2.0)
        subLabelPaint.color = colorOnSurface
        subLabelPaint.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        val centerLabel = when {
            isBinaural -> "2.0"
            is71Channel -> "7.1"
            else -> "5.1"
        }
        val centerOffset = (subLabelPaint.descent() + subLabelPaint.ascent()) * 0.5f
        canvas.drawText(centerLabel, cx, cy - centerOffset, subLabelPaint)

        if (needsNextFrame) {
            postInvalidateOnAnimation()
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
