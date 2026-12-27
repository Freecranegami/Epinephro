package com.freecrane.adrenotest

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.util.Log
import java.io.File

// This app's Application. In the game process it also watches for the game's own
// activity being created, so the game's context can be put in place before its code runs.
class HostApp : Application() {

    companion object {
        lateinit var instance: HostApp
            private set

        private val watchedApps = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Application, Boolean>())

        // Also follow the activities whose application is the game's own (or the plain stand-in made for it).
        fun watch(app: Application) {
            if (Build.VERSION.SDK_INT < 29 || app is HostApp || !watchedApps.add(app)) return
            app.registerActivityLifecycleCallbacks(GuestSwap)
        }
    }

    private fun inGuestProcess(): Boolean = try {
        File("/proc/self/cmdline").readText().trimEnd('\u0000').endsWith(":guest")
    } catch (t: Throwable) {
        false
    }

    // The game (and Play Core) reaches us through getApplicationContext(), so this app's own
    // package manager has to answer for the game too.
    override fun getPackageManager(): android.content.pm.PackageManager {
        val pm = super.getPackageManager()
        try {
            val g = GuestRuntime.current
            if (g != null && inGuestProcess()) GuestPm.install(pm, g)
        } catch (t: Throwable) {
            GLog.w("GuestHost", "host package manager hook failed: $t")
        }
        return pm
    }

    override fun bindService(service: android.content.Intent, conn: android.content.ServiceConnection, flags: Int): Boolean {
        if (GuestPm.blocksPlay(service)) return false
        return super.bindService(service, conn, flags)
    }

    override fun bindService(service: android.content.Intent, flags: Int, executor: java.util.concurrent.Executor,
                             conn: android.content.ServiceConnection): Boolean {
        if (GuestPm.blocksPlay(service)) return false
        return super.bindService(service, flags, executor, conn)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (inGuestProcess()) { GLog.i("GuestHost", "lifecycle: onTrimMemory level=$level"); try { GuestRuntime.current?.app?.onTrimMemory(level) } catch (t: Throwable) { } }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (inGuestProcess()) try { GuestRuntime.current?.app?.onConfigurationChanged(newConfig) } catch (t: Throwable) { }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (inGuestProcess()) { GLog.i("GuestHost", "lifecycle: onLowMemory"); try { GuestRuntime.current?.app?.onLowMemory() } catch (t: Throwable) { } }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // the app's own process only: games have their own log
        if (!File("/proc/self/cmdline").let { try { it.readText().trimEnd('\u0000').contains(':') } catch (t: Throwable) { true } }) {
            AppReport.install(this)
            Thread { AppReport.write(this) }.also { it.isDaemon = true; it.priority = Thread.MIN_PRIORITY }.start()
        }
        if (inGuestProcess()) {
            GuestLogFile.processStarted()
            GLog.quiet = Tweaks.light(this)   // until the game's own level is known
            HiddenApi.exemptAll()
            MainGuard.install()
            // this app targets API 28: sharing a file:// URI would kill the game with FileUriExposedException. A real install of an old game would not.
            try { android.os.StrictMode::class.java.getMethod("disableDeathOnFileUriExposure").invoke(null) } catch (t: Throwable) { }
            if (Build.VERSION.SDK_INT >= 29) registerActivityLifecycleCallbacks(GuestSwap)
        }
    }
}

private object GuestSwap : Application.ActivityLifecycleCallbacks {
    private val watched = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Activity, Boolean>())

    // API 29+: called after the activity is attached and before its onCreate.
    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
        GuestContext.install(activity)
        if (activity.javaClass.classLoader is GuestLoader) FocusGuard.install(activity)
        if (activity.javaClass.classLoader is GuestLoader && Tweaks.detailed(activity)) { GuestInspect.dump(activity, false); GuestInspect.probePlay(activity); GuestInspect.reflectPlay(activity); GuestInspect.packReport(activity) }
    }

    // The older Unity launcher (GuestActivity) is our own class, so it needs the window tweaks as well.
    private fun legacy(a: Activity) = a is GuestActivity

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (legacy(activity)) {
            Tweaks.applyWindow(activity)
            activity.window.decorView.postDelayed({ Tweaks.applyWindow(activity) }, 1500)
        }
        if (activity.javaClass.classLoader is GuestLoader) {
            GLog.i("GuestHost", "game activity created: " + activity.javaClass.name)
            Tweaks.applyWindow(activity)
            if (Tweaks.detailed(activity)) GuestInspect.dump(activity, true)
            activity.window.decorView.post {
                val v = activity.window.decorView
                GLog.i("GuestHost", "resolution: game window is ${v.width}x${v.height}")
            }
            activity.window.decorView.postDelayed({ Tweaks.applyWindow(activity) }, 1500)
        }
    }

    // Lifecycle events are logged so a black screen can be matched against pauses and surface loss.
    private fun life(what: String, a: Activity) { if (a.javaClass.classLoader is GuestLoader) GLog.i("GuestHost", "lifecycle: $what ${a.javaClass.simpleName}") }
    override fun onActivityStarted(activity: Activity) = life("started", activity)
    override fun onActivityResumed(activity: Activity) {
        life("resumed", activity)
        if (activity.javaClass.classLoader is GuestLoader || legacy(activity)) Tweaks.applyWindow(activity)
        if (activity is GuestActivity || activity.javaClass.classLoader is GuestLoader) PadOverlay.attach(activity)
        if (activity.javaClass.classLoader is GuestLoader || legacy(activity)) PerfOverlay.attach(activity)
        if (activity.javaClass.classLoader is GuestLoader || legacy(activity)) Recorder.attach(activity)
        if ((activity.javaClass.classLoader !is GuestLoader && !legacy(activity)) || watched.contains(activity)) return
        watched.add(activity)
        try {
            activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener { has ->
                GLog.i("GuestHost", "lifecycle: window focus=$has")
                if (has) Tweaks.applyWindow(activity)   // games set their own cut-out mode late; ours has to be the last word
            }
            activity.registerComponentCallbacks(object : android.content.ComponentCallbacks {
                override fun onConfigurationChanged(c: android.content.res.Configuration) {
                    GLog.i("GuestHost", "lifecycle: config changed: orientation=${c.orientation} ${c.screenWidthDp}x${c.screenHeightDp}dp density=${c.densityDpi} night=${c.uiMode and 0x30}")
                }
                override fun onLowMemory() {}
            })
        } catch (t: Throwable) { GLog.w("GuestHost", "focus watch failed: $t") }
    }
    override fun onActivityPaused(activity: Activity) {
        PerfOverlay.detach(activity); life("PAUSED", activity)
        // leaving the game (or a crash dialog) is the time the log is wanted: save it now
        if (activity.javaClass.classLoader is GuestLoader && !Tweaks.light(activity))
            Thread { try { GuestLog.saveLatest(activity.applicationContext ?: activity, false) } catch (t: Throwable) { } }.also { it.isDaemon = true; it.priority = Thread.MIN_PRIORITY }.start()
    }
    override fun onActivityStopped(activity: Activity) = life("STOPPED", activity)
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {
        PadOverlay.detach(activity); PerfOverlay.detach(activity); life("DESTROYED", activity)
        if (activity.isFinishing && (activity.javaClass.classLoader is GuestLoader || legacy(activity))) Recorder.gameClosed()
    }
}

