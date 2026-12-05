package com.freecrane.adrenotest

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

// The game's sound for the screen recorder. Android only lets an app capture the sound it plays through "playback capture", which
// needs the user's one-time OK (the system's screen-capture prompt) and runs in the app's main process, in RecAudioService. The
// game's process (Recorder) asks the service to begin and end, and joins the sound to the video with a plain copy (no re-encoding).
// The files they share are in files/rec_audio: a.m4a (the AAC sound), a.start (when it began, in the same clock the frames use),
// a.state ("started", "done" or "error: ...").
object RecAudio {
    private const val TAG = "GuestHost"
    fun supported() = Build.VERSION.SDK_INT >= 29
    fun enabled(ctx: Context) = supported() && Prefs.get(ctx).getBoolean("rec_audio", true)
    fun setEnabled(ctx: Context, v: Boolean) { Prefs.get(ctx).edit().putBoolean("rec_audio", v).commit() }

    fun dir(ctx: Context) = File(ctx.filesDir, "rec_audio").also { it.mkdirs() }
    fun f(ctx: Context, n: String) = File(dir(ctx), n)

    private fun state(ctx: Context): String = try { f(ctx, "a.state").readText().trim() } catch (_: Throwable) { "" }
    private fun wait(ctx: Context, ms: Int, until: (String) -> Boolean): String {
        var w = 0; var s = state(ctx)
        while (w < ms && !until(s)) { Thread.sleep(40); w += 40; s = state(ctx) }
        return s
    }

    // Game process: the sound starts now. Returns null when it runs, else why it doesn't.
    fun begin(ctx: Context): String? {
        for (n in listOf("a.m4a", "a.start", "a.state")) f(ctx, n).delete()
        try { ctx.startService(Intent(ctx, RecAudioService::class.java).setAction(RecAudioService.BEGIN)) } catch (t: Throwable) { return "the sound service didn't start" }
        val s = wait(ctx, 3500) { it.isNotEmpty() }
        return if (s == "started") null else if (s.startsWith("error")) s.removePrefix("error:").trim().ifEmpty { "sound capture failed" } else "the sound didn't start in time"
    }

    // Game process: the sound ends. Returns the finished sound file, or null.
    fun end(ctx: Context): File? {
        try { ctx.startService(Intent(ctx, RecAudioService::class.java).setAction(RecAudioService.END)) } catch (_: Throwable) { return null }
        val s = wait(ctx, 5000) { it == "done" || it.startsWith("error") }
        val a = f(ctx, "a.m4a")
        return if (s == "done" && a.length() > 0) a else null
    }

    fun startUs(ctx: Context): Long = try { f(ctx, "a.start").readText().trim().toLong() } catch (_: Throwable) { -1L }

    fun quit(ctx: Context) {
        try { if (RecAudioService.ready || state(ctx).isNotEmpty()) ctx.startService(Intent(ctx, RecAudioService::class.java).setAction(RecAudioService.QUIT)) } catch (_: Throwable) { }
    }

