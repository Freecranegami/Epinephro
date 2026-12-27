package com.freecrane.adrenotest

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.File

// File replacement for a game. The user imports files into a game's "override" list. While the game's "Override files" switch is on,
// every start looks through the game's folders (its imported files and OBB, and its data folder) for files with the same name as an
// imported one and puts the imported copy in their place, before anything of the game loads.
// The originals are never lost: a file about to be replaced is first moved (a rename, so instant even for a big OBB) to a store
// outside the game's folders, and moved back when the switch is off at the next start, when the file leaves the list, or right away
// when the switch is turned off.
object Overrides {
    private const val TAG = "GuestHost"
    private const val KEY = "override_files"

    private fun id(pkg: String) = pkg.replace(Regex("[^A-Za-z0-9_.@-]"), "_")
    fun dir(ctx: Context, pkg: String) = File(ctx.filesDir, "overrides/" + id(pkg))
    fun origDir(ctx: Context, pkg: String) = File(ctx.filesDir, "overrides_orig/" + id(pkg))

    fun enabled(ctx: Context, pkg: String): Boolean = Prefs.gameOnly(ctx, pkg).getBoolean(KEY, false)
    fun setEnabled(ctx: Context, pkg: String, on: Boolean) { Prefs.gameOnly(ctx, pkg).edit().putBoolean(KEY, on).commit() }

    fun list(ctx: Context, pkg: String): List<File> =
        dir(ctx, pkg).listFiles { f -> f.isFile }?.sortedBy { it.name.lowercase() } ?: emptyList()

