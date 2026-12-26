package com.freecrane.adrenotest

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ShapeDrawable
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.graphics.shapes.RoundedPolygon
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.shape.MaterialShapes

// The Material 3 Expressive parts that the themes don't give by themselves: shapes, springs and switches with a tick.
object Expressive {
    // one shape per settings category, so a row is known by its outline as well as its icon
    private val shapes: Map<String, RoundedPolygon> get() = mapOf(
        "graphics" to MaterialShapes.COOKIE_9, "epi" to MaterialShapes.SOFT_BURST, "framegen" to MaterialShapes.CLOVER_4,
        "pad" to MaterialShapes.PENTAGON, "overlay" to MaterialShapes.SUNNY, "driver" to MaterialShapes.GEM,
        "manage" to MaterialShapes.COOKIE_4)

    fun shape(id: String, color: Int): ShapeDrawable =
        MaterialShapes.createShapeDrawable(shapes[id] ?: MaterialShapes.COOKIE_12).apply { paint.color = color }

    fun switch(c: Context): MaterialSwitch = MaterialSwitch(c).apply { setThumbIconResource(R.drawable.ic_check_state) }

    fun spring(v: View, property: DynamicAnimation.ViewProperty, to: Float, stiffness: Float = 600f, damping: Float = 0.72f) {
        SpringAnimation(v, property, to).apply { spring.stiffness = stiffness; spring.dampingRatio = damping }.start()
    }

    // the view gives under the finger and springs back
    fun squish(v: View) {
        v.setOnTouchListener { view, e ->
            val to = when (e.actionMasked) { MotionEvent.ACTION_DOWN -> 0.92f; MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 1f; else -> null }
            if (to != null) {
                spring(view, DynamicAnimation.SCALE_X, to, SpringForce.STIFFNESS_MEDIUM, 0.55f)
                spring(view, DynamicAnimation.SCALE_Y, to, SpringForce.STIFFNESS_MEDIUM, 0.55f)
            }
            false
        }
    }

    // A card of a list rounds itself off while it is held. The ripple's mask is changed along with it, so the
    // darkened area always has the card's own shape.
    fun morphOnPress(row: View, card: com.google.android.material.card.MaterialCardView, corners: () -> Pair<Float, Float>, mask: () -> GradientDrawable?, pressed: Float) {
        var at = 0f
        var run: ValueAnimator? = null
        fun apply(f: Float) {
            at = f
            val (top, bottom) = corners()
            val t = top + (pressed - top) * f
            val b = bottom + (pressed - bottom) * f
            val round = com.google.android.material.shape.CornerFamily.ROUNDED
            card.shapeAppearanceModel = card.shapeAppearanceModel.toBuilder()
                .setTopLeftCorner(round, t).setTopRightCorner(round, t).setBottomLeftCorner(round, b).setBottomRightCorner(round, b).build()
            mask()?.cornerRadii = floatArrayOf(t, t, t, t, b, b, b, b)
        }
        fun go(to: Float) {
            run?.cancel()
            run = ValueAnimator.ofFloat(at, to).apply {
                duration = if (to > at) 120 else 260
                if (to < at) interpolator = OvershootInterpolator(1.2f)
                addUpdateListener { apply(it.animatedValue as Float) }
                start()
            }
        }
        row.setOnTouchListener { _, e ->
            when (e.actionMasked) { MotionEvent.ACTION_DOWN -> go(1f); MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> go(0f) }
            false
        }
    }
}
