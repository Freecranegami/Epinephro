package com.freecrane.adrenotest

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.view.animation.Interpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator

// Small drawings that show what a setting does and move from the old value to the new one.
// The last values drawn are kept here, so a page that is rebuilt after a change starts from where it was.
private val lastDrawn = HashMap<String, FloatArray>()

abstract class MorphView(ctx: Context, private val key: String, private var target: FloatArray) : View(ctx) {
    protected val value = (lastDrawn[key]?.takeIf { it.size == target.size } ?: target).copyOf()
    private var run: ValueAnimator? = null
    // the same move at an even pace, for anything that is read: a number counts straight to its target
    protected val steady = (lastDrawn["$key#"]?.takeIf { it.size == target.size } ?: target).copyOf()
    protected fun px(dp: Float) = dp * resources.displayMetrics.density
    // how long a move takes, how the shapes bounce, and how early the numbers arrive (1 = with the shapes)
    open val moveMs: Long get() = 450
    protected open val bounce: Interpolator get() = OvershootInterpolator(1.1f)
    protected open val countShare: Float get() = 1f

    // starts moving straight away, without waiting for the page to be drawn again; true if there was anything to move
    protected fun moveTo(next: FloatArray): Boolean {
        if (next.contentEquals(target)) return false
        target = next
        go()
        return true
    }

    private fun go() {
        run?.cancel()
        val from = value.copyOf()
        val fromSteady = steady.copyOf()
        val to = target.copyOf()
        if (from.contentEquals(to) && fromSteady.contentEquals(to)) { lastDrawn[key] = to; lastDrawn["$key#"] = to; return }
        run = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = moveMs
            interpolator = LinearInterpolator()     // numbers change at an even pace; only the shapes get the bounce
            val shape = bounce
            addUpdateListener {
                val s = it.animatedFraction
                val f = shape.getInterpolation(s)
                val n = (s / countShare).coerceAtMost(1f)
                for (i in value.indices) {
                    value[i] = from[i] + (to[i] - from[i]) * f
                    steady[i] = fromSteady[i] + (to[i] - fromSteady[i]) * n
                }
                lastDrawn["$key#"] = steady.copyOf()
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
    // linear and subpixel text: a number that changes size every frame must not snap from one hinted size to the next
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.LINEAR_TEXT_FLAG or Paint.SUBPIXEL_TEXT_FLAG)

    // a spring: well past the new size, back under it, and settled
    override val moveMs: Long get() = 700
    override val bounce: Interpolator get() = Interpolator { s -> if (s >= 1f) 1f else 1f - kotlin.math.exp(-5f * s) * kotlin.math.cos(11f * s) }
    override val countShare: Float get() = 0.7f

    fun show(w: Int, h: Int) = moveTo(floatArrayOf(w.toFloat(), h.toFloat()))

    // the view is bigger than the screen it draws, so that the picture has room to spring past a full screen
    private val room = 1.16f

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        setMeasuredDimension(w, (w.toLong() * screenH / screenW.coerceAtLeast(1)).toInt())
    }

    override fun onDraw(c: Canvas) {
        val width = this.width / room; val height = this.height / room      // the screen's outline
        val left = (this.width - width) / 2; val top = (this.height - height) / 2
        c.translate(left, top)
        val edge = px(1f)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = px(1.5f); paint.color = line
        paint.pathEffect = DashPathEffect(floatArrayOf(px(6f), px(5f)), 0f)
        c.drawRoundRect(edge, edge, width - edge, height - edge, px(20f), px(20f), paint)
        paint.pathEffect = null

        // a picture larger than the screen is shown filling it (judged by the steady size, so that the bounce is not cancelled)
        val over = maxOf(1f, steady[0] / screenW, steady[1] / screenH)
        val w = width * (value[0] / screenW / over).coerceIn(0f, room); val h = height * (value[1] / screenH / over).coerceIn(0f, room)
        val x = (width - w) / 2; val y = (height - h) / 2
        paint.style = Paint.Style.FILL; paint.color = fill
        c.drawRoundRect(x, y, x + w, y + h, px(20f), px(20f), paint)

        val text = "${Math.round(steady[0])} × ${Math.round(steady[1])}"
        paint.color = onFill; paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        paint.fontFeatureSettings = "tnum"      // equal-width digits, so the centred number does not shuffle sideways
        var sw = steady[0] / screenW; var sh = steady[1] / screenH
        val sOver = maxOf(1f, sw, sh); sw /= sOver; sh /= sOver
        paint.textSize = minOf(px(30f), height * sh * 0.4f, width * sw / 7f)
        c.drawText(text, width / 2f, height / 2f - (paint.ascent() + paint.descent()) / 2, paint)
    }
}

// Frame generation as a row of frames: the game's own are filled, and the made ones grow in between them
// (one, two or three after each of the game's, for 2x, 3x and 4x).
class GeneratedFrames(ctx: Context, on: Boolean, private var times: Int, private val fill: Int) :
    MorphView(ctx, "framegen", floatArrayOf(if (on) 1f else 0f)) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ROOM = 6f     // dp

    fun show(on: Boolean, times: Int) {
        if (this.times != times) { this.times = times; invalidate() }
        moveTo(floatArrayOf(if (on) 1f else 0f))
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) = setMeasuredDimension(MeasureSpec.getSize(widthSpec), px(48f + 2 * ROOM).toInt())

    override fun onDraw(c: Canvas) {
        val slot = width / 12f        // twelve places: each of the game's frames is followed by its made ones
        val w = slot * 0.8f
        val top = px(ROOM); val tall = height - 2 * top
        for (i in 0 until 12) {
            val x = i * slot + slot * 0.1f
            if (i % times == 0) {
                paint.style = Paint.Style.FILL; paint.color = fill
                c.drawRoundRect(x, top, x + w, top + tall, px(10f), px(10f), paint)
                continue
            }
            val h = tall * value[0].coerceAtLeast(0f)
            if (h < px(2f)) continue
            paint.style = Paint.Style.STROKE; paint.color = fill; paint.strokeWidth = px(2f)
            c.drawRoundRect(x, (height - h) / 2 + px(1f), x + w, (height + h) / 2 - px(1f), px(10f), px(10f), paint)
        }
    }
}
