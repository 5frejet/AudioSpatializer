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
 * ミニマル 5.1ch / 7.1ch / バイノーラル強化 音場ビジュアライザー
 */
class SpatialSoundfieldView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val displayedLevels = FloatArray(6) { 0.22f }
    private val targetLevels = FloatArray(6) { 0.22f }

    private var isLiveMode = false
    private var is71Channel = false
    private var isBinauralEnhanced = false
    private var previewWidth = 0.75f
    private var previewAmbience = 0.36f
    private var previewBass = 0.50f

    private val colorPrimary = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary, Color.BLUE)
    private val colorOnPrimary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnPrimary, Color.WHITE)
    private val colorTertiary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorTertiary, Color.CYAN)
    private val colorOnTertiary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnTertiary, Color.WHITE)
    private val colorOutlineVariant = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant, Color.LTGRAY)
    private val colorOnSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, Color.BLACK)
    private val colorSurfaceContainerHigh = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorSurfaceContainerHigh,
        Color.DKGRAY
    )

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.0f)
    }

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val spokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.1f)
    }

    private val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textSize = dp(9.5f)
    }

    private val centerLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textSize = dp(10f)
    }

    private data class SpeakerNode(
        val label: String,
        val angleDeg: Double,
        val radiusRatio: Float,
        val levelIndex: Int,
        val isRear: Boolean = false
    )

    private val nodes51 = listOf(
        SpeakerNode("C", 0.0, 0.80f, 2),
        SpeakerNode("FL", -36.0, 0.82f, 0),
        SpeakerNode("FR", 36.0, 0.82f, 1),
        SpeakerNode("RL", -124.0, 0.82f, 4, isRear = true),
        SpeakerNode("RR", 124.0, 0.82f, 5, isRear = true)
    )

    private val nodes71 = listOf(
        SpeakerNode("C", 0.0, 0.80f, 2),
        SpeakerNode("FL", -32.0, 0.82f, 0),
        SpeakerNode("FR", 32.0, 0.82f, 1),
        SpeakerNode("SL", -90.0, 0.84f, 4, isRear = true),
        SpeakerNode("SR", 90.0, 0.84f, 5, isRear = true),
        SpeakerNode("BL", -138.0, 0.82f, 4, isRear = true),
        SpeakerNode("BR", 138.0, 0.82f, 5, isRear = true)
    )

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

    fun setPreviewConfig(
        intensity: Float,
        ambience: Float,
        bassBoost: Float,
        is71: Boolean = false,
        binauralEnhanced: Boolean = false
    ) {
        previewWidth = intensity.coerceIn(0f, 1f)
        previewAmbience = ambience.coerceIn(0f, 1f)
        previewBass = bassBoost.coerceIn(0f, 1f)
        is71Channel = is71
        isBinauralEnhanced = binauralEnhanced
        if (!isLiveMode) {
            applyPreviewTargets()
        }
        invalidate()
    }

    private fun applyPreviewTargets() {
        targetLevels[0] = 0.40f + previewWidth * 0.35f
        targetLevels[1] = 0.40f + previewWidth * 0.35f
        targetLevels[2] = if (isBinauralEnhanced) 0.22f + previewWidth * 0.18f else 0.36f + (1f - previewAmbience * 0.3f) * 0.32f
        targetLevels[3] = 0.20f + previewBass * 0.55f
        targetLevels[4] = 0.18f + previewWidth * 0.45f + previewAmbience * 0.25f
        targetLevels[5] = 0.18f + previewWidth * 0.45f + previewAmbience * 0.25f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        var needsNextFrame = false
        for (i in 0 until 6) {
            val diff = targetLevels[i] - displayedLevels[i]
            if (kotlin.math.abs(diff) > 0.004f) {
                displayedLevels[i] += diff * 0.26f
                needsNextFrame = true
            } else {
                displayedLevels[i] = targetLevels[i]
            }
        }

        val cx = width * 0.5f
        val cy = height * 0.5f
        val maxRadius = min(width, height) * 0.43f

        // 1. 繊細な同心円ガイドリング
        ringPaint.strokeWidth = dp(1.0f)
        ringPaint.color = ColorUtils.setAlphaComponent(colorOutlineVariant, 95)
        canvas.drawCircle(cx, cy, maxRadius * (0.86f + previewAmbience * 0.10f), ringPaint)

        ringPaint.color = ColorUtils.setAlphaComponent(colorOutlineVariant, 55)
        canvas.drawCircle(cx, cy, maxRadius * 0.50f, ringPaint)

        // 2. 低域 LFE の控えめなフィールドグロー
        val lfeLevel = displayedLevels[3]
        val fieldColor = if (isBinauralEnhanced) colorTertiary else colorPrimary
        haloPaint.color = ColorUtils.setAlphaComponent(fieldColor, (16 + (lfeLevel * 32).toInt()).coerceIn(12, 54))
        canvas.drawCircle(cx, cy, maxRadius * (0.28f + lfeLevel * 0.30f), haloPaint)

        // 3. スピーカーノード
        val activeNodes = if (is71Channel) nodes71 else nodes51
        for (node in activeNodes) {
            val level = displayedLevels[node.levelIndex].coerceIn(0f, 1f)
            val rad = Math.toRadians(node.angleDeg - 90.0)
            val dist = maxRadius * node.radiusRatio
            val nx = cx + (cos(rad) * dist).toFloat()
            val ny = cy + (sin(rad) * dist).toFloat()

            val accent = if (node.isRear || isBinauralEnhanced) colorTertiary else colorPrimary
            val onAccent = if (node.isRear || isBinauralEnhanced) colorOnTertiary else colorOnPrimary

            spokePaint.color = ColorUtils.setAlphaComponent(accent, (22 + (level * 84).toInt()).coerceIn(18, 110))
            canvas.drawLine(cx, cy, nx, ny, spokePaint)

            haloPaint.color = ColorUtils.setAlphaComponent(accent, (24 + (level * 56).toInt()).coerceIn(18, 86))
            canvas.drawCircle(nx, ny, dp(13f) + level * dp(11f), haloPaint)

            nodePaint.color = accent
            canvas.drawCircle(nx, ny, dp(11.5f) + level * dp(2.5f), nodePaint)

            labelPaint.color = onAccent
            val textOffset = (labelPaint.descent() + labelPaint.ascent()) * 0.5f
            canvas.drawText(node.label, nx, ny - textOffset, labelPaint)
        }

        // 4. 中央リスナーインジケーター
        val listenerR = dp(17f)
        nodePaint.color = colorSurfaceContainerHigh
        canvas.drawCircle(cx, cy, listenerR, nodePaint)

        ringPaint.color = if (isBinauralEnhanced) colorTertiary else colorPrimary
        ringPaint.strokeWidth = dp(1.6f)
        canvas.drawCircle(cx, cy, listenerR, ringPaint)

        nodePaint.color = if (isBinauralEnhanced) colorTertiary else colorPrimary
        canvas.drawCircle(cx, cy - listenerR, dp(2.8f), nodePaint)

        centerLabelPaint.color = colorOnSurface
        val centerText = when {
            isBinauralEnhanced -> "BIN"
            is71Channel -> "7.1"
            else -> "5.1"
        }
        val centerOffset = (centerLabelPaint.descent() + centerLabelPaint.ascent()) * 0.5f
        canvas.drawText(centerText, cx, cy - centerOffset, centerLabelPaint)

        if (needsNextFrame) {
            postInvalidateOnAnimation()
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
