package com.example.audiospatializer.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.RelativeCornerSize
import com.google.android.material.shape.ShapeAppearanceModel

/**
 * Material 3 Expressive スプリング物理モーションヘルパー
 *
 * - Spatial Expressive Spring: stiffness=380f, damping=0.62f（心地よい弾み）
 * - Fast Spatial Spring: stiffness=750f, damping=0.75f（軽快な応答）
 */
object ExpressiveMotion {

    private const val STIFFNESS_EXPRESSIVE = 380f
    private const val DAMPING_EXPRESSIVE = 0.62f

    /**
     * タップ時の押し込み→スプリング反発アニメーションをアタッチ
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachPressSpring(view: View, pressedScale: Float = 0.95f) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    animateScale(v, pressedScale, 650f, 0.85f)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    animateScale(v, 1f, STIFFNESS_EXPRESSIVE, DAMPING_EXPRESSIVE)
                }
            }
            false
        }
    }

    /**
     * モード切替・操作確定時のスプリングポップ
     */
    fun springPop(view: View, fromScale: Float = 0.92f) {
        view.scaleX = fromScale
        view.scaleY = fromScale
        animateScale(view, 1f, STIFFNESS_EXPRESSIVE, DAMPING_EXPRESSIVE)
    }

    private fun animateScale(view: View, target: Float, stiffness: Float, damping: Float) {
        SpringAnimation(view, DynamicAnimation.SCALE_X, target).apply {
            spring.stiffness = stiffness
            spring.dampingRatio = damping
            start()
        }
        SpringAnimation(view, DynamicAnimation.SCALE_Y, target).apply {
            spring.stiffness = stiffness
            spring.dampingRatio = damping
            start()
        }
    }

    /**
     * Material 3 Expressive 再生/一時停止 FAB モーフィング
     * 再生中: 角丸スクエア (corner ~28%) / 一時停止中: フルサークル (corner 50%)
     */
    fun morphFabShape(fab: FloatingActionButton, isPlaying: Boolean) {
        val targetPercent = if (isPlaying) 0.28f else 0.50f
        val currentModel = fab.shapeAppearanceModel
        val currentPercent = (currentModel.topLeftCornerSize as? RelativeCornerSize)?.relativePercent
            ?: if (isPlaying) 0.50f else 0.28f

        if (kotlin.math.abs(currentPercent - targetPercent) < 0.01f) return

        ValueAnimator.ofFloat(currentPercent, targetPercent).apply {
            duration = 280L
            addUpdateListener { anim ->
                val p = (anim.animatedValue as Float).coerceIn(0.20f, 0.50f)
                fab.shapeAppearanceModel = ShapeAppearanceModel.builder()
                    .setAllCorners(CornerFamily.ROUNDED, 0f)
                    .setAllCornerSizes(RelativeCornerSize(p))
                    .build()
            }
            start()
        }
        springPop(fab, 0.90f)
    }
}
