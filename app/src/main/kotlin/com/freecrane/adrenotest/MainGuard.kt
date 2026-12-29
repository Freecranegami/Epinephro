package com.freecrane.adrenotest

import android.os.Handler
import android.os.Looper
import android.util.Log

// The Play Store is not reachable from here, so Play Core calls the game makes (such as the "rate this game" prompt) fail with
// an error of a kind the game does not expect, and the game's own handler then throws on the main thread and the process dies.
// This lets the main thread carry on after those specific errors, and only those: anything else is rethrown as before.
object MainGuard {
    private fun expected(t: Throwable): Boolean {
        var e: Throwable? = t
        var depth = 0
        while (e != null && depth++ < 6) {
            // Android's own property cache can count one "uncork" too many after the package caches were refreshed (seen on Android 13); the
            // message is harmless and only the assertion kills the process, so it is skipped
            if (e is AssertionError && (e.message ?: "").contains("cork underflow")) return true
            // a toast that Android refuses because it carries the game's package name: the pop-up is lost, the game carries on
            if (e is SecurityException && (e.message ?: "").contains("not in UID") && t.stackTrace.any { it.className == "android.widget.ToastPresenter" }) return true
            if (e is ClassCastException) {
                val m = e.message ?: ""
                if (m.contains("play/core") || m.contains("play.core") || e.stackTrace.any { it.methodName.contains("showReviewDialog") }) return true
            }
            e = e.cause
        }
        return false
    }

    fun install() {
        guard(Handler(Looper.getMainLooper()))
        // Android's cache "uncork" runs on its shared background thread, so that one needs the same guard
        try {
            val h = Class.forName("com.android.internal.os.BackgroundThread").getDeclaredMethod("getHandler").invoke(null) as Handler
            guard(h)
        } catch (t: Throwable) { GLog.w("GuestHost", "guard: background thread not covered: $t") }
    }

    private fun guard(handler: Handler) {
        handler.post {
            while (true) {
                try {
                    Looper.loop()
                    break
                } catch (t: Throwable) {
                    if (!expected(t)) throw t
                    GLog.w("GuestHost", "guard: a harmless callback failure was skipped: $t")
                }
            }
        }
    }
}
