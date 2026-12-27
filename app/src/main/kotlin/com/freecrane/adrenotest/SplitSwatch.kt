package com.freecrane.adrenotest

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.drawable.Drawable

// The "Default" accent's swatch: a shape split corner to corner, its own colour above and white below, inside a thin
// rim so that the white half shows on a white card.
class SplitSwatch(private val rim: Drawable, private val fill: Drawable, private val inset: Int) : Drawable() {
    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP) }

    override fun draw(c: Canvas) {
        val b = bounds
        rim.bounds = b
        rim.draw(c)
        fill.setBounds(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
        val layer = c.saveLayer(RectF(b), null)
        fill.draw(c)
        val half = Path()
        half.moveTo(b.right.toFloat(), b.top.toFloat()); half.lineTo(b.right.toFloat(), b.bottom.toFloat())
        half.lineTo(b.left.toFloat(), b.bottom.toFloat()); half.close()
        c.drawPath(half, white)
        c.restoreToCount(layer)
    }

    override fun setAlpha(alpha: Int) { }
    override fun setColorFilter(colorFilter: ColorFilter?) { }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
