package com.freecrane.adrenotest

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.TextView
import java.io.File

// Reads this app's own log, keeps only the last game launch, drops noise,
// and keeps the lines that matter when it has to shorten the text.
object GuestLog {

    private val dropTokens = listOf(
        "MiuiMagicPointer", "FramePredict", "PerfMonitor", "HandWriting",
        "ScrollerOptimization", "CompatibilityChangeReporter", "MiuiProcessManager",
        "IconCustomizer", "ForceDark", "MessageMonitor", "VRI[", "DecorView",
        "libEGL", "perf_hint", "libboost", "MirrorManager", "IS_CTS_MODE",
        "MULTI_WINDOW_ENABLED", "NetworkSecurityConfig", "GraphicsEnvironment",
        "OpenGLRenderer", "PerfDebugMonitorImpl", "ErrnoException: open failed",
        "libcore.io.", "BlockGuardOs", "ActivityThread.main", "RuntimeInit",
        "ZygoteInit", "reflect.Method.invoke", "Os.open(", "Linux.open(",
        "system_exposed_libraries", "SurfaceSyncer", "SurfaceView", "InsetsController",
        "RenderInspector", "MIUINDBG", "Perf    :", "GameSDKManager",
        "framework-connectivity", "PackageParser",
        "asset in ", "reflect impl methods", "NativeGameActivity methods", "audioTrackData",
        // big crash-report blocks we don't need
        "runtime.cc:761", "verification.cc", "MemMap", "NOTE:", "CRASH   :     x", "DEBUG   :     x",
        "CRASH   :     lr", "DEBUG   :     lr", "Tombstone written",
        // thousands of successful pack file lookups
        "native-open access(", "native-open stat("
    )

    // lines made for tracking down one particular problem: only in a Detailed log
    private val detailTokens = listOf("diag: ", "reflect ", "asset packs: call", "asset packs: location", "location factories", "snap[",
        "native-asset", "crash-mem", "crash-regs", "crash-code", "crash-match", "crash-recent", "crash-info", "read-fix",
        "probe ", "play probe", "ctx probe", "pack report")

    // what the game asks about the device: always shown first, never cut
    private val identityTokens = listOf("native-hw", "native-prop", "native-gl", "vkshim: GPU", "vkshim: driver", "GPU spoof", "tweaks:", "turnip env", "cas:", "epifx:", "epishaders:", "display:", "pad:", "sgsr:", "fxaa:", "resolution:", "lsfg:", "winfg:", "zerofg:", "driver in use", "file hooks", "native-model", "depthdiag:")

    private val important = listOf(
        " E ", " F ", "GuestHost", "GuestGame", "Unity", "JNI", "Abort", "signal", "vkshim",
        "CANNOT", "dlopen", "linker", "libvulkan", "libvkshim", "Vulkan", "vulkan", "ANGLE", "angle",
        "clns", "native-fail", "native-open", "crash-info", "crash-regs", "crash-code", "read-fix", "crash-mem", "crash-match", "crash-recent", "native-asset", "native-hw", "native-prop", "native-gl", "lifecycle", "native-stderr", "native-ioctl", "vkshim: kgsl", "vkshim: mem", "file hooks", "snap[", "native thread", "asset packs", "split names", "asset", "splits on disk", "FindClass", "pm ", "play probe", "ctx probe", "Fatal", "FATAL", "Exception", "Abort message", "JNI DETECTED", "pending exception"
    )

    // "diag: image WxH": only the ones that could be a render target (at least 600 wide)
    private fun it_big(l: String): Boolean {
        val m = Regex("diag: image (\\d+)x(\\d+)").find(l) ?: return false
        return m.groupValues[1].toInt() >= 600 && m.groupValues[2].toInt() >= 300
    }

    private val frameRe = Regex("#(\\d+) pc ")

    private fun isImportant(l: String): Boolean = important.any { l.contains(it) }