    // Copies the video and the sound into one MP4 without re-encoding. audioShiftUs: how much later than the video's first frame the
    // sound's first sample was taken (the sound's times are moved by it; what falls before the first frame is dropped).
    fun join(video: File, audio: File, audioShiftUs: Long, out: File): Boolean {
        val ev = MediaExtractor(); val ea = MediaExtractor()
        var mx: MediaMuxer? = null
        try {
            ev.setDataSource(video.path); ea.setDataSource(audio.path)
            val vi = (0 until ev.trackCount).first { ev.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
            val ai = (0 until ea.trackCount).first { ea.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
            ev.selectTrack(vi); ea.selectTrack(ai)
            mx = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val tv = mx.addTrack(ev.getTrackFormat(vi)); val ta = mx.addTrack(ea.getTrackFormat(ai))
            mx.start()
            val buf = ByteBuffer.allocate(6 shl 20)
            val bi = MediaCodec.BufferInfo()
            var lastVideo = 0L
            fun audioTime(): Long {
                while (true) {
                    val t = ea.sampleTime
                    if (t < 0) return -1
                    if (t + audioShiftUs >= 0) return t + audioShiftUs
                    ea.advance()
                }
            }
            var at = audioTime()
            while (true) {
                val vt = ev.sampleTime
                if (vt < 0) break
                if (at in 0..vt) {          // the sound sample comes first
                    buf.clear()
                    val n = ea.readSampleData(buf, 0)
                    if (n > 0) { bi.set(0, n, at, 0); mx.writeSampleData(ta, buf, bi) }
                    ea.advance(); at = audioTime()
                } else {
                    buf.clear()
                    val n = ev.readSampleData(buf, 0)
                    if (n > 0) {
                        bi.set(0, n, vt, if (ev.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        mx.writeSampleData(tv, buf, bi); lastVideo = vt
                    }
                    ev.advance()
                }
            }
            // the sound that belongs to the last frames
            while (at in 0..(lastVideo + 100_000)) {
                buf.clear()
                val n = ea.readSampleData(buf, 0)
                if (n > 0) { bi.set(0, n, at, 0); mx.writeSampleData(ta, buf, bi) }
                ea.advance(); at = audioTime()
            }
            mx.stop()
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "recorder: couldn't join video and sound: $t")
            try { mx?.release() } catch (_: Throwable) { }
            out.delete()
            return false
        } finally {
            try { ev.release() } catch (_: Throwable) { }
            try { ea.release() } catch (_: Throwable) { }
            try { mx?.release() } catch (_: Throwable) { }
        }
    }
}

// Main process. Holds the screen-capture permission and records the app's own playback (the game's sound and the music) to AAC.
class RecAudioService : Service() {
    companion object {
        const val PROJECT = "recaudio.project"; const val BEGIN = "recaudio.begin"; const val END = "recaudio.end"; const val QUIT = "recaudio.quit"
        private const val CHANNEL = "recaudio"; private const val ID = 4419; private const val TAG = "GuestHost"
        private const val RATE = 48000
        @Volatile var ready = false
    }
    private val ui = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var thread: Thread? = null
    @Volatile private var stopFlag = false

    override fun onBind(i: Intent?): IBinder? = null

    private fun state(s: String) {
        try {
            val d = RecAudio.dir(this); val t = File(d, "a.state.tmp")
            t.writeText(s); File(d, "a.state").delete(); t.renameTo(File(d, "a.state"))
        } catch (_: Throwable) { }
    }

    private fun foregroundNow() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Recorder sound", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("Recorder sound").setContentText("Ready to record the game's sound").setOngoing(true).setShowWhen(false).build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(ID, n)
        } catch (t: Throwable) { Log.w(TAG, "recorder sound: no foreground: $t") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            PROJECT -> {
                foregroundNow()
                try {
                    val code = intent.getIntExtra("code", 0)
                    @Suppress("DEPRECATION") val data = intent.getParcelableExtra<Intent>("data")
                    val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data!!)
                    p.registerCallback(object : MediaProjection.Callback() {
                        override fun onStop() { Log.i(TAG, "recorder sound: the permission ended"); projection = null; ready = false; finishCapture(); stopSelf() }
                    }, ui)
                    projection = p; ready = true
                    Log.i(TAG, "recorder sound: permission granted")
                } catch (t: Throwable) { Log.w(TAG, "recorder sound: projection failed: $t"); ready = false; stopSelf() }
            }
            BEGIN -> begin()
            END -> finishCapture()
            QUIT -> { finishCapture(); try { projection?.stop() } catch (_: Throwable) { }; projection = null; ready = false; stopSelf() }
            else -> if (!ready) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        val p = projection
        if (p == null || Build.VERSION.SDK_INT < 29) { state("error: the sound permission wasn't given"); return }
        if (thread != null) { state("started"); return }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { state("error: the microphone permission is needed for sound capture"); return }
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
                .addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUid(android.os.Process.myUid()).build()
            val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg).setAudioFormat(fmt).setBufferSizeInBytes(maxOf(min * 4, 65536)).build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); state("error: the sound recorder didn't start"); return }
            val enc = MediaCodec.createEncoderByType("audio/mp4a-latm")
            val mf = MediaFormat.createAudioFormat("audio/mp4a-latm", RATE, 2)
            mf.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            mf.setInteger(MediaFormat.KEY_BIT_RATE, 128000)
            mf.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            enc.configure(mf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            val mx = MediaMuxer(RecAudio.f(this, "a.m4a").path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            stopFlag = false
            val th = Thread { capture(rec, enc, mx) }
            thread = th
            th.start()
        } catch (t: Throwable) {
            Log.w(TAG, "recorder sound: couldn't start: $t")
            state("error: ${t.message ?: t}")
        }
    }

    private fun capture(rec: AudioRecord, enc: MediaCodec, mx: MediaMuxer) {
        val pcm = ByteArray(8192)
        val bi = MediaCodec.BufferInfo()
        var track = -1; var muxStarted = false; var frames = 0L; var wrote = 0
        fun drain(wait: Long): Boolean {                       // true at the end of the stream
            while (true) {
                val o = enc.dequeueOutputBuffer(bi, wait)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = mx.addTrack(enc.outputFormat); mx.start(); muxStarted = true; continue }
                if (o < 0) return false
                val b = enc.getOutputBuffer(o)
                if (bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bi.size = 0
                if (bi.size > 0 && muxStarted && b != null) { b.position(bi.offset); b.limit(bi.offset + bi.size); mx.writeSampleData(track, b, bi); wrote++ }
                enc.releaseOutputBuffer(o, false)
                if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
            }
        }
        try {
            rec.startRecording()
            val startUs = System.nanoTime() / 1000          // CLOCK_MONOTONIC, the clock the video frames carry
            RecAudio.f(this, "a.start").writeText(startUs.toString())
            state("started")
            Log.i(TAG, "recorder sound: capturing")
            while (!stopFlag) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n < 0) { Log.w(TAG, "recorder sound: read error $n"); break }
                if (n == 0) continue
                var off = 0
                while (off < n) {
                    val ii = enc.dequeueInputBuffer(10000)
                    if (ii < 0) { drain(0); continue }
                    val ib = enc.getInputBuffer(ii)!!
                    ib.clear()
                    val take = minOf(n - off, ib.capacity())
                    ib.put(pcm, off, take)
                    enc.queueInputBuffer(ii, 0, take, frames * 1_000_000L / RATE, 0)
                    frames += take / 4; off += take
                    drain(0)
                }
            }
            try { rec.stop() } catch (_: Throwable) { }
            while (true) {
                val ii = enc.dequeueInputBuffer(10000)
                if (ii >= 0) { enc.queueInputBuffer(ii, 0, 0, frames * 1_000_000L / RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM); break }
                drain(0)
            }
            var guard = 0
            while (!drain(20000) && guard++ < 200) { }
            if (muxStarted) mx.stop()
            state("done")
            Log.i(TAG, "recorder sound: $wrote sound samples written")
        } catch (t: Throwable) {
            Log.w(TAG, "recorder sound: capture failed: $t")
            state("error: ${t.message ?: t}")
        } finally {
            try { rec.release() } catch (_: Throwable) { }
            try { enc.stop() } catch (_: Throwable) { }
            try { enc.release() } catch (_: Throwable) { }
            try { mx.release() } catch (_: Throwable) { }
            thread = null
        }
    }

    private fun finishCapture() {
        val th = thread ?: return
        stopFlag = true
        Thread { try { th.join(6000) } catch (_: Throwable) { } }.start()
    }

    override fun onDestroy() {
        stopFlag = true
        ready = false
        try { projection?.stop() } catch (_: Throwable) { }
        try { stopForeground(true) } catch (_: Throwable) { }
        super.onDestroy()
    }
}

