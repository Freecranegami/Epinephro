package com.freecrane.adrenotest

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.view.animation.OvershootInterpolator

// Small drawings that show what a setting does and move from the old value to the new one.
// The last values drawn are kept here, so a page that is rebuilt after a change starts from where it was.
private val lastDrawn = HashMap<String, FloatArray>()

abstract class MorphView(ctx: Context, private val key: String, private var target: FloatArray) : View(ctx) {
    protected val value = (lastDrawn[key]?.takeIf { it.size == target.size } ?: target).copyOf()
    private var run: ValueAnimator? = null
    protected fun px(dp: Float) = dp * resources.displayMetrics.density

    // starts moving straight away, without waiting for the page to be drawn again
    protected fun moveTo(next: FloatArray) {
        if (next.contentEquals(target)) return
        target = next
        go()
    }

    private fun go() {
        run?.cancel()
        val from = value.copyOf()
        val to = target.copyOf()
        if (from.contentEquals(to)) { lastDrawn[key] = to; return }
        run = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 450
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener {
                val f = it.animatedValue as Float
                for (i in value.indices) value[i] = from[i] + (to[i] - from[i]) * f
                lastDrawn[key] = value.copyOf()     // a rebuilt page carries on from here
                invalidate()
            }
            start()
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); go() }
    override fun onDetachedFromWindow() { run?.cancel(); super.onDetachedFromWindow() }
}

// The screen as a dashed outline, and inside it the picture the game draws, to scale and in its own shape.
class ResolutionPicture(ctx: Context, key: String, private val screenW: Int, private val screenH: Int, w: Int, h: Int,
                        private val fill: Int, private val onFill: Int, private val line: Int) :
    MorphView(ctx, key, floatArrayOf(w.toFloat(), h.toFloat())) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun show(w: Int, h: Int) = moveTo(floatArrayOf(w.toFloat(), h.toFloat()))

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        setMeasuredDimension(w, (w.toLong() * screenH / screenW.coerceAtLeast(1)).toInt())
    }

    override fun onDraw(c: Canvas) {
        val edge = px(1f)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = px(1.5f); paint.color = line
        paint.pathEffect = DashPathEffect(floatArrayOf(px(6f), px(5f)), 0f)
        c.drawRoundRect(edge, edge, width - edge, height - edge, px(20f), px(20f), paint)
        paint.pathEffect = null

        var fw = value[0] / screenW; var fh = value[1] / screenH
        val over = maxOf(1f, fw, fh)            // a picture larger than the screen is shown filling it
        fw /= over; fh /= over
        val w = width * fw; val h = height * fh
        val x = (width - w) / 2; val y = (height - h) / 2
        paint.style = Paint.Style.FILL; paint.color = fill
        c.drawRoundRect(x, y, x + w, y + h, px(20f), px(20f), paint)

        val text = "${Math.round(value[0])} × ${Math.round(value[1])}"
        paint.color = onFill; paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        paint.textSize = minOf(px(30f), h * 0.4f, w / 7f)
        c.drawText(text, width / 2f, height / 2f - (paint.ascent() + paint.descent()) / 2, paint)
    }
}

// Frame generation as a row of frames: the game's own are filled, and the made ones grow in between them.
class GeneratedFrames(ctx: Context, on: Boolean, private val fill: Int) :
    MorphView(ctx, "framegen", floatArrayOf(if (on) 1f else 0f)) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun show(on: Boolean) = moveTo(floatArrayOf(if (on) 1f else 0f))

    override fun onMeasure(widthSpec: Int, heightSpec: Int) = setMeasuredDimension(MeasureSpec.getSize(widthSpec), px(48f).toInt())

    override fun onDraw(c: Canvas) {
        val n = 6
        val step = width / n.toFloat()
        val w = step * 0.4f
        for (i in 0 until n) {
            val x = i * step + step * 0.05f
            paint.style = Paint.Style.FILL; paint.color = fill
            c.drawRoundRect(x, 0f, x + w, height.toFloat(), px(10f), px(10f), paint)
            val h = height * value[0].coerceAtLeast(0f)
            if (h < px(2f)) continue
            val gx = i * step + step * 0.55f
            paint.style = Paint.Style.STROKE; paint.strokeWidth = px(2f)
            c.drawRoundRect(gx, (height - h) / 2 + px(1f), gx + w, (height + h) / 2 - px(1f), px(10f), px(10f), paint)
        }
    }
}
