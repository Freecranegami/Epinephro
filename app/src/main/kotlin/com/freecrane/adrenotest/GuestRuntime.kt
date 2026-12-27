package com.freecrane.adrenotest

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.util.Log
import java.io.File

// Everything a game needs before its own code runs: the custom driver opened, the Vulkan
// shim next to its libraries, a class loader over its APKs, and its resources.
// A guest process hosts one game, so the result is kept.
object GuestRuntime {

    private const val TAG = "GuestHost"
    const val EXTRA_PKG = "pkg"
    const val EXTRA_ACTIVITY = "activity"

    class Guest(
        val pkg: String,
        val id: String,       // the folder / settings name of this copy of the game (the package name for the first copy)
        val apk: File,
        val ai: ApplicationInfo,
        val res: Resources,
        val loader: GuestLoader,
        val obbDir: File) {
        // The game's own Application object, once started.
        @Volatile
        var app: Application? = null
    }

    // The proxy activities (see GuestProxies.kt): one per screen orientation kind. The game's own manifest picks.
    fun isProxy(name: String): Boolean = name == GuestProxyActivity::class.java.name ||
        name == GuestProxyPortrait::class.java.name || name == GuestProxySensor::class.java.name

    private val orient = HashMap<String, Map<String, Int>>()
    fun proxyFor(host: Context, apk: File, activity: String): Class<*> {
        val map = synchronized(orient) {
            orient.getOrPut(apk.path) {
                try {
                    val pi = host.packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_ACTIVITIES)
                    (pi?.activities ?: emptyArray()).associate { it.name to it.screenOrientation }
                } catch (t: Throwable) { emptyMap() }
            }
        }
        val o = map[activity] ?: -1
        val cls: Class<*> = when (o) {
            1, 7, 9, 12 -> GuestProxyPortrait::class.java              // portrait, sensorPortrait, reversePortrait, userPortrait
            2, 4, 10, 13 -> GuestProxySensor::class.java               // user, sensor, fullSensor, fullUser
            else -> GuestProxyActivity::class.java                     // landscape kinds, unspecified: as before
        }
        GLog.i(TAG, "proxy for $activity (orientation $o): ${cls.simpleName}")
        return cls
    }

    @Volatile
    var splitNames: Array<String> = emptyArray()

    @Volatile
    var current: Guest? = null
        private set

    fun nativeValue(root: File, key: String): String? {
        val f = File(root, "native.txt")
        if (!f.exists()) return null
        val v = f.readLines().firstOrNull { it.startsWith("$key=") }?.substring(key.length + 1)?.trim()
        return if (v.isNullOrEmpty()) null else v
    }

    // The game's own activity class (a NativeActivity subclass), or null when the game
    // uses plain NativeActivity or nothing was recorded at import time.
    fun nativeActivity(root: File): String? {
        val a = nativeValue(root, "activity") ?: return null
        return if (a == "android.app.NativeActivity") null else a
    }

    private fun mainLibPath(root: File, libDir: File): String? {
        val lib = nativeValue(root, "lib") ?: return null
        if (lib == "main") return null
        val candidates = listOf(
            File(libDir, "lib$lib.so"),
            File(libDir, lib),
            File(libDir, "lib" + lib.removePrefix("lib").removeSuffix(".so") + ".so"))
        return candidates.firstOrNull { it.exists() }?.path
    }

    @Synchronized
    fun prepare(app: Context, id: String): Guest {
        val pkg = id.substringBefore('@')     // the game's real package name; copies of a game are "<package>@<n>"
        current?.let {
            if (it.id == id) return it
            throw IllegalStateException("this process already runs ${it.id}")
        }
        val root = File(app.filesDir, "guests/$id")
        val apk = File(root, "base.apk")
        val libDir = File(root, "lib")
        if (!apk.exists()) throw IllegalStateException("game not imported: $id")

        Prefs.scope = id                  // this game's own settings, with the defaults behind them
        Overrides.apply(app, id)          // "Override files": same-named files in the game's folders are replaced first
        GLog.i(TAG, "settings: ${id} (${Prefs.gameOnly(app, id).all.size} of its own)")
        GuestLog.launched(app, id, Tweaks.logLevel(app))
        GuestDownloads.resume(app, id)
        GpuSpoof.apply(app)
        Tweaks.apply(app)
        PerfLog.start(app, try { Drivers.active(app).label } catch (t: Throwable) { "?" })
        GLog.i(TAG, "launch step 2 (real): custom driver")
        GLog.i(TAG, Util.syncAngle(app, root, Tweaks.angle(app)))
        Util.ensureShim(app, libDir)
        // Some games run one of their own libraries as a program (TDKR starts libqemu.so with Runtime.exec): that needs the execute bit,
        // which files unpacked from the APK don't get ("Cannot run program ... error=13, Permission denied").
        try { libDir.listFiles()?.forEach { if (it.isFile && it.name.endsWith(".so") && !it.canExecute()) it.setExecutable(true, false) } } catch (_: Throwable) { }
        val p = Util.paths(app, true)
        val status = Native.openCustom(p[0], p[1], p[2], p[3])
        if (status != "custom driver open") throw IllegalStateException(status)

        GLog.i(TAG, "launch step 3 (real): class loader and assets")
        val dexPath = Util.guestDexPath(root)
        for (f in dexPath.split(":")) File(f).setReadOnly()
        val dexOut = File(app.codeCacheDir, "guestdex").apply { mkdirs() }
        val nativeLib = mainLibPath(root, libDir)
        GLog.i(TAG, "native library: " + (nativeLib ?: "main (default)"))
        val loader = GuestLoader(
            dexPath, dexOut.path, libDir.path, Activity::class.java.classLoader, nativeLib)
        try {
            val sd = File(root, "splits")
            val list = sd.listFiles()?.sortedBy { it.name } ?: emptyList()
            GLog.i(TAG, "splits on disk: " + list.joinToString("; ") { f ->
                val n = try { java.util.zip.ZipFile(f).use { z ->
                    z.entries().asSequence().count { it.name.startsWith("assets/") } } } catch (t: Throwable) { -1 }
                "${f.name} ${f.length() / 1024}KB assets=$n"
            })
        } catch (t: Throwable) { GLog.w(TAG, "split listing failed: $t") }
        try { GuestAssetPacks.extractAll(root) }
        catch (t: Throwable) { GLog.w(TAG, "unpacking packs failed: $t") }
        GuestAssetPacks.prewarm(loader, root)
        try {
            fun ls(d: File, depth: Int): String = (d.listFiles()?.sortedBy { it.name } ?: emptyList()).joinToString(", ") {
                if (it.isDirectory) it.name + "/[" + (if (depth > 0) ls(it, depth - 1) else "...") + "]" else it.name + " " + it.length() / 1048576 + " MB"
            }.ifEmpty { "empty" }
            GLog.i(TAG, "obb folder (imported): " + ls(File(root, "obb"), 2))
            GLog.i(TAG, "obb folder (ext/obb): " + ls(File(root, "ext/obb"), 2))
        } catch (t: Throwable) { GLog.w(TAG, "obb listing failed: $t") }
        try { Native.installFileHooks(pkg, File(root, "ext").path) } catch (t: Throwable) { GLog.w(TAG, "file hooks failed: $t") }
        try { GLog.i(TAG, Native.installFindClassHook(loader)) }
        catch (t: Throwable) { GLog.w(TAG, "FindClass hook failed: $t") }
        // Build 58: no more thread snapshots. They signal every game thread, which interrupts the
        // game's own semaphore waits (that crashed its read worker and probably wedged its task system).

        val pm = app.packageManager
        val pi = pm.getPackageArchiveInfo(apk.path, PackageManager.GET_META_DATA)
            ?: throw IllegalStateException("can't read the game's APK")
        val ai = pi.applicationInfo ?: throw IllegalStateException("the game's APK has no application info")
        val splits = Util.guestSplits(root).map { it.path }.toTypedArray()
        ai.sourceDir = apk.path
        ai.publicSourceDir = apk.path
        if (splits.isNotEmpty()) {
            ai.splitSourceDirs = splits
            ai.splitPublicSourceDirs = splits
        }
        // Describe the splits the way Android does for an installed app, so libraries that ask
        // "which splits (asset packs) are installed?" see the ones that are on disk.
        val names = Util.guestSplits(root).map {
            it.name.removeSuffix(".apk").removePrefix("split_").removePrefix("split-")
        }.toTypedArray()
        splitNames = names
        try {
            val f = ApplicationInfo::class.java.getDeclaredField("splitNames")
            f.isAccessible = true
            f.set(ai, names)
        } catch (t: Throwable) { GLog.w(TAG, "could not set the split names: $t") }
        GLog.i(TAG, "split names: " + names.joinToString(","))
        ai.nativeLibraryDir = libDir.path
        ai.dataDir = File(app.filesDir, "guestdata/$id").apply { mkdirs() }.path
        val res = pm.getResourcesForApplication(ai)
        try {
            GLog.i(TAG, "assets seen by the game: " +
                (res.assets.list("")?.sorted()?.joinToString(",") ?: "none"))
            for (f in Util.guestSplits(root)) {
                java.util.zip.ZipFile(f).use { z ->
                    val first = z.entries().asSequence().filter { it.name.startsWith("assets/") && !it.isDirectory }.take(3).toList()
                    for (e in first) {
                        val rel = e.name.removePrefix("assets/")
                        val ok = try {
                            res.assets.open(rel, android.content.res.AssetManager.ACCESS_STREAMING).use { it.read() }
                            "readable"
                        } catch (t: Throwable) { "NOT readable: " + t.javaClass.simpleName }
                        GLog.i(TAG, "asset in ${f.name}: $rel ${e.size / 1024}KB method=${e.method} -> $ok")
                    }
                }
            }
        } catch (t: Throwable) { GLog.w(TAG, "asset check failed: $t") }
        GLog.i(TAG, "game application class: ${ai.className ?: "none"}, " +
            "target SDK ${ai.targetSdkVersion}, splits ${splits.size}")

        GLog.i(TAG, "native.txt: lib=${nativeValue(root, "lib") ?: "-"} " +
            "func=${nativeValue(root, "func") ?: "-"} activity=${nativeValue(root, "activity") ?: "-"}")

        val g = Guest(pkg, id, apk, ai, res, loader, File(root, "obb").apply { mkdirs() })
        current = g
        setProcessName(g)
        // Android builds the Application object (and attaches its context) first, then starts the providers, then calls
        // Application.onCreate. Providers such as androidx.startup read resources through getApplicationContext().
        GuestPm.installGlobal(app, g)
        createGameApplication(app, g)
        startProviders(app, g)
        startGameApplication(g)
        return g
    }

    // Android creates every ContentProvider in the manifest before the Application starts. Many libraries start themselves
    // that way (Firebase, androidx.startup, ad and analytics SDKs, lifecycle). Nothing does that for an imported game, so a
    // game calling into them finds them uninitialised and crashes. Create the game's own providers here, in the same
    // order Android would (highest initOrder first); one that fails is skipped and logged.
    // Libraries decide whether they are in the main process by comparing the process name with the package name
    // (Application.getProcessName / ActivityThread.currentProcessName); in the game process that name is ours
    // (":guest"), so Firebase, ad, analytics and login SDKs would think they run in a side process and skip their set-up.
    private fun setProcessName(g: Guest) {
        try {
            val at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null)
            val bd = at.javaClass.getDeclaredField("mBoundApplication").apply { isAccessible = true }.get(at)
            bd.javaClass.getDeclaredField("processName").apply { isAccessible = true }.set(bd, g.pkg)
            GLog.i(TAG, "process name for the game: ${g.pkg} (Application.getProcessName: ${Application.getProcessName()})")
        } catch (t: Throwable) { GLog.w(TAG, "process name: $t") }
    }

    // Make an already attached provider answer content lookups of its authority in this process. The provider is
    // attached with the game's own context first (so its resources and package are the game's); registering it with
    // a holder stops ActivityThread from building a second copy of it with a context of its own, which could not
    // read the game's resources (androidx.startup: "String resource ID ... not found").
    private fun registerProvider(cp: android.content.ContentProvider, c: Context, p: android.content.pm.ProviderInfo): Boolean {
        return try {
            val at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null)
            val m = at.javaClass.declaredMethods.first { it.name == "installProvider" && it.parameterTypes.size == 6 }
            m.isAccessible = true
            val hc = Class.forName("android.app.ContentProviderHolder")
            val holder = hc.getConstructor(android.content.pm.ProviderInfo::class.java).newInstance(p)
            hc.getField("provider").set(holder, android.content.ContentProvider::class.java.getMethod("getIContentProvider").invoke(cp))
            hc.getField("noReleaseNeeded").setBoolean(holder, true)
            m.invoke(at, c, holder, p, false, true, true) != null
        } catch (t: Throwable) { GLog.w(TAG, "provider registration: ${(t.cause ?: t)}"); false }
    }

    private fun startProviders(host: Context, g: Guest) {
        if (!Tweaks.stubs(host)) { GLog.i(TAG, "startup providers: off"); return }
        try {
            val pi = host.packageManager.getPackageArchiveInfo(g.apk.path, PackageManager.GET_PROVIDERS or PackageManager.GET_META_DATA)
            val list = (pi?.providers ?: emptyArray()).filter {
                (it.processName == null || it.processName == g.pkg) && !it.name.startsWith("com.freecrane.adrenotest")
            }.sortedByDescending { it.initOrder }
            var ok = 0
            for (p in list) {
                try {
                    p.applicationInfo = g.ai
                    val cp = g.loader.loadClass(p.name).getDeclaredConstructor().newInstance() as android.content.ContentProvider
                    val gc = GuestContext(host, g)
                    // Register it with this process's ActivityThread like the system would, so a content lookup of its
                    // authority (the game's own FileProvider, Firebase, WorkManager...) finds it. Falls back to a plain attach.
                    cp.attachInfo(gc, p)
                    registerProvider(cp, gc, p)
                    ok++
                    GLog.i(TAG, "startup provider ${p.name}: started")
                } catch (t: Throwable) {
                    GLog.w(TAG, "startup provider ${p.name}: skipped (${(t.cause ?: t).javaClass.simpleName}: ${(t.cause ?: t).message})")
                }
            }
            GLog.i(TAG, "startup providers: $ok of ${list.size} started")
        } catch (t: Throwable) { GLog.w(TAG, "startup providers failed: $t") }
    }

    // Android starts the app's Application before any of its activities. Games keep
    // state there (and in statics it sets), so start the game's own one the same way.
    private fun createGameApplication(host: Context, g: Guest) {
        val name = g.ai.className
        val own = !(name.isNullOrEmpty() || name == "android.app.Application")
        try {
            val a = if (own) g.loader.loadClass(name).getDeclaredConstructor().newInstance() as Application else Application()
            val attach = ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            attach.isAccessible = true
            attach.invoke(a, GuestContext(host, g))
            g.app = a
            GLog.i(TAG, if (own) "game Application created: $name" else "game has no Application class of its own: plain one created")
        } catch (t: Throwable) {
            Log.e(TAG, "the game's Application could not be created", t)
            if (own) throw t
        }
    }

    private fun startGameApplication(g: Guest) {
        val a = g.app ?: return
        val name = g.ai.className
        if (name.isNullOrEmpty() || name == "android.app.Application") return
        GLog.i(TAG, "starting the game's Application: $name")
        try {
            a.onCreate()
            GLog.i(TAG, "game Application started")
        } catch (t: Throwable) {
            Log.e(TAG, "the game's Application failed to start", t)
            throw t
        }
    }
}
