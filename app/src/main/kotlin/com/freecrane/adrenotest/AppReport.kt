package com.freecrane.adrenotest

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File

// Why the app itself (not a game) last closed, in Epinephro/logs/latestappcrash.txt on the phone's storage. It is written
// when a Java crash happens and again every time the app is opened, so a user only has to reopen the app and send the file.
object AppReport {
    private const val TAG = "GuestHost"
    private fun crashFile(c: Context) = File(c.filesDir, "app_crash.txt")
    private fun stepFile(c: Context) = File(c.filesDir, "app_steps.txt")
    private fun now() = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())

    fun install(c: Context) {
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                crashFile(c).writeText("${now()} thread ${t.name}\n${Log.getStackTraceString(e)}".take(20_000))
                write(c)
            } catch (x: Throwable) { }
            next?.uncaughtException(t, e)
        }
    }

    // A note of what the app was about to do: the last one before a crash or a kill says where it stopped.
    @Synchronized
    fun step(c: Context, what: String) {
        GLog.i(TAG, "app step: $what")
        try {
            val f = stepFile(c)
            val old = if (f.exists()) f.readLines().takeLast(39) else emptyList()
            f.writeText((old + "${now()} $what").joinToString("\n", postfix = "\n"))
        } catch (t: Throwable) { }
    }

    fun write(c: Context): Boolean = try {
        val s = StringBuilder()
        val am = c.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val version = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (t: Throwable) { "?" }
        s.append("written ${now()}\n")
        s.append("app $version, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, memory ${mem.totalMem / 1048576} MB, free ${mem.availMem / 1048576} MB\n")

        s.append("\n--- how the app last closed (Android's record, newest first) ---\n")
        if (Build.VERSION.SDK_INT >= 30) {
            val list = am.getHistoricalProcessExitReasons(null, 0, 40).filter { it.processName == c.packageName }.take(8)
            if (list.isEmpty()) s.append("nothing recorded\n")
            val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
            for (e in list) s.append("${fmt.format(java.util.Date(e.timestamp))} pid ${e.pid}: ${reason(e.reason)}, status ${e.status}, importance ${e.importance}, rss ${e.rss / 1024} MB; ${e.description ?: ""}\n")
        } else s.append("needs Android 11 or newer\n")

        s.append("\n--- last steps in the app ---\n")
        s.append(stepFile(c).let { if (it.exists()) it.readText() else "none\n" })
        s.append("\n--- last Java crash of the app ---\n")
        s.append(crashFile(c).let { if (it.exists()) it.readText() else "none\n" })
        s.append("\n--- the phone's crash log for this app ---\n")
        s.append(crashLog())

        if (!GuestLog.ensureFolder()) false else { File(GuestLog.logDir(), "latestappcrash.txt").writeText(s.toString()); true }
    } catch (t: Throwable) {
        GLog.w(TAG, "app report: $t")
        false
    }

    private fun crashLog(): String = try {
        val p = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-b", "crash", "-t", "400").redirectErrorStream(true).start()
        p.inputStream.bufferedReader().readText().ifBlank { "empty\n" }
    } catch (t: Throwable) { "can't read it: $t\n" }

    private fun reason(r: Int) = when (r) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "closed itself"
        ApplicationExitInfo.REASON_SIGNALED -> "killed by a signal"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "killed: phone low on memory"
        ApplicationExitInfo.REASON_CRASH -> "CRASH (Java)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH (native)"
        ApplicationExitInfo.REASON_ANR -> "not responding"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "killed: used too many resources"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by the user"
        ApplicationExitInfo.REASON_OTHER -> "killed by the system"
        else -> "reason $r"
    }
}
