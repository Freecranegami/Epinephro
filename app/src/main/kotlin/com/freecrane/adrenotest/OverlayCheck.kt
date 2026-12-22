package com.freecrane.adrenotest

import android.app.Activity
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager

// Both in-game overlays (performance card and on-screen controller) are small windows of their own. This watches each one
// after it is asked for: it logs whether the window really appeared and drew, and if it did not, tries once more as a
// system overlay window (needs "Display over other apps").
object OverlayCheck {
    fun watch(name: String, a: Activity, v: View, wanted: () -> Boolean) {
        var draws = 0
        val listener = ViewTreeObserver.OnPreDrawListener { draws++; true }
        v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(x: View) { x.viewTreeObserver.addOnPreDrawListener(listener) }
            override fun onViewDetachedFromWindow(x: View) { Log.i("GuestHost", "overlay: $name window removed") }
        })
        val decor = a.window.decorView
        decor.postDelayed({
            try {
                if (!wanted()) return@postDelayed            // the game was paused meanwhile and the overlay taken down
                report(name, a, v, draws)
                if (a.isFinishing || (v.isAttachedToWindow && v.isShown && v.width > 0 && draws > 0)) return@postDelayed
                if (!DrawOver.allowed(HostApp.instance) || Build.VERSION.SDK_INT < 26) {
                    Log.w("GuestHost", "overlay: $name is not on screen; allow Display over other apps to let it try another kind of window")
                    return@postDelayed
                }
                val old = v.layoutParams as? WindowManager.LayoutParams ?: run {
                    Log.w("GuestHost", "overlay: $name was never added to a window"); return@postDelayed
                }
                val lp = WindowManager.LayoutParams().apply { copyFrom(old) }
                lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                lp.token = null
                val wm = HostApp.instance.getSystemService(WindowManager::class.java)
                try { a.windowManager.removeViewImmediate(v) } catch (_: Throwable) { }
                wm.addView(v, lp)
                Log.i("GuestHost", "overlay: $name added again as a system overlay window")
                decor.postDelayed({ report(name, a, v, draws) }, 2000)
            } catch (t: Throwable) { Log.w("GuestHost", "overlay: $name check failed: $t") }
        }, 3000)
    }

    private fun report(name: String, a: Activity, v: View, draws: Int) {
        val at = IntArray(2)
        if (v.isAttachedToWindow) v.getLocationOnScreen(at)
        val d = a.window.decorView
        Log.i("GuestHost", "overlay: $name check: attached=${v.isAttachedToWindow} shown=${v.isShown} windowVisibility=${v.windowVisibility} " +
            "size=${v.width}x${v.height} at ${at[0]},${at[1]} drawn=$draws hw=${v.isHardwareAccelerated}; game window ${d.width}x${d.height} attached=${d.isAttachedToWindow}")
    }

    // A window that was moved to the system overlay type belongs to the app's window manager, not the activity's.
    fun remove(a: Activity, v: View) {
        val lp = v.layoutParams as? WindowManager.LayoutParams
        val wm = if (Build.VERSION.SDK_INT >= 26 && lp?.type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            HostApp.instance.getSystemService(WindowManager::class.java) else a.windowManager
        try { wm.removeViewImmediate(v) } catch (_: Throwable) { }
    }
}
