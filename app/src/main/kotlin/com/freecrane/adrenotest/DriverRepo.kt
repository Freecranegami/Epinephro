package com.freecrane.adrenotest

import android.content.Context
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

// Driver packages published as release files on GitHub. The app lists a repository's .zip files, downloads the chosen
// one into its cache, imports it (Drivers.import) and deletes the download.
object DriverRepo {
    class Repo(val title: String, val path: String, val builtIn: Boolean)
    class Asset(val name: String, val tag: String, val url: String, val size: Long)

    private val defaults = listOf(
        Repo("StevenMXZ", "StevenMXZ/Adreno-Tools-Drivers", true),
        Repo("KIMCHI", "K11MCH1/AdrenoToolsDrivers", true),
        Repo("Turnip 865z", "AlexSanz0902/turnip-sd865-z", true))

    private const val KEY = "driver_repos"
    private const val MAX_BYTES = 300L shl 20

    // the list is for the whole app, never per game
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("las", Context.MODE_PRIVATE)
    private fun added(ctx: Context): Set<String> = prefs(ctx).getStringSet(KEY, null)?.toSet() ?: emptySet()

    fun list(ctx: Context): List<Repo> = defaults + added(ctx).sortedBy { it.lowercase() }.map { Repo(it.substringBefore('/'), it, false) }

    // "owner/name", or a link to a page of the repository; null when it is neither
    fun parse(text: String): String? {
        val t = text.trim().removePrefix("https://").removePrefix("http://").removePrefix("www.").removePrefix("github.com/")
        val parts = t.split('/').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val owner = parts[0]
        val name = parts[1].removeSuffix(".git")
        val ok = Regex("[A-Za-z0-9_.-]+")
        return if (ok.matches(owner) && ok.matches(name)) "$owner/$name" else null
    }

    fun add(ctx: Context, path: String) {
        if (list(ctx).any { it.path.equals(path, true) }) return
        prefs(ctx).edit().putStringSet(KEY, added(ctx) + path).commit()
    }

    fun remove(ctx: Context, path: String) { prefs(ctx).edit().putStringSet(KEY, added(ctx) - path).commit() }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "Epinephro")
    }

    // the .zip files of the latest releases, newest first
    fun assets(path: String): List<Asset> {
        val c = open("https://api.github.com/repos/$path/releases?per_page=30")
        try {
            c.setRequestProperty("Accept", "application/vnd.github+json")
            when (val code = c.responseCode) {
                200 -> { }
                404 -> throw IllegalStateException("GitHub has no repository called $path.")
                403, 429 -> throw IllegalStateException("GitHub is limiting requests from your network. Try again in an hour.")
                else -> throw IllegalStateException("GitHub answered with error $code.")
            }
            val releases = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
            val out = ArrayList<Asset>()
            for (i in 0 until releases.length()) {
                val r = releases.getJSONObject(i)
                val files = r.optJSONArray("assets") ?: continue
                for (j in 0 until files.length()) {
                    val a = files.getJSONObject(j)
                    val name = a.optString("name")
                    val url = a.optString("browser_download_url")
                    if (name.endsWith(".zip", true) && url.startsWith("https://")) out.add(Asset(name, r.optString("tag_name"), url, a.optLong("size")))
                }
            }
            return out
        } finally { c.disconnect() }
    }

    private fun folder(ctx: Context) = File(ctx.cacheDir, "driver_download")

    // Downloads, imports and deletes the download. progress is 0..100. Returns the message of the import.
    fun install(ctx: Context, a: Asset, cancelled: () -> Boolean, progress: (Int) -> Unit, onImported: (Drivers.Info) -> Unit): String {
        val dir = folder(ctx)
        dir.deleteRecursively()                 // anything left by a download the app was closed during
        dir.mkdirs()
        val file = File(dir, a.name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
        try {
            val c = open(a.url)
            try {
                if (c.responseCode !in 200..299) return "Download failed: GitHub answered with error ${c.responseCode}."
                val total = c.contentLengthLong
                c.inputStream.use { input ->
                    file.outputStream().use { o ->
                        val buf = ByteArray(1 shl 16)
                        var done = 0L
                        var last = -1
                        while (true) {
                            if (cancelled()) return "Download cancelled."
                            val n = input.read(buf); if (n < 0) break
                            done += n
                            if (done > MAX_BYTES) return "That file is too large to be a driver."
                            o.write(buf, 0, n)
                            if (total > 0) {
                                val p = (done * 100 / total).toInt()
                                if (p != last) { last = p; progress(p) }
                            }
                        }
                        if (total > 0 && done < total) return "Download failed: the connection closed early."
                    }
                }
            } finally { c.disconnect() }
            return Drivers.import(ctx, android.net.Uri.fromFile(file), onImported)
        } catch (t: Throwable) {
            return "Download failed: ${t.message ?: t}"
        } finally {
            dir.deleteRecursively()
        }
    }
}