    // Why Android says the game process ended (needs Android 11+): tells a crash from a memory kill or a system kill,
    // which leave nothing in the normal log. Also the phone's RAM.
    private fun exitInfo(ctx: Context): String {
        val sb = StringBuilder("--- how the game process ended (Android's own record) ---\n")
        try {
            val mem = java.io.File("/proc/meminfo").readLines().filter { it.startsWith("MemTotal") || it.startsWith("MemAvailable") }
            sb.append("device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}, ${mem.joinToString(", ") { it.replace(Regex("\\s+"), " ") }}\n")
        } catch (t: Throwable) { }
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val list = am.getHistoricalProcessExitReasons(null, 0, 12).filter { it.processName.endsWith(":guest") }.take(3)
            if (list.isEmpty()) sb.append("(no record)\n")
            val reasons = mapOf(1 to "EXIT_SELF", 2 to "SIGNALED", 3 to "LOW_MEMORY", 4 to "CRASH", 5 to "CRASH_NATIVE", 6 to "ANR",
                7 to "INITIALIZATION_FAILURE", 8 to "PERMISSION_CHANGE", 9 to "EXCESSIVE_RESOURCE_USAGE", 10 to "USER_REQUESTED",
                11 to "USER_STOPPED", 12 to "DEPENDENCY_DIED", 13 to "OTHER", 14 to "FREEZER", 15 to "PACKAGE_STATE_CHANGE", 16 to "PACKAGE_UPDATED")
            for (e in list) {
                val t = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(e.timestamp))
                sb.append("$t pid ${e.pid}: ${reasons[e.reason] ?: e.reason.toString()}, status ${e.status}, importance ${e.importance}, rss ${e.rss / 1024} MB; ${e.description ?: ""}\n")
            }
        } catch (t: Throwable) { sb.append("(not available: $t)\n") }
        // the game's own crash reporter (GTA San Andreas mod loader) writes a backtrace into its data folder
        if (lastLevel(ctx) == 2) try {
            val now = System.currentTimeMillis()
            val f = java.io.File(ctx.filesDir, "guests").listFiles()?.map { java.io.File(it, "ext/data/aml_crashlog.txt") }
                ?.filter { it.exists() && now - it.lastModified() < 15 * 60_000 }?.maxByOrNull { it.lastModified() }
            if (f != null) {
                sb.append("--- the game's own crash report (${f.name}) ---\n")
                // the crashing thread comes first, then every other thread: keep the top, and show identical threads (idle workers) once
                val all = f.readLines().map { it.take(240) }
                val out = ArrayList<String>(all.take(45))
                val blocks = ArrayList<ArrayList<String>>()
                var cur = ArrayList<String>()
                for (l in all.drop(45)) { if (l.isBlank()) { if (cur.isNotEmpty()) blocks.add(cur); cur = ArrayList() } else cur.add(l) }
                if (cur.isNotEmpty()) blocks.add(cur)
                val counts = LinkedHashMap<String, Int>(); val first = HashMap<String, ArrayList<String>>()
                for (b in blocks) {
                    val key = b.drop(1).joinToString("\n") + (b.firstOrNull()?.substringBefore(" sysTid") ?: "")
                    counts[key] = (counts[key] ?: 0) + 1; first.putIfAbsent(key, b)
                }
                for ((k, c) in counts) {
                    val b = first[k]!!
                    out.add(""); out.addAll(b.take(12)); if (c > 1) out.add("   [this thread repeated x$c]")
                }
                sb.append(out.take(120).joinToString("\n")).append("\n")
            }
        } catch (t: Throwable) { }
        return sb.toString()
    }

    fun read(ctx: Context): String = readLog(ctx) + "\n" + exitInfo(ctx)

    // /storage/emulated/0/Epinephro/logs/latestguestlog.txt: the newest guest log, overwritten every time a log is made
    fun logDir(): File = File(android.os.Environment.getExternalStorageDirectory(), "Epinephro/logs")
    fun logFile(): File = File(logDir(), "latestguestlog.txt")
    fun ensureFolder(): Boolean = try { logDir().let { it.isDirectory || it.mkdirs() } } catch (t: Throwable) { false }

    // every game keeps its own last log
    fun gameFile(id: String): File = File(logDir(), "games/" + id.replace(Regex("[^A-Za-z0-9_.@-]"), "_") + ".txt")
    private fun marker(ctx: Context) = File(ctx.filesDir, "guest-log.game")
    fun launched(ctx: Context, id: String, level: Int) { try { marker(ctx).writeText("$id\n$level") } catch (t: Throwable) { } }
    private fun lastGame(ctx: Context): String? = try { marker(ctx).readLines().firstOrNull()?.ifEmpty { null } } catch (t: Throwable) { null }
    private fun lastLevel(ctx: Context): Int = try { marker(ctx).readLines()[1].toInt() } catch (t: Throwable) { Tweaks.logLevel(ctx) }

    fun save(text: String, id: String? = null): Boolean = try {
        if (!ensureFolder()) false else {
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            val tmp = File(logDir(), "latestguestlog.tmp")
            tmp.writeText("[saved $stamp]\n$text")
            if (!tmp.renameTo(logFile())) { logFile().writeText(tmp.readText()); tmp.delete() }
            if (id != null) { gameFile(id).parentFile?.mkdirs(); logFile().copyTo(gameFile(id), overwrite = true) }
            true
        }
    } catch (t: Throwable) { false }

    // withExit = false in the game process (the exit record there is the previous run's, and it is cheaper)
    fun saveLatest(ctx: Context, withExit: Boolean = true): Boolean = save(if (withExit) read(ctx) else readLog(ctx), lastGame(ctx))

    // the app's own screen: save when the game's raw log is newer than the saved one
    fun saveIfNewer(ctx: Context) {
        try {
            val id = lastGame(ctx) ?: return
            val changed = maxOf(GuestLogFile.file(ctx).lastModified(), marker(ctx).lastModified())
            val out = gameFile(id)
            if (out.exists() && out.lastModified() >= changed) return
            // Light mode keeps no log file: take what the phone's log still has, if the launch is still in it
            val text = read(ctx)
            if (text.contains("GuestHost: launch step 1")) save(text, id)
        } catch (t: Throwable) { }
    }

    private fun readLog(ctx: Context): String {
        val saved = GuestLogFile.file(ctx)
        // a file older than the last launch is from an earlier game (Light mode writes none)
        val fromFile = try {
            if (saved.exists() && saved.length() > 0 && saved.lastModified() >= marker(ctx).lastModified()) saved.readText() else null
        } catch (e: Throwable) { null }
        val raw = if (fromFile != null && fromFile.contains("GuestHost: launch step 1")) fromFile else try {
            val p = ProcessBuilder(
                "logcat", "-d", "-b", "main", "-b", "system", "-b", "crash", "-t", "30000",
                // only the tags that matter, so a long black screen does not push the launch out of range
                "*:S", "GuestHost:V", "PlayCore:V", "playcore:V", "libc:V", "DEBUG:V", "AndroidRuntime:V",
                "nativeloader:D", "ActivityThread:E", "art:W")
                .redirectErrorStream(true).start()
            p.inputStream.bufferedReader().readText()
        } catch (e: Throwable) {
            return "Can't read the log: $e"
        }
        val lines = raw.lines()
        val start = lines.indexOfLast { it.contains("GuestHost: launch step 1") }
        val level = lastLevel(ctx)
        val tail = (if (start >= 0) lines.subList(start, lines.size) else lines.takeLast(300))
            .filter { l -> level == 2 || detailTokens.none { l.contains(it) } }

        val kept = ArrayList<String>()
        for (l in tail) {
            if (dropTokens.any { l.contains(it) }) continue
            // crash reports: keep only the first frames of each backtrace
            val m = frameRe.find(l)
            if (m != null && (l.contains(" DEBUG ") || l.contains(" CRASH ")) &&
                m.groupValues[1].toInt() > 14) continue
            val cap = if (l.contains("GuestHost")) 700 else 220
            kept.add(if (l.length > cap) l.take(cap) else l)
        }

        val source = if (raw === fromFile) "file" else if (fromFile == null) "phone log, no game log file" else "phone log, game log file has no launch"
        // lines that repeat (polling) are shown once with a count
        val prefix = Regex("^\\S+\\s+\\S+\\s+\\d+\\s+\\d+\\s+[A-Z]\\s+")
        val seen = LinkedHashMap<String, Int>()
        val firstLine = HashMap<String, String>()
        val uniq = ArrayList<String>()
        for (l in kept) {
            val key = prefix.replaceFirst(l, "")
            val n = seen[key]
            if (n == null) { seen[key] = 1; firstLine[key] = l; uniq.add(key) } else seen[key] = n + 1
        }
        kept.clear()
        for (key in uniq) {
            val c = seen[key] ?: 1
            kept.add(if (c > 1) firstLine[key] + "   [x$c]" else firstLine[key]!!)
        }

        // dynamic-resolution diagnostics: own block, so they are neither capped with the identity lines
        // nor lost in the trim. Texture-sized "image" lines are summarised, not listed.
        val diagAll = kept.filter { it.contains("diag: ") }
        kept.removeAll { it.contains("diag: ") }
        val diag = diagAll.filter { !it.contains("diag: image ") && !it.contains("timestamps written") }.take(120) +
            diagAll.filter { it.contains("timestamps written") }.takeLast(15)
        val diagImages = diagAll.count { it.contains("diag: image ") }
        val diagBig = diagAll.filter { l -> it_big(l) }.take(40)
        val perfAll = kept.filter { it.contains("GuestHost: perf: ") }
        kept.removeAll { it.contains("GuestHost: perf: ") }
        val perfBlock = if (perfAll.isEmpty()) "" else "--- performance (latest totals) ---\n" + perfAll.takeLast(3).joinToString("\n") + "\n--- end of performance ---\n"
        val featureRe = Regex("GuestHost\\s*: (overlay|recorder)")
        val featureAll = kept.filter { featureRe.containsMatchIn(it) }
        kept.removeAll { featureRe.containsMatchIn(it) }
        val featureBlock = if (featureAll.isEmpty()) "" else "--- overlays and recorder ---\n" + featureAll.take(60).joinToString("\n") + "\n--- end ---\n"
        val identity = kept.filter { l -> identityTokens.any { l.contains(it) } }.take(90)
        kept.removeAll { l -> identityTokens.any { l.contains(it) } }
        val diagBlock = if (diagAll.isEmpty()) "" else
            "--- diag: scene sizes and GPU timers ($diagImages image sizes not listed) ---\n" +
            diag.joinToString("\n") + "\n" + (if (diagBig.isEmpty()) "" else "--- large images ---\n" + diagBig.joinToString("\n") + "\n") +
            "--- end of diag ---\n"
        // when that launch happened: an old log is easy to mistake for the new one
        val launchedAt = try {
            val m = Regex("^(\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d)").find(lines[start])
            if (m == null) "" else {
                val fmt = java.text.SimpleDateFormat("yyyy MM-dd HH:mm:ss", java.util.Locale.US)
                val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
                val t = fmt.parse("$year ${m.groupValues[1]}")!!.time
                val mins = (System.currentTimeMillis() - t) / 60000
                " (that launch started at ${m.groupValues[1]}, " + (if (mins < 1) "less than a minute ago" else if (mins < 120) "$mins min ago" else "${mins / 60} h ago") + ")"
            }
        } catch (e: Throwable) { "" }
        val version = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (t: Throwable) { "?" }
        val about = "[Epinephro $version, ${lastGame(ctx) ?: "no game yet"}, diagnostics: ${Tweaks.logLevels[level.coerceIn(0, 2)]}]\n"
        val header = about + if (start >= 0) "[log since the last game launch$launchedAt, from the $source]"
                     else "[no game launch found, showing the recent log, from the $source]"
        val idBlock = "--- device identity: what the game read and what it was told ---\n" +
            (if (identity.isEmpty()) "(nothing logged)\n" else identity.joinToString("\n") + "\n") + "--- end of identity ---\n" + featureBlock + perfBlock + diagBlock
        var text = header + "\n" + idBlock + kept.joinToString("\n")
        if (text.length > 22000) {
            // the lines right before the first fatal signal are the game's own last words
            val fatal = kept.indexOfFirst { it.contains("Fatal signal") }
            val from = if (fatal >= 0) maxOf(0, fatal - 80) else kept.size
            val trimmed = kept.filterIndexed { i, l ->
                (i >= from && i <= (if (fatal >= 0) fatal else kept.size)) || isImportant(l) || i >= kept.size - 40 }
            text = "$header [trimmed]\n" + idBlock + trimmed.joinToString("\n")
        }
        return if (text.length <= 22000) text
               else text.take(3000 + idBlock.length) + "\n...[cut]...\n" + text.takeLast(18000)
    }

    // id = null: the last game launched. Another game's button gets the log saved after that game's last run.
    fun copy(activity: Activity, out: TextView, id: String? = null) {
        out.text = "Reading game log..."
        Thread {
            val last = lastGame(activity)
            val stored = if (id != null && id != last) (try { gameFile(id).readText() } catch (t: Throwable) { null }) else null
            if (id != null && id != last && stored == null) {
                activity.runOnUiThread { out.text = "No log saved for this game yet. Start it, come back, and tap again." }
                return@Thread
            }
            val text = stored ?: read(activity)
            activity.runOnUiThread {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("game log", text))
                val saved = stored != null || save(text, id ?: last)
                val where = gameFile(id ?: last ?: "game").let { "Epinephro/logs/games/" + it.name }
                out.text = "Copied ${text.length} characters of the game log" +
                    (if (saved) " (it is also saved as $where on the phone's storage)" else " (could not save the file: allow storage access for Epinephro)") + ". " +
                    "Preview of the end:\n\n" + text.takeLast(1500)
            }
        }.start()
    }
}
