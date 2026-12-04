package com.freecrane.adrenotest

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import java.io.File

// The music library: audio files the user imported, played while a game runs (MusicService does the playing).
// Files are copied into files/music/, the list (order, on/off switch, title, artist) is files/music/index.txt.
// A game can follow the global switch, always play, or never play, and can have a playlist of its own.
object Music {
    private const val TAG = "GuestHost"
    class Track(val name: String, val enabled: Boolean, val title: String, val artist: String) {
        fun shown(): String = if (title.isNotBlank()) title else name.substringBeforeLast('.')
    }

    // loop modes
    const val LOOP_LIST = 0; const val LOOP_ONE = 1; const val LOOP_SHUFFLE = 2; const val LOOP_ONCE = 3
    val loopNames = listOf("Loop list", "Loop one", "Shuffle", "Play once")

    fun dir(ctx: Context) = File(ctx.filesDir, "music")
    private fun index(ctx: Context) = File(dir(ctx), "index.txt")
    private fun clean(s: String?) = (s ?: "").replace('\t', ' ').replace('\n', ' ').trim()

    private fun global(ctx: Context) = ctx.getSharedPreferences("las", Context.MODE_PRIVATE)
    fun on(ctx: Context) = global(ctx).getBoolean("music_on", false)
    fun setOn(ctx: Context, v: Boolean) { global(ctx).edit().putBoolean("music_on", v).commit() }
    fun loop(ctx: Context) = global(ctx).getInt("music_loop", LOOP_LIST).coerceIn(0, 3)
    fun setLoop(ctx: Context, v: Int) { global(ctx).edit().putInt("music_loop", v.coerceIn(0, 3)).commit() }
    fun volume(ctx: Context) = global(ctx).getInt("music_volume", 70).coerceIn(0, 100)
    fun setVolume(ctx: Context, v: Int) { global(ctx).edit().putInt("music_volume", v.coerceIn(0, 100)).commit() }
    fun keepAfter(ctx: Context) = global(ctx).getBoolean("music_keep", false)
    fun setKeepAfter(ctx: Context, v: Boolean) { global(ctx).edit().putBoolean("music_keep", v).commit() }

    // per game: 0 follow the global switch, 1 always, 2 never
    fun mode(ctx: Context, pkg: String) = Prefs.gameOnly(ctx, pkg).getInt("music_mode", 0).coerceIn(0, 2)
    fun setMode(ctx: Context, pkg: String, m: Int) { Prefs.gameOnly(ctx, pkg).edit().putInt("music_mode", m).commit() }
    fun custom(ctx: Context, pkg: String) = Prefs.gameOnly(ctx, pkg).getBoolean("music_custom", false)
    fun setCustom(ctx: Context, pkg: String, v: Boolean) { Prefs.gameOnly(ctx, pkg).edit().putBoolean("music_custom", v).commit() }
    fun picked(ctx: Context, pkg: String): Set<String> = Prefs.gameOnly(ctx, pkg).getStringSet("music_pick", emptySet()) ?: emptySet()
    fun setPicked(ctx: Context, pkg: String, name: String, on: Boolean) {
        val s = HashSet(picked(ctx, pkg)); if (on) s.add(name) else s.remove(name)
        Prefs.gameOnly(ctx, pkg).edit().putStringSet("music_pick", s).commit()
    }
    fun playsFor(ctx: Context, pkg: String) = when (mode(ctx, pkg)) { 1 -> true; 2 -> false; else -> on(ctx) }

    @Synchronized fun tracks(ctx: Context): List<Track> {
        val f = index(ctx)
        if (!f.exists()) return emptyList()
        return try {
            f.readLines().mapNotNull { l ->
                val p = l.split('\t')
                if (p.size < 4 || !File(dir(ctx), p[0]).isFile) null else Track(p[0], p[1] == "1", p[2], p[3])
            }
        } catch (t: Throwable) { emptyList() }
    }

    private fun write(ctx: Context, ts: List<Track>) {
        dir(ctx).mkdirs()
        val tmp = File(dir(ctx), "index.tmp")
        tmp.writeText(ts.joinToString("\n") { "${it.name}\t${if (it.enabled) "1" else "0"}\t${clean(it.title)}\t${clean(it.artist)}" } + "\n")
        index(ctx).delete(); tmp.renameTo(index(ctx))
    }

