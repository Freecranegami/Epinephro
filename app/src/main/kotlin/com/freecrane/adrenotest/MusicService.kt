package com.freecrane.adrenotest

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.io.File

// Plays the music library with the framework's MediaPlayer (no extra library). It runs in the app's main process, so the
// game's memory is untouched and the music goes on if the game crashes. It never asks for audio focus: the game's own sound
// is not paused or lowered. Controls are in the media notification (also shown on the lock screen) and on headset buttons.
class MusicService : Service() {
    companion object {
        const val ACTION_START = "music.start"          // extra "pkg": the game it plays for, none = the whole library
        const val ACTION_STOP = "music.stop"
        const val ACTION_TOGGLE = "music.toggle"
        const val ACTION_NEXT = "music.next"
        const val ACTION_PREV = "music.prev"
        const val ACTION_LOOP = "music.loop"
        const val ACTION_DETACH = "music.detach"        // the game closed, keep playing as a plain player
        private const val CHANNEL = "music"
        private const val ID = 4417
        private const val TAG = "GuestHost"
        @Volatile var running = false
        @Volatile var playing = false
    }

    private val ui = Handler(Looper.getMainLooper())
    private var mp: MediaPlayer? = null
    private var list: List<File> = emptyList()
    private var idx = 0
    private var pkg: String? = null
    private var paused = false
    private var failures = 0
    private var session: MediaSession? = null
    private var art: Bitmap? = null
    private var artFor: String? = null
    private var title = ""
    private var artist = ""
    private var foreground = false
    private var prefs: SharedPreferences? = null
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "music_volume") applyVolume()
        if (key == "music_loop") { applyLoop(); update() }
    }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { if (!paused) pause() }
    }
    private var noisyOn = false

    // while a game is attached: the service stops by itself if the game's process is gone (a swipe-away, a crash)
    private val watch = object : Runnable {
        override fun run() {
            if (pkg != null && !guestAlive()) { Log.i(TAG, "music: the game process is gone, stopping"); stopSelf(); return }
            if (pkg != null) ui.postDelayed(this, 5000)
        }
    }
    private fun guestAlive(): Boolean = try {
        (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).runningAppProcesses?.any { it.processName == "$packageName:guest" } == true
    } catch (t: Throwable) { true }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        prefs = getSharedPreferences("las", MODE_PRIVATE).also { it.registerOnSharedPreferenceChangeListener(prefListener) }
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Music", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        session = MediaSession(this, "Epinephro music").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { if (paused) resume() }
                override fun onPause() { if (!paused) pause() }
                override fun onSkipToNext() { next(false) }
                override fun onSkipToPrevious() { prev() }
                override fun onStop() { stopSelf() }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent.getStringExtra("pkg"), intent.getBooleanExtra("gate", false))
            ACTION_TOGGLE -> if (paused) resume() else pause()
            ACTION_NEXT -> next(false)
            ACTION_PREV -> prev()
            ACTION_LOOP -> { Music.setLoop(this, (Music.loop(this) + 1) % 4) }
            ACTION_DETACH -> { if (mp == null) stopSelf() else { pkg = null; ui.removeCallbacks(watch); update() } }
            ACTION_STOP -> stopSelf()
            else -> if (mp == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun start(forGame: String?, gate: Boolean = false) {
        if (gate && forGame != null && !Music.playsFor(this, forGame)) { Log.i(TAG, "music: off for $forGame"); stopSelf(); return }
        val files = Music.playlist(this, forGame)
        Log.i(TAG, "music: starting, ${files.size} track(s)")
        foregroundNow(files.firstOrNull())               // the system wants this within seconds of startForegroundService
        if (files.isEmpty()) { stopSelf(); return }
        val same = mp != null && files.map { it.path } == list.map { it.path }
        pkg = forGame
        ui.removeCallbacks(watch)
        if (forGame != null) ui.postDelayed(watch, 5000)
        if (same) { if (paused) resume() else update(); return }
        list = files
        failures = 0
        val lastName = prefs?.getString("music_last_name", null)
        val lastPos = prefs?.getInt("music_last_pos", 0) ?: 0
        val at = list.indexOfFirst { it.name == lastName }
        if (Music.loop(this) == Music.LOOP_SHUFFLE && at < 0) play(rand(-1), 0)
        else if (at >= 0) play(at, lastPos) else play(0, 0)
    }

    private fun rand(not: Int): Int {
        if (list.size < 2) return 0
        var i: Int; do { i = (Math.random() * list.size).toInt() } while (i == not)
        return i
    }

    private fun play(i: Int, pos: Int) {
        releasePlayer()
        if (list.isEmpty()) { stopSelf(); return }
        idx = ((i % list.size) + list.size) % list.size
        val f = list[idx]
        loadMeta(f)
        paused = false
        try {
            val p = MediaPlayer()
            mp = p
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            p.setDataSource(f.path)
            p.setOnPreparedListener {
                if (mp !== p) return@setOnPreparedListener
                if (pos > 0 && pos < p.duration - 1500) p.seekTo(pos)
                applyVolume(); applyLoop()
                p.start(); failures = 0; playing = true
                update()
            }
            p.setOnCompletionListener { if (mp === p) next(true) }
            p.setOnErrorListener { _, w, e ->
                Log.w(TAG, "music: ${f.name} failed ($w, $e)")
                if (mp === p) { failures++; if (failures >= list.size) stopSelf() else next(true) }
                true
            }
            p.prepareAsync()
        } catch (t: Throwable) {
            Log.w(TAG, "music: could not open ${f.name}: $t")
            failures++
            if (failures >= list.size) stopSelf() else next(true)
        }
        update()
    }

    private fun next(auto: Boolean) {
        if (list.isEmpty()) return
        when (Music.loop(this)) {
            Music.LOOP_SHUFFLE -> play(rand(idx), 0)
            Music.LOOP_ONCE -> if (auto && idx == list.size - 1) stopSelf() else play(idx + 1, 0)
            Music.LOOP_ONE -> play(if (auto) idx else idx + 1, 0)       // (a one-track loop normally never reaches here)
            else -> play(idx + 1, 0)
        }
    }

    private fun prev() {
        val p = mp
        // like any player: a few seconds in, "previous" restarts the track
        if (p != null && !paused && try { p.currentPosition > 4000 } catch (_: Throwable) { false }) { p.seekTo(0); update(); return }
        play(if (Music.loop(this) == Music.LOOP_SHUFFLE) rand(idx) else idx - 1, 0)
    }

    private fun pause() {
        try { mp?.pause() } catch (_: Throwable) { }
        paused = true; playing = false
        savePos()
        update()
        if (foreground) { stopForeground(false); foreground = false }     // the notification stays, and can be swiped away
    }

    private fun resume() {
        try { mp?.start() } catch (_: Throwable) { }
        paused = false; playing = true
        update()
    }

    private fun applyVolume() {
        val v = Music.volume(this) / 100f
        val g = v * v                                   // a perceptual curve: the slider's middle is about half as loud
        try { mp?.setVolume(g, g) } catch (_: Throwable) { }
    }

    private fun applyLoop() { try { mp?.isLooping = Music.loop(this) == Music.LOOP_ONE } catch (_: Throwable) { } }

    private fun savePos() {
        try {
            val f = list.getOrNull(idx) ?: return
            val p = try { mp?.currentPosition ?: 0 } catch (_: Throwable) { 0 }
            prefs?.edit()?.putString("music_last_name", f.name)?.putInt("music_last_pos", p)?.apply()
        } catch (_: Throwable) { }
    }

    private fun releasePlayer() {
        val p = mp; mp = null
        if (p != null) try { p.setOnCompletionListener(null); p.setOnErrorListener(null); p.release() } catch (_: Throwable) { }
        playing = false
    }

    private fun loadMeta(f: File) {
        val t = Music.tracks(this).firstOrNull { it.name == f.name }
        title = t?.shown() ?: f.name.substringBeforeLast('.')
        artist = t?.artist ?: ""
        if (artFor == f.path) return
        artFor = f.path; art = null
        try {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(f.path)
                val b = r.embeddedPicture
                if (b != null) {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(b, 0, b.size, o)
                    var s = 1; while (o.outWidth / (s * 2) >= 512) s *= 2
                    art = BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s })
                }
            } finally { try { r.release() } catch (_: Throwable) { } }
        } catch (_: Throwable) { }
    }

    private fun pi(action: String, code: Int): PendingIntent =
        PendingIntent.getService(this, code, Intent(this, MusicService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun action(icon: Int, label: String, a: String, code: Int) =
        Notification.Action.Builder(Icon.createWithResource(this, icon), label, pi(a, code)).build()

    private fun build(): Notification {
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        b.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title.ifEmpty { "Music" })
            .setContentText(if (artist.isNotEmpty()) artist else "Epinephro")
            .setSubText(Music.loopNames[Music.loop(this)])
            .setContentIntent(open)
            .setDeleteIntent(pi(ACTION_STOP, 9))
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        art?.let { b.setLargeIcon(it) }
        b.addAction(action(android.R.drawable.ic_media_previous, "Previous", ACTION_PREV, 1))
        b.addAction(if (paused) action(android.R.drawable.ic_media_play, "Play", ACTION_TOGGLE, 2) else action(android.R.drawable.ic_media_pause, "Pause", ACTION_TOGGLE, 2))
        b.addAction(action(android.R.drawable.ic_media_next, "Next", ACTION_NEXT, 3))
        b.addAction(action(android.R.drawable.ic_menu_rotate, Music.loopNames[Music.loop(this)], ACTION_LOOP, 4))
        val st = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
        session?.sessionToken?.let { st.setMediaSession(it) }
        b.setStyle(st)
        return b.build()
    }

    private fun foregroundNow(f: File?) {
        if (f != null) loadMeta(f)
        val n = build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(ID, n)
            foreground = true
        } catch (t: Throwable) { Log.w(TAG, "music: could not go to the foreground: $t") }
    }

    private fun update() {
        try {
            val s = session
            if (s != null) {
                val pos = try { mp?.currentPosition ?: 0 } catch (_: Throwable) { 0 }
                val dur = try { mp?.duration ?: 0 } catch (_: Throwable) { 0 }
                s.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title).putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, dur.toLong()).apply { art?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }.build())
                s.setPlaybackState(PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP)
                    .setState(if (paused) PlaybackState.STATE_PAUSED else PlaybackState.STATE_PLAYING, pos.toLong(), 1f).build())
            }
            if (!paused && !noisyOn) { registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)); noisyOn = true }
            if (paused && noisyOn) { unregisterReceiver(noisy); noisyOn = false }
            val n = build()
            if (!paused && !foreground) foregroundNow(null)
            else getSystemService(NotificationManager::class.java).notify(ID, n)
        } catch (t: Throwable) { Log.w(TAG, "music: notification update failed: $t") }
    }

    override fun onDestroy() {
        savePos()
        ui.removeCallbacks(watch)
        releasePlayer()
        running = false
        try { prefs?.unregisterOnSharedPreferenceChangeListener(prefListener) } catch (_: Throwable) { }
        if (noisyOn) try { unregisterReceiver(noisy) } catch (_: Throwable) { }
        try { session?.release() } catch (_: Throwable) { }
        try { stopForeground(true) } catch (_: Throwable) { }
        try { getSystemService(NotificationManager::class.java).cancel(ID) } catch (_: Throwable) { }
        super.onDestroy()
    }
}
