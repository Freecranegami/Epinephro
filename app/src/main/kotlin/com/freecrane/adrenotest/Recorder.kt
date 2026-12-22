package com.freecrane.adrenotest

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Screen recorder (video, and the game's sound through RecAudio), running in the game's process. The Vulkan layer (rec.c) copies each frame the game presents into the
// input surface of a hardware video encoder made here; this file makes the encoder, writes the MP4 and owns the recorder's own
// notification (a separate one from the music's) with Start and Stop. Files go to Epinephro/Screenrecords on the phone's storage.
object Recorder {
    private const val TAG = "GuestHost"
    private const val CHANNEL = "recorder"
    private const val NOTE_ID = 4418
    private const val ACT_START = "com.freecrane.adrenotest.REC_START"
    private const val ACT_STOP = "com.freecrane.adrenotest.REC_STOP"

    // ---- settings (per game, with the defaults behind them) ----
    fun enabled(ctx: Context) = Prefs.get(ctx).getBoolean("rec_on", false)
    fun setEnabled(ctx: Context, v: Boolean) { Prefs.get(ctx).edit().putBoolean("rec_on", v).commit() }
    val resNames = listOf("Same as the game", "1080p", "720p", "480p")
    fun res(ctx: Context) = Prefs.get(ctx).getInt("rec_res", 1).coerceIn(0, 3)
    fun setRes(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("rec_res", v).commit() }
    val fpsNames = listOf("30 fps", "60 fps")
    fun fps(ctx: Context) = Prefs.get(ctx).getInt("rec_fps", 1).coerceIn(0, 1)
    fun setFps(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("rec_fps", v).commit() }
    val qualityNames = listOf("Small file", "Balanced", "High quality")
    fun quality(ctx: Context) = Prefs.get(ctx).getInt("rec_quality", 1).coerceIn(0, 2)
    fun setQuality(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("rec_quality", v).commit() }
    val codecNames = listOf("Automatic (HEVC, else H.264)", "HEVC (H.265)", "H.264", "AV1 (only if the phone has it)")
    fun codec(ctx: Context) = Prefs.get(ctx).getInt("rec_codec", 0).coerceIn(0, 3)
    fun setCodec(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("rec_codec", v).commit() }

    fun outDir(): File = File(android.os.Environment.getExternalStorageDirectory(), "Epinephro/Screenrecords")

    // ---- the control file shared with the layer (see rec.c for the layout) ----
    private var ctl: ByteBuffer? = null
    private fun file(ctx: Context) = File(ctx.filesDir, "rec_ctl.bin")

    // Before the game's libraries load: the file, and the switch that makes the layer allow copies out of the game's swapchain.
    fun prepare(ctx: Context) {
        try {
            if (!enabled(ctx)) { android.system.Os.setenv("LAS_REC", "0", true); return }
            val f = file(ctx)
            RandomAccessFile(f, "rw").use { raf ->
                raf.setLength(4096)
                raf.seek(0); raf.write(ByteArray(256))
                ctl = raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, 4096).order(ByteOrder.LITTLE_ENDIAN)
            }
            ctl!!.putInt(0, 0x52454331)
            android.system.Os.setenv("LAS_REC", "1", true)
            android.system.Os.setenv("LAS_REC_CTL", f.path, true)
            Log.i(TAG, "recorder: switched on for this game (the controls are in a notification)")
        } catch (t: Throwable) { Log.w(TAG, "recorder: couldn't prepare: $t") }
    }

    // ---- state ----
    @Volatile private var recording = false
    @Volatile private var busy = false
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var surface: Surface? = null
    private var window = 0L
    private var drain: Thread? = null
    private var outFile: File? = null
    private var tmpFile: File? = null
    private var startedAt = 0L
    @Volatile private var withSound = false
    @Volatile private var videoBaseUs = -1L
    private var lastMsg = ""
    private var soundNote = ""
    private var gameName = "Game"
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.action) { ACT_START -> start(); ACT_STOP -> stop() }
        }
    }

    // The game's window is on screen: put the recorder's notification up (and listen for its buttons).
    fun attach(a: Activity) {
        try {
            val app = HostApp.instance
            if (!enabled(app) || ctl == null) return
            gameName = GameMeta.name(app, GuestRuntime.current?.id ?: Prefs.scope ?: "game")
            if (!registered) {
                val f = IntentFilter().apply { addAction(ACT_START); addAction(ACT_STOP) }
                if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED) else app.registerReceiver(receiver, f)
                registered = true
            }
            notifyState()
        } catch (t: Throwable) { Log.w(TAG, "recorder: no notification: $t") }
    }

    // The game was closed: finish the file and take the notification away.
    fun gameClosed() {
        try {
            if (recording) stopNow()
            val app = HostApp.instance
            RecAudio.quit(app)
            app.getSystemService(NotificationManager::class.java).cancel(NOTE_ID)
            if (registered) { try { app.unregisterReceiver(receiver) } catch (_: Throwable) { }; registered = false }
        } catch (_: Throwable) { }
    }

    private fun pi(code: Int, action: String): PendingIntent =
        PendingIntent.getBroadcast(HostApp.instance, code, Intent(action).setPackage(HostApp.instance.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    // With sound on, Start opens a small screen that asks for the sound permission once (see RecAudioActivity); otherwise it just starts.
    private fun startPi(): PendingIntent {
        val app = HostApp.instance
        if (!RecAudio.enabled(app)) return pi(1, ACT_START)
        return PendingIntent.getActivity(app, 3, Intent(app, RecAudioActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun notifyState() {
        val app = HostApp.instance
        val nm = app.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screen recorder", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(app, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(app)
        b.setSmallIcon(android.R.drawable.ic_menu_camera).setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        if (recording) {
            b.setContentTitle("Recording $gameName").setContentText(if (withSound) "Video and game sound. Tap Stop to save it." else "Video only. Tap Stop to save it.")
                .setShowWhen(true).setWhen(startedAt).setUsesChronometer(true)
                .addAction(Notification.Action.Builder(Icon.createWithResource(app, android.R.drawable.ic_media_pause), "Stop", pi(2, ACT_STOP)).build())
        } else {
            b.setContentTitle("Screen recorder").setContentText(if (lastMsg.isNotEmpty()) lastMsg else "Ready. Records $gameName${if (RecAudio.enabled(app)) " with its sound" else ""} into Epinephro/Screenrecords.")
                .addAction(Notification.Action.Builder(Icon.createWithResource(app, android.R.drawable.ic_media_play), "Start recording", startPi()).build())
        }
        nm.notify(NOTE_ID, b.build())
        if (Build.VERSION.SDK_INT >= 24 && !nm.areNotificationsEnabled()) Log.w(TAG, "recorder: Android has notifications turned off for this app, so its controls can't be seen")
    }

    private fun postStarting() {
        try {
            val app = HostApp.instance
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(app, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(app)
            b.setSmallIcon(android.R.drawable.ic_menu_camera).setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
                .setContentTitle("Starting to record $gameName").setContentText("Close this panel so the game keeps drawing.")
            app.getSystemService(NotificationManager::class.java).notify(NOTE_ID, b.build())
        } catch (t: Throwable) { Log.w(TAG, "recorder: notification: $t") }
    }

    // ---- start / stop ----
    fun start() {
        if (recording || busy) return
        busy = true
        Thread { try { startNow() } catch (t: Throwable) { Log.w(TAG, "recorder: couldn't start", t); fail("couldn't start: ${t.message ?: t}") } finally { busy = false } }.start()
    }

    fun stop() {
        if (!recording || busy) return
        busy = true
        Thread { try { stopNow() } catch (t: Throwable) { Log.w(TAG, "recorder: couldn't stop cleanly", t) } finally { busy = false } }.start()
    }

    private fun fail(why: String) {
        recording = false
        lastMsg = "Couldn't record: $why"
        try { codec?.stop() } catch (_: Throwable) { }
        try { codec?.release() } catch (_: Throwable) { }
        codec = null
        try { surface?.release() } catch (_: Throwable) { }
        surface = null
        if (window != 0L) { try { Native.recSurfaceRelease(window) } catch (_: Throwable) { }; window = 0L }
        try { muxer?.release() } catch (_: Throwable) { }
        muxer = null
        tmpFile?.delete(); tmpFile = null
        try { notifyState() } catch (_: Throwable) { }
    }

    private fun mimeOrder(pref: Int) = when (pref) { 1 -> listOf("video/hevc"); 2 -> listOf("video/avc"); 3 -> listOf("video/av01"); else -> listOf("video/hevc", "video/avc") }

    private fun findEncoder(mime: String): MediaCodecInfo? {
        val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }
        val hw = all.filter { Build.VERSION.SDK_INT < 29 || (it.isHardwareAccelerated && !it.isSoftwareOnly) }
        return hw.firstOrNull()                // a software encoder would fight the game for the CPU: not used
    }

    private fun startNow() {
        val app = HostApp.instance
        val c = ctl ?: throw IllegalStateException("not switched on for this game")
        gameName = GameMeta.name(app, GuestRuntime.current?.id ?: Prefs.scope ?: "game")
        // codec
        var mime = ""; var info: MediaCodecInfo? = null
        for (m in mimeOrder(codec(app))) { val i = findEncoder(m); if (i != null) { mime = m; info = i; break } }
        if (info == null) { fail("this phone has no hardware encoder for ${codecNames[codec(app)]}"); return }
        val caps = info.getCapabilitiesForType(mime)
        val vc = caps.videoCapabilities
        // size: the game's picture, scaled so its short side fits the choice
        var sw = c.getInt(36); var sh = c.getInt(40)
        if (sw <= 0 || sh <= 0) { val dm = app.resources.displayMetrics; sw = maxOf(dm.widthPixels, dm.heightPixels); sh = minOf(dm.widthPixels, dm.heightPixels) }
        val target = when (res(app)) { 1 -> 1080; 2 -> 720; 3 -> 480; else -> Int.MAX_VALUE }
        var scale = minOf(1f, target.toFloat() / minOf(sw, sh))
        val fps = if (fps(app) == 0) 30 else 60
        var w = 0; var h = 0
        for (t in 0 until 12) {
            val aw = maxOf(2, vc.widthAlignment); val ah = maxOf(2, vc.heightAlignment)
            w = (sw * scale).toInt() / aw * aw; h = (sh * scale).toInt() / ah * ah
            if (w > 0 && h > 0 && vc.isSizeSupported(w, h)) break
            scale *= 0.9f; w = 0
        }
        if (w <= 0) { fail("no supported video size for ${sw}x$sh"); return }
        val bpp = when (mime) { "video/hevc" -> doubleArrayOf(0.040, 0.060, 0.100); "video/av01" -> doubleArrayOf(0.032, 0.048, 0.080); else -> doubleArrayOf(0.065, 0.100, 0.160) }[quality(app)]
        val br = (w.toDouble() * h * fps * bpp).toInt().coerceIn(vc.bitrateRange.lower, vc.bitrateRange.upper)

        // output file: a hidden name until it is finished, so a half-written file is never taken for a video
        var dir = outDir()
        if (!(dir.isDirectory || dir.mkdirs()) || !dir.canWrite()) dir = File(app.getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES) ?: app.filesDir, "Screenrecords").also { it.mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val base = gameName.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').ifEmpty { "game" } + "_" + stamp
        val tmp = File(dir, "$base.mp4.recording"); val fin = File(dir, "$base.mp4")

        // encoder, trying the nicest settings first
        var cdc: MediaCodec? = null
        val tries = ArrayList<(MediaFormat) -> Unit>()
        tries.add { f -> profile(f, mime) }
        tries.add { _ -> }
        var lastErr: Throwable? = null
        for (extra in tries) {
            val f = MediaFormat.createVideoFormat(mime, w, h)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            f.setInteger(MediaFormat.KEY_BIT_RATE, br)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (caps.encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            try {
                f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            } catch (_: Throwable) { }
            extra(f)
            try {
                val k = MediaCodec.createByCodecName(info.name)
                k.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                cdc = k; break
            } catch (t: Throwable) { lastErr = t; Log.w(TAG, "recorder: encoder settings refused ($t), trying plainer ones") }
        }
        if (cdc == null) { fail("the encoder refused every setting (${lastErr?.message})"); return }
        codec = cdc
        val surf = cdc.createInputSurface()
        surface = surf
        cdc.start()
        window = Native.recSurface(surf)
        if (window == 0L) { fail("no window for the encoder's surface"); return }
        val mx = MediaMuxer(tmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = mx; tmpFile = tmp; outFile = fin

        // the sound first, so its start is never later than the picture's
        withSound = false; videoBaseUs = -1L
        if (RecAudio.enabled(app)) {
            val why = RecAudio.begin(app)
            if (why == null) withSound = true else { soundNote = "no sound ($why)"; Log.w(TAG, "recorder: recording without sound: $why") }
        }
        // tell the layer (it starts at the game's next frame)
        c.putLong(8, window); c.putInt(16, w); c.putInt(20, h); c.putInt(24, fps)
        c.putInt(32, 0)
        c.putInt(4, 1)
        Log.i(TAG, "recorder: asked the layer to record ${w}x$h at $fps fps, ${br / 1000} kbit/s, ${info.name} ($mime)")
        var waited = 0
        // Start is tapped from the notification shade, and some games stop drawing while it is open: wait for the next frame.
        postStarting()
        while (waited < 30000 && c.getInt(32) == 0) { Thread.sleep(50); waited += 50 }
        val st = c.getInt(32)
        if (st != 1) {
            val b = ByteArray(192); c.position(64); c.get(b); c.position(0)
            val msg = String(b).trim { it == '\u0000' || it <= ' ' }
            c.putInt(4, 2)
            if (withSound) { RecAudio.end(app); withSound = false }
            fail(if (st < 0 && msg.isNotEmpty()) msg else "the game drew no frame within 30 seconds. Close the notification panel after tapping Start")
            return
        }
        startedAt = System.currentTimeMillis()
        recording = true
        lastMsg = ""
        val d = Thread { drainLoop(cdc, mx) }
        drain = d; d.start()
        notifyState()
    }

    private fun profile(f: MediaFormat, mime: String) {
        when (mime) {
            "video/hevc" -> f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
            "video/avc" -> f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
        }
    }

    @Volatile private var gotFrames = false
    private fun drainLoop(k: MediaCodec, mx: MediaMuxer) {
        val bi = MediaCodec.BufferInfo()
        var track = -1; var started = false; var base = -1L; var n = 0
        gotFrames = false
        try {
            while (true) {
                val i = k.dequeueOutputBuffer(bi, 20000)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = mx.addTrack(k.outputFormat); mx.start(); started = true; continue }
                if (i < 0) continue
                val buf: ByteBuffer? = k.getOutputBuffer(i)
                if (bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bi.size = 0
                if (bi.size > 0 && started && buf != null) {
                    if (base < 0) { base = bi.presentationTimeUs; videoBaseUs = base }
                    bi.presentationTimeUs -= base
                    buf.position(bi.offset); buf.limit(bi.offset + bi.size)
                    mx.writeSampleData(track, buf, bi)
                    n++; gotFrames = true
                }
                k.releaseOutputBuffer(i, false)
                if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } catch (t: Throwable) { Log.w(TAG, "recorder: the encoder loop ended with $t") }
        Log.i(TAG, "recorder: $n video samples written")
    }

    private fun stopNow() {
        val c = ctl
        recording = false
        c?.putInt(4, 2)                                   // the layer stops copying at the game's next frame
        var waited = 0
        while (c != null && waited < 1500 && c.getInt(32) == 1) { Thread.sleep(30); waited += 30 }
        try { codec?.signalEndOfInputStream() } catch (t: Throwable) { Log.w(TAG, "recorder: end of stream: $t") }
        try { drain?.join(4000) } catch (_: Throwable) { }
        val had = gotFrames
        try { muxer?.stop() } catch (t: Throwable) { Log.w(TAG, "recorder: muxer stop: $t") }
        try { muxer?.release() } catch (_: Throwable) { }
        try { codec?.stop() } catch (_: Throwable) { }
        try { codec?.release() } catch (_: Throwable) { }
        try { surface?.release() } catch (_: Throwable) { }
        if (window != 0L) { try { Native.recSurfaceRelease(window) } catch (_: Throwable) { }; window = 0L }
        codec = null; muxer = null; surface = null; drain = null
        val t = tmpFile; val f = outFile
        tmpFile = null; outFile = null
        if (t != null && f != null) {
            var sound = false
            if (withSound) {
                val app = HostApp.instance
                val a = RecAudio.end(app)
                val st = RecAudio.startUs(app)
                if (a != null && had && st > 0 && videoBaseUs > 0) {
                    val joined = File(t.parentFile, f.name + ".joining")
                    Log.i(TAG, "recorder: sound starts ${(st - videoBaseUs) / 1000} ms after the first frame")
                    if (RecAudio.join(t, a, st - videoBaseUs, joined)) { t.delete(); joined.renameTo(t); sound = true }
                    else soundNote = "no sound (couldn't join it to the video)"
                } else if (had) soundNote = "no sound (nothing was captured)"
                a?.delete()
                withSound = false
            }
            if (had && t.exists() && t.length() > 0 && t.renameTo(f)) {
                lastMsg = "Saved ${f.name} (${Caches.fmt(f.length())}) in Epinephro/Screenrecords" + (if (sound) " with sound." else if (soundNote.isNotEmpty()) ". $soundNote." else ".")
                soundNote = ""
                Log.i(TAG, "recorder: saved ${f.path} (${f.length()} bytes)")
                try { android.media.MediaScannerConnection.scanFile(HostApp.instance, arrayOf(f.path), arrayOf("video/mp4"), null) } catch (_: Throwable) { }
            } else {
                t.delete()
                lastMsg = "Nothing was recorded (no frames reached the encoder)."
                Log.w(TAG, "recorder: no frames, nothing saved")
            }
        }
        try { notifyState() } catch (_: Throwable) { }
    }
}
