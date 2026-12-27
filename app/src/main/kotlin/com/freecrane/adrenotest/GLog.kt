package com.freecrane.adrenotest

import android.util.Log

// This app's messages. A game running with Diagnostics on "Light" writes none; errors (Log.e) are always written.
object GLog {
    @Volatile var quiet = false
    fun v(tag: String, msg: String?): Int = if (quiet) 0 else Log.v(tag, msg.toString())
    fun d(tag: String, msg: String?): Int = if (quiet) 0 else Log.d(tag, msg.toString())
    fun i(tag: String, msg: String?): Int = if (quiet) 0 else Log.i(tag, msg.toString())
    fun w(tag: String, msg: String?): Int = if (quiet) 0 else Log.w(tag, msg.toString())
    fun w(tag: String, msg: String?, t: Throwable?): Int = if (quiet) 0 else Log.w(tag, msg.toString(), t)
}
