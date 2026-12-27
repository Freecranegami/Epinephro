package com.freecrane.adrenotest

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.File

// Android's download manager runs in another process and may only write to shared storage, so it refuses a game's
// private files folder. A download aimed there goes to a folder of ours on shared storage instead, and a link with
// the same name is put where the game will look for it.
object GuestDownloads {
    private const val TAG = "GuestHost"
    @Volatile private var watching = false
    private val linked = HashSet<String>()

    private fun staging(shared: File, id: String) = File(shared, "game-downloads/$id")

    // the folder a DownloadManager request is told to write into; mine = the game's own files folder
    fun dirFor(shared: File?, mine: File, id: String, type: String?): File {
        if (shared == null) return mine
        val root = staging(shared, id)
        val dir = if (type == null) root else File(root, type)
        dir.mkdirs()
        synchronized(linked) { linked.clear() }   // a file the game deleted and fetches again gets its link back
        watch(root, mine)
        GLog.i(TAG, "download: to ${dir.path}, linked into the game's files folder")
        return dir
    }

    // at launch: downloads that finished while the game was closed
    fun resume(app: Context, id: String) {
        val root = staging(app.getExternalFilesDir(null) ?: return, id)
        if (root.isDirectory) watch(root, File(app.filesDir, "guests/$id/ext/data/files"))
    }

    @Synchronized
    private fun watch(root: File, mine: File) {
        if (watching) return
        watching = true
        Thread {
            while (true) {
                try { link(root, mine) } catch (t: Throwable) { GLog.w(TAG, "download: link failed: $t") }
                try { Thread.sleep(500) } catch (t: InterruptedException) { return@Thread }
            }
        }.also { it.isDaemon = true; it.name = "las-downloads"; it.priority = Thread.MIN_PRIORITY }.start()
    }

    private fun link(root: File, mine: File) {
        for (f in root.walkTopDown()) {
            if (!f.isFile) continue
            val rel = f.relativeTo(root).path
            if (!synchronized(linked) { linked.add(rel) }) continue
            val at = File(mine, rel)
            at.parentFile?.mkdirs()
            // a real file of the game's own is never replaced; an old link of ours is already right
            if (!at.exists()) try { Os.symlink(f.path, at.path) } catch (t: Throwable) { GLog.w(TAG, "download: $rel: $t") }
        }
    }
}