// Opened from the recorder's notification when sound is on: asks for the microphone permission (playback capture needs it) and the
// screen-capture OK once, then tells the game's process to start recording.
class RecAudioActivity : Activity() {
    private val REQ_MIC = 71; private val REQ_CAP = 72
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < 29) { go(); return }
        if (RecAudioService.ready) { go(); return }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_MIC)
        else capture()
    }
    private fun capture() {
        try { startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), REQ_CAP) } catch (t: Throwable) { Log.w("GuestHost", "recorder sound: no prompt: $t"); go() }
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_MIC && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) capture() else go()
    }
    @Deprecated("old result api")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAP && resultCode == RESULT_OK && data != null) {
            try { startForegroundService(Intent(this, RecAudioService::class.java).setAction(RecAudioService.PROJECT).putExtra("code", resultCode).putExtra("data", data)) } catch (t: Throwable) { Log.w("GuestHost", "recorder sound: $t") }
            Handler(Looper.getMainLooper()).postDelayed({ send() }, 900)     // the service needs a moment to hold the permission
            finishAndRemoveTask()
        } else go()
    }
    // start the recording (with whatever sound could be set up)
    private fun go() {
        Handler(Looper.getMainLooper()).postDelayed({ send() }, 500)
        finishAndRemoveTask()
    }
    private fun send() {
        val app = applicationContext
        try { app.sendBroadcast(Intent("com.freecrane.adrenotest.REC_START").setPackage(app.packageName)) } catch (_: Throwable) { }
    }
}