    @Synchronized fun setEnabled(ctx: Context, name: String, on: Boolean) {
        write(ctx, tracks(ctx).map { if (it.name == name) Track(it.name, on, it.title, it.artist) else it })
    }

    @Synchronized fun remove(ctx: Context, name: String) {
        File(dir(ctx), name).takeIf { it.parentFile == dir(ctx) }?.delete()
        write(ctx, tracks(ctx).filter { it.name != name })
        for (g in GameMeta.games(ctx)) if (name in picked(ctx, g)) setPicked(ctx, g, name, false)
    }

    private fun displayName(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (e: Exception) { null }

    // Copies the picked files into the library (a name already in it gets a number). Returns a message.
    fun import(ctx: Context, uris: List<Uri>): String {
        dir(ctx).mkdirs()
        var ok = 0; val bad = ArrayList<String>()
        for (u in uris) {
            val raw = (displayName(ctx, u) ?: u.lastPathSegment ?: "track").substringAfterLast('/').trim()
            if (raw.isEmpty() || raw == "." || raw == "..") { bad.add(raw); continue }
            try {
                var name = raw.replace('\t', ' ')
                val have = tracks(ctx).map { it.name }.toSet()
                var n = 2
                while (name in have || File(dir(ctx), name).exists()) { name = raw.substringBeforeLast('.', raw) + " ($n)" + (if (raw.contains('.')) "." + raw.substringAfterLast('.') else ""); n++ }
                val dst = File(dir(ctx), name)
                val tmp = File(dir(ctx), "$name.part")
                ctx.contentResolver.openInputStream(u)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
                tmp.renameTo(dst)
                var title = ""; var artist = ""
                try {
                    val r = MediaMetadataRetriever()
                    try {
                        r.setDataSource(dst.path)
                        title = clean(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE))
                        artist = clean(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST))
                        // not audio the phone can play: don't keep it
                        if (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION) == null) throw IllegalStateException("no duration")
                    } finally { try { r.release() } catch (_: Throwable) { } }
                } catch (t: Throwable) { dst.delete(); throw t }
                synchronized(this) { write(ctx, tracks(ctx) + Track(name, true, title, artist)) }
                ok++
            } catch (t: Throwable) { bad.add(raw); Log.w(TAG, "music: import of $raw failed: $t") }
        }
        return buildString {
            append(if (ok == 1) "Imported 1 track." else "Imported $ok tracks.")
            if (bad.isNotEmpty()) append(" Couldn't use: ${bad.joinToString(", ")}.")
        }
    }

    // The files to play for a game (or, with no game, for the library): the game's own picks, else every track switched on.
    fun playlist(ctx: Context, pkg: String?): List<File> {
        val all = tracks(ctx)
        val use = if (pkg != null && custom(ctx, pkg)) { val p = picked(ctx, pkg); all.filter { it.name in p } } else all.filter { it.enabled }
        return use.map { File(dir(ctx), it.name) }
    }

    // ---- called from the game process ----
    fun gameStarted(ctx: Context, pkg: String) {
        try {
            if (!playsFor(ctx, pkg)) { ctx.stopService(Intent(ctx, MusicService::class.java)); return }      // music left over from the game before
            if (playlist(ctx, pkg).isEmpty()) { Log.i(TAG, "music: on for this game but nothing to play"); return }
            val i = Intent(ctx, MusicService::class.java).setAction(MusicService.ACTION_START).putExtra("pkg", pkg)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            Log.i(TAG, "music: started for $pkg")
        } catch (t: Throwable) { Log.w(TAG, "music: could not start: $t") }
    }

    fun gameEnded(ctx: Context, pkg: String?) {
        try {
            if (keepAfter(ctx)) { ctx.startService(Intent(ctx, MusicService::class.java).setAction(MusicService.ACTION_DETACH)); return }
            ctx.stopService(Intent(ctx, MusicService::class.java))
        } catch (t: Throwable) { Log.w(TAG, "music: could not stop: $t") }
    }
}