// The phone's log buffer is small, so by the time the log is read after a long run the launch lines
// are gone. The game process keeps its own copy of the lines that matter in a file.
object GuestLogFile {
    private const val MAX = 4_000_000L
    fun file(ctx: android.content.Context) = File(ctx.filesDir, "guest-log.txt")

    private var since = ""
    private var started = false

    fun processStarted() { since = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date()) }

    // Not called at the Light level. The log is asked for from the start of the process, so the launch lines are in it.
    @Synchronized
    fun start(ctx: android.content.Context) {
        if (started) return
        started = true
        if (since.isEmpty()) processStarted()
        // the newest log is also kept on the phone's storage (Epinephro/logs): 30 s after the start, then every 2 minutes
        Thread {
            try { Thread.sleep(30_000); while (true) { GuestLog.saveLatest(ctx, false); Thread.sleep(120_000) } } catch (t: Throwable) { }
        }.also { it.isDaemon = true; it.name = "las-logsave"; it.priority = Thread.MIN_PRIORITY }.start()
        Thread {
            try {
                val f = file(ctx)
                if (f.exists() && f.length() > MAX) f.delete()
                // everything this process logs (the game's own messages say why it aborts), plus crash reports
                val pid = android.os.Process.myPid().toString()
                val p = ProcessBuilder("logcat", "-v", "threadtime", "-T", since, "--pid=$pid", "-b", "main", "-b", "crash")
                    .redirectErrorStream(true).start()
                val out = java.io.FileOutputStream(f, true)
                p.inputStream.bufferedReader().useLines { lines ->
                    for (l in lines) {
                        out.write((l + "\n").toByteArray()); out.flush()
                    }
                }
            } catch (t: Throwable) {
                GLog.w("GuestHost", "log capture failed: $t")
            }
        }.also { it.isDaemon = true; it.name = "las-logfile" }.start()
    }
}


// When the control centre or notification shade takes window focus, the game goes into its pause path and, on this
// phone with the custom driver, the GPU context is then invalidated by the kernel (kgsl EPROTO) and the screen
// stays black. With this guard the game is not told that it lost focus (it is still told when it gets it back),
// so it keeps rendering behind the shade. Real pauses (Home, screen off) still arrive through onPause.
object FocusGuard {
    private const val PREFS = "las"
    private const val KEY = "ignore_focus_loss"

    fun enabled(ctx: android.content.Context): Boolean =
        Prefs.get(ctx).getBoolean(KEY, true)

    fun set(ctx: android.content.Context, on: Boolean) {
        Prefs.get(ctx).edit().putBoolean(KEY, on).commit()
    }

    fun install(a: Activity) {
        try {
            if (!enabled(a.applicationContext ?: a)) { GLog.i("GuestHost", "focus guard: off"); return }
            val w = a.window
            val d = w.callback ?: return
            if (d is Guard) return
            w.callback = Guard(d)
            GLog.i("GuestHost", "focus guard: on (focus loss is not passed to the game)")
        } catch (t: Throwable) { GLog.w("GuestHost", "focus guard failed: $t") }
    }

    private class Guard(private val d: android.view.Window.Callback) : android.view.Window.Callback by d {
        private var swallowed = 0
        override fun onWindowFocusChanged(hasFocus: Boolean) {
            if (!hasFocus) {
                if (swallowed++ < 6) GLog.i("GuestHost", "focus guard: focus loss not passed to the game")
                return
            }
            d.onWindowFocusChanged(true)
        }
        override fun onPointerCaptureChanged(hasCapture: Boolean) = d.onPointerCaptureChanged(hasCapture)
        override fun onProvideKeyboardShortcuts(data: MutableList<android.view.KeyboardShortcutGroup>?, menu: android.view.Menu?, deviceId: Int) =
            d.onProvideKeyboardShortcuts(data, menu, deviceId)
    }
}
