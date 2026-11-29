package com.freecrane.adrenotest

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.File

// File replacement for a game. The user imports files into a game's "override" list. While the game's "Override files" switch is on,
// every start looks through the game's folders (its imported files and OBB, and its data folder) for files with the same name as an
// imported one and replaces them with the imported copy before anything of the game loads.
object Overrides {
    private const val TAG = "GuestHost"
    private const val KEY = "override_files"

    private fun id(pkg: String) = pkg.replace(Regex("[^A-Za-z0-9_.@-]"), "_")
    fun dir(ctx: Context, pkg: String) = File(ctx.filesDir, "overrides/" + id(pkg))

    fun enabled(ctx: Context, pkg: String): Boolean = Prefs.gameOnly(ctx, pkg).getBoolean(KEY, false)
    fun setEnabled(ctx: Context, pkg: String, on: Boolean) { Prefs.gameOnly(ctx, pkg).edit().putBoolean(KEY, on).commit() }

    fun list(ctx: Context, pkg: String): List<File> =
        dir(ctx, pkg).listFiles { f -> f.isFile }?.sortedBy { it.name.lowercase() } ?: emptyList()

    private fun displayName(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (e: Exception) { null }

    // copies the picked files into the game's list (a file with a name already in the list replaces it); returns a message
    fun import(ctx: Context, pkg: String, uris: List<Uri>): String {
        val d = dir(ctx, pkg); d.mkdirs()
        var ok = 0; val bad = ArrayList<String>()
        for (u in uris) {
            val raw = displayName(ctx, u) ?: u.lastPathSegment ?: "file"
            val name = raw.substringAfterLast('/').trim()
            if (name.isEmpty() || name == "." || name == "..") { bad.add(raw); continue }
            try {
                val tmp = File(d, "$name.part")
                ctx.contentResolver.openInputStream(u)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
                val dst = File(d, name)
                dst.delete()
                if (!tmp.renameTo(dst)) { tmp.copyTo(dst, true); tmp.delete() }
                ok++
            } catch (t: Throwable) { bad.add(raw); Log.w(TAG, "overrides: import of $raw failed", t) }
        }
        return buildString {
            append(if (ok == 1) "Imported 1 file." else "Imported $ok files.")
            if (bad.isNotEmpty()) append(" Couldn't read: ${bad.joinToString(", ")}.")
        }
    }

    fun remove(ctx: Context, pkg: String, name: String) { File(dir(ctx, pkg), name).takeIf { it.parentFile == dir(ctx, pkg) }?.delete() }

    private fun sameAs(a: File, b: File) = a.length() == b.length() && a.lastModified() == b.lastModified()

    // Called in the game process before the game loads anything. Does nothing when the switch is off or the list is empty.
    fun apply(ctx: Context, pkg: String) {
        try {
            if (!enabled(ctx, pkg)) return
            val ovr = list(ctx, pkg)
            if (ovr.isEmpty()) { Log.i(TAG, "overrides: on, but no files imported"); return }
            val byName = ovr.associateBy { it.name }
            val roots = listOf(File(ctx.filesDir, "guests/$pkg"), File(ctx.filesDir, "guestdata/$pkg"))
            val found = HashMap<String, Int>(); var replaced = 0; var current = 0; var failed = 0
            fun walk(f: File) {
                if (java.nio.file.Files.isSymbolicLink(f.toPath())) return
                if (f.isDirectory) { f.listFiles()?.forEach { walk(it) }; return }
                val o = byName[f.name] ?: return
                found[f.name] = (found[f.name] ?: 0) + 1
                if (sameAs(o, f)) { current++; return }
                val par = f.parentFile
                val fileWasRo = !f.canWrite(); val dirWasRo = par != null && !par.canWrite()
                try {
                    if (dirWasRo) par!!.setWritable(true)
                    f.setWritable(true)
                    val tmp = File(par, f.name + ".override-tmp")
                    o.copyTo(tmp, true)
                    tmp.setLastModified(o.lastModified())
                    f.delete()
                    if (!tmp.renameTo(f)) { tmp.copyTo(f, true); tmp.delete() }
                    f.setLastModified(o.lastModified())
                    replaced++
                    Log.i(TAG, "overrides: replaced ${f.path.removePrefix(ctx.filesDir.path)}")
                } catch (t: Throwable) {
                    failed++; Log.w(TAG, "overrides: couldn't replace ${f.path}", t)
                } finally {
                    if (fileWasRo) f.setReadOnly()
                    if (dirWasRo) par?.setWritable(false)
                }
            }
            for (r in roots) if (r.isDirectory) walk(r)
            val missing = byName.keys.filter { it !in found }
            Log.i(TAG, "overrides: $replaced replaced, $current already current, $failed failed" + if (missing.isNotEmpty()) "; not found in the game's folders: ${missing.joinToString(", ")}" else "")
        } catch (t: Throwable) { Log.w(TAG, "overrides: failed", t) }
    }
}