    // number of originals currently set aside
    fun savedCount(ctx: Context, pkg: String): Int = synchronized(this) { load(ctx, pkg).size }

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
            } catch (t: Throwable) { bad.add(raw); GLog.w(TAG, "overrides: import of $raw failed", t) }
        }
        return buildString {
            append(if (ok == 1) "Imported 1 file." else "Imported $ok files.")
            if (bad.isNotEmpty()) append(" Couldn't read: ${bad.joinToString(", ")}.")
        }
    }

    // ---- the store of originals: one line per replaced file, "override name <TAB> path under filesDir <TAB> saved name" ----
    private class Entry(val name: String, val rel: String, val bak: String)

    private fun manifest(ctx: Context, pkg: String) = File(origDir(ctx, pkg), "manifest.txt")

    private fun load(ctx: Context, pkg: String): MutableList<Entry> {
        val m = manifest(ctx, pkg)
        if (!m.exists()) return ArrayList()
        return m.readLines().mapNotNull { l -> l.split('\t').takeIf { it.size == 3 }?.let { Entry(it[0], it[1], it[2]) } }.toMutableList()
    }

    private fun save(ctx: Context, pkg: String, es: List<Entry>) {
        val d = origDir(ctx, pkg)
        if (es.isEmpty()) { manifest(ctx, pkg).delete(); d.delete(); return }
        d.mkdirs()
        val tmp = File(d, "manifest.tmp")
        tmp.writeText(es.joinToString("\n") { "${it.name}\t${it.rel}\t${it.bak}" } + "\n")
        manifest(ctx, pkg).delete()
        tmp.renameTo(manifest(ctx, pkg))
    }

    private fun moveFile(src: File, dst: File) {
        if (!src.renameTo(dst)) { src.copyTo(dst, true); src.delete() }
    }

    // puts back the original of every entry (of one override name only, when given); returns how many
    private fun restoreEntries(ctx: Context, pkg: String, es: MutableList<Entry>, only: (Entry) -> Boolean): Int {
        var n = 0
        val it = es.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (!only(e)) continue
            val bak = File(origDir(ctx, pkg), e.bak)
            val target = File(ctx.filesDir, e.rel)
            if (!bak.exists()) { it.remove(); continue }
            val par = target.parentFile
            val dirWasRo = par != null && par.exists() && !par.canWrite()
            try {
                par?.mkdirs()
                if (dirWasRo) par!!.setWritable(true)
                if (target.exists()) { target.setWritable(true); target.delete() }
                moveFile(bak, target)
                n++
                it.remove()
                GLog.i(TAG, "overrides: original put back: ${e.rel}")
            } catch (t: Throwable) {
                GLog.w(TAG, "overrides: couldn't put back ${e.rel}", t)
            } finally {
                if (dirWasRo) par?.setWritable(false)
            }
        }
        return n
    }

    // Puts the originals back. only = an override file name to restore just that one's originals, null for all of them.
    fun restore(ctx: Context, pkg: String, only: String? = null): Int = synchronized(this) {
        val es = load(ctx, pkg)
        if (es.isEmpty()) return 0
        val n = restoreEntries(ctx, pkg, es) { only == null || it.name == only }
        save(ctx, pkg, es)
        n
    }

    // takes a file out of the list and gives back the originals it had replaced
    fun remove(ctx: Context, pkg: String, name: String): Int {
        val d = dir(ctx, pkg)
        File(d, name).takeIf { it.parentFile == d }?.delete()
        return restore(ctx, pkg, name)
    }

    private fun sameAs(a: File, b: File) = a.length() == b.length() && a.lastModified() == b.lastModified()

    // Called in the game process before the game loads anything. With the switch off it puts every original back; with it on,
    // it replaces the matching files, keeping each original aside the first time.
    fun apply(ctx: Context, pkg: String) {
        try {
            synchronized(this) {
                val es = load(ctx, pkg)
                if (!enabled(ctx, pkg)) {
                    if (es.isNotEmpty()) { val n = restoreEntries(ctx, pkg, es) { true }; save(ctx, pkg, es); GLog.i(TAG, "overrides: off, $n original(s) put back") }
                    return
                }
                val ovr = list(ctx, pkg)
                val byName = ovr.associateBy { it.name }
                restoreEntries(ctx, pkg, es) { it.name !in byName }       // files that left the list
                if (ovr.isEmpty()) { save(ctx, pkg, es); GLog.i(TAG, "overrides: on, but no files imported"); return }
                val byRel = HashMap<String, Entry>(); for (e in es) byRel[e.rel] = e
                val roots = listOf(File(ctx.filesDir, "guests/$pkg"), File(ctx.filesDir, "guestdata/$pkg"))
                val found = HashSet<String>(); var replaced = 0; var current = 0; var failed = 0
                var seq = (es.maxOfOrNull { it.bak.substringBefore('_').toIntOrNull() ?: 0 } ?: 0) + 1
                val od = origDir(ctx, pkg)
                fun walk(f: File) {
                    if (java.nio.file.Files.isSymbolicLink(f.toPath())) return
                    if (f.isDirectory) { f.listFiles()?.forEach { walk(it) }; return }
                    val o = byName[f.name] ?: return
                    found.add(f.name)
                    if (sameAs(o, f)) { current++; return }
                    val rel = f.path.removePrefix(ctx.filesDir.path + "/")
                    val par = f.parentFile
                    val dirWasRo = par != null && !par.canWrite()
                    var added: Entry? = null; var bakFile: File? = null
                    try {
                        if (dirWasRo) par!!.setWritable(true)
                        if (byRel[rel] == null) {                           // first time: set the original aside
                            od.mkdirs()
                            val b = File(od, "${seq++}_${f.name}")
                            moveFile(f, b); bakFile = b
                            added = Entry(o.name, rel, b.name); es.add(added); byRel[rel] = added
                            save(ctx, pkg, es)                              // the entry is written before the copy, so a crash can still be undone
                        } else f.delete()
                        val tmp = File(par, f.name + ".override-tmp")
                        o.copyTo(tmp, true)
                        tmp.setLastModified(o.lastModified())
                        if (!tmp.renameTo(f)) { tmp.copyTo(f, true); tmp.delete() }
                        f.setLastModified(o.lastModified())
                        replaced++
                        GLog.i(TAG, "overrides: replaced $rel (original kept)")
                    } catch (t: Throwable) {
                        failed++; GLog.w(TAG, "overrides: couldn't replace ${f.path}", t)
                        val a = added; val b = bakFile
                        if (a != null && b != null && b.exists()) {          // undo: the original goes straight back
                            try { f.delete(); moveFile(b, f); es.remove(a); byRel.remove(rel); save(ctx, pkg, es) } catch (u: Throwable) { }
                        }
                    } finally {
                        if (dirWasRo) par?.setWritable(false)
                    }
                }
                for (r in roots) if (r.isDirectory) walk(r)
                val missing = byName.keys.filter { it !in found }
                GLog.i(TAG, "overrides: $replaced replaced, $current already current, $failed failed" + if (missing.isNotEmpty()) "; not found in the game's folders: ${missing.joinToString(", ")}" else "")
            }
        } catch (t: Throwable) { GLog.w(TAG, "overrides: failed", t) }
    }
}
