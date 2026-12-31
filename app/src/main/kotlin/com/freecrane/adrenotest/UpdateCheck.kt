package com.freecrane.adrenotest

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// Asks GitHub for the newest full release (pre-releases are not offered). Nothing is sent but the request itself, and
// nothing is downloaded or installed: the person is only shown the release page.
object UpdateCheck {
    private const val REPO = "https://github.com/Freecranegami/Epinephro/"
    private const val LATEST = "https://api.github.com/repos/Freecranegami/Epinephro/releases/latest"

    class Release(val tag: String, val name: String, val url: String)

    @Volatile var checkedThisRun = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("las_update", Context.MODE_PRIVATE)
    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean("check", true)
    fun setEnabled(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean("check", on).commit() }

    fun installed(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""

    // Blocking: call off the main thread. Throws if GitHub can't be reached or answers oddly.
    fun latest(): Release {
        val c = URL(LATEST).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000; c.readTimeout = 15_000
            c.setRequestProperty("User-Agent", "Epinephro")
            c.setRequestProperty("Accept", "application/vnd.github+json")
            if (c.responseCode != 200) throw IllegalStateException("GitHub answered with error ${c.responseCode}.")
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val tag = j.getString("tag_name")
            val url = j.getString("html_url")
            if (!url.startsWith(REPO)) throw IllegalStateException("GitHub gave an unexpected address.")
            return Release(tag, j.optString("name").ifEmpty { tag }, url)
        } finally { c.disconnect() }
    }

    // "v1.10" is newer than "1.9": the numbers are compared one by one, a missing one counting as 0
    fun newer(tag: String, installed: String): Boolean {
        fun parts(s: String) = s.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(tag); val b = parts(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}
