package com.freecrane.adrenotest

import android.content.ComponentName
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.util.Log
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap

// The game believes it is installed as its own package, but Android only knows this app.
// Questions the game asks Android about its own package ("is my asset-pack service
// enabled?", "what is my version?") would fail with "Unknown component" or
// NameNotFoundException, so they are answered from the game's own APK. Everything else
// goes to Android unchanged.
object GuestPm {
    private const val TAG = "GuestHost"
    private val hooked: MutableSet<PackageManager> =
        Collections.newSetFromMap(WeakHashMap<PackageManager, Boolean>())

    // A normally sideloaded copy of the game runs without Play's asset delivery: Play Core simply
    // finds no Play Store service to talk to. Make the guest see the same thing, instead of
    // letting Play answer a package it does not know with an error the game cannot handle.
    fun blocksPlay(intent: android.content.Intent?): Boolean {
        val pkg = intent?.component?.packageName ?: intent?.`package`
        val blocked = (pkg == "com.android.vending" || (isGoogle(pkg, intent?.action) && stubsOn())) && GuestRuntime.current != null
        if (blocked) GLog.i(TAG, "connection to Google services refused (the game sees them as not installed): " + (intent?.action ?: intent?.component))
        return blocked
    }

    // Google Play Services, the Play Store and friends. The game is not signed in as itself there, so a real one
    // on this phone would answer with errors the game cannot handle; the game is told they are not installed, which
    // every game must already handle (phones without Google services, sideloaded copies).
    private val googlePkgs = setOf("com.google.android.gms", "com.android.vending", "com.google.android.gsf",
        "com.google.android.play.games", "com.google.android.finsky", "com.google.android.apps.play.games")
    fun isGoogle(pkg: String?, action: String? = null): Boolean =
        (pkg != null && (pkg in googlePkgs || pkg.startsWith("com.google.android.gms."))) ||
        (action != null && (action.startsWith("com.google.android.gms.") || action.startsWith("com.android.vending.") ||
            action.startsWith("com.google.android.gsf.")))
    fun stubsOn(): Boolean = try { Tweaks.stubs(HostApp.instance) } catch (t: Throwable) { true }

    @Volatile
    private var logged = 0

    // Every package manager this process creates from now on, and the ones this app already made, answer for the
    // game. Android keeps ONE static cache of application-info answers shared by all of them, so a single lookup of
    // the game's package through a package manager that was not hooked (which says "not found") is remembered for
    // everyone, including the game's own libraries. Hook them all and drop whatever the cache already holds.
    private var cacheCleared = false

    @Synchronized
    fun installGlobal(host: android.content.Context, g: GuestRuntime.Guest) {
        try {
            install(host.packageManager, g)
            val at = Class.forName("android.app.ActivityThread")
            val sf = at.getDeclaredField("sPackageManager")
            sf.isAccessible = true
            val cur = sf.get(null)
            if (cur != null && !Proxy.isProxyClass(cur.javaClass)) {
                val iface = Class.forName("android.content.pm.IPackageManager")
                sf.set(null, Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), Hook(cur, g, host.packageManager)))
                GLog.i(TAG, "package manager hook installed for every package manager of this process")
            }
        } catch (t: Throwable) { GLog.w(TAG, "global package manager hook failed: $t") }
        if (cacheCleared) return
        cacheCleared = true
        // Empty only this process's copies. Android's own "invalidate" calls are for the system: an app may not write the
        // shared property behind them, and the attempt leaves a background thread to die later with "cork underflow".
        for (name in arrayOf("sApplicationInfoCache", "sPackageInfoCache")) {
            try {
                val f = PackageManager::class.java.getDeclaredField(name)
                f.isAccessible = true
                val cache = f.get(null) ?: continue
                cache.javaClass.getMethod("clear").invoke(cache)
            } catch (t: Throwable) { GLog.w(TAG, "could not clear $name: $t") }
        }
    }

    @Synchronized
    fun install(pm: PackageManager, g: GuestRuntime.Guest) {
        if (!hooked.add(pm)) return
        try {
            val f = pm.javaClass.getDeclaredField("mPM")
            f.isAccessible = true
            val orig = f.get(pm) ?: throw IllegalStateException("no package manager service")
            val iface = Class.forName("android.content.pm.IPackageManager")
            val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), Hook(orig, g, pm))
            f.set(pm, proxy)
            GLog.i(TAG, "package manager hook installed")
        } catch (t: Throwable) {
            GLog.w(TAG, "could not hook the package manager: $t")
        }
    }

    private fun note(m: Method, args: Array<out Any?>, what: String) {
        if (logged >= 60) return
        logged++
        val shown = args.joinToString(", ") {
            when (it) {
                is ComponentName -> it.flattenToShortString()
                is String, is Number, is Boolean -> it.toString()
                else -> it?.javaClass?.simpleName ?: "null"
            }
        }
        GLog.i(TAG, "pm ${m.name}($shown) $what")
    }

    private class Hook(
        private val orig: Any,
        private val g: GuestRuntime.Guest,
        private val pm: PackageManager
    ) : InvocationHandler {

        private val infos = HashMap<Long, PackageInfo>()

        private fun packageInfo(args: Array<out Any?>): PackageInfo? {
            val flags = (args.getOrNull(1) as? Number)?.toLong() ?: 0L
            synchronized(infos) {
                infos[flags]?.let { return it }
                return try {
                    val pi = pm.getPackageArchiveInfo(g.apk.path, flags.toInt()) ?: return null
                    pi.applicationInfo = g.ai
                    // An archive has no install record; a real install does. Games compare these to "now".
                    if (pi.firstInstallTime == 0L) {
                        val t = g.apk.lastModified()
                        pi.firstInstallTime = t
                        pi.lastUpdateTime = t
                    }
                    val sn = GuestRuntime.splitNames
                    if (sn.isNotEmpty()) {
                        pi.splitNames = sn
                        pi.splitRevisionCodes = IntArray(sn.size)
                    }
                    infos[flags] = pi
                    pi
                } catch (t: Throwable) {
                    GLog.w(TAG, "could not read the game's package info: $t")
                    null
                }
            }
        }

        private fun activityInfo(name: String): android.content.pm.ActivityInfo? = try {
            val pi = pm.getPackageArchiveInfo(g.apk.path, PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA)
            pi?.activities?.firstOrNull { it.name == name }?.also { it.applicationInfo = g.ai }
        } catch (t: Throwable) { null }

        override fun invoke(proxy: Any, m: Method, args: Array<out Any?>?): Any? {
            val a: Array<out Any?> = args ?: emptyArray()
            val cn = a.firstOrNull { it is ComponentName } as ComponentName?
            val mine = (cn != null && cn.packageName == g.pkg) || a.any { it is String && it == g.pkg }
            // The game's libraries build component names from whichever context they were given,
            // which can carry this app's package name with a class that only exists in the game.
            val gameComponent = cn != null &&
                (cn.packageName == g.pkg || !cn.className.startsWith("com.freecrane.adrenotest"))
            if (gameComponent && (m.name == "setComponentEnabledSetting" ||
                        m.name == "getComponentEnabledSetting")) {
                note(m, a, "-> game component, answered here")
                return if (m.name == "setComponentEnabledSetting") null
                       else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            }
            // Launcher wrappers (fastman92 and similar) read their own activity's meta-data to find the real game activity.
            // The system only knows our proxy activity, so answer from the game's manifest.
            if (m.name == "getActivityInfo" && cn != null &&
                (cn.packageName == g.pkg || GuestRuntime.isProxy(cn.className))) {
                val target = if (GuestRuntime.isProxy(cn.className))
                    (GuestRuntime.nativeValue(g.apk.parentFile!!, "activity") ?: cn.className) else cn.className
                val ai = activityInfo(target)
                if (ai != null) { note(m, a, "-> $target from the game's APK (meta-data ${ai.metaData?.size() ?: 0})"); return ai }
            }
            // Libraries such as androidx.startup look up the game's providers, services and receivers through the host
            // package's name (context.getPackageName() is ours), so Android says "not found" and the game's initializers
            // never run. Answer from the game's manifest.
            if (gameComponent && cn != null &&
                (m.name == "getProviderInfo" || m.name == "getServiceInfo" || m.name == "getReceiverInfo")) {
                try {
                    val pi = pm.getPackageArchiveInfo(g.apk.path,
                        PackageManager.GET_PROVIDERS or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or
                            PackageManager.GET_META_DATA)
                    val list: Array<out android.content.pm.ComponentInfo>? = when (m.name) {
                        "getProviderInfo" -> pi?.providers
                        "getServiceInfo" -> pi?.services
                        else -> pi?.receivers
                    }
                    val ci = list?.firstOrNull { it.name == cn.className }
                    if (ci != null) {
                        ci.applicationInfo = g.ai
                        note(m, a, "-> ${cn.className} from the game's APK (meta-data ${ci.metaData?.size() ?: 0})")
                        return ci
                    }
                } catch (t: Throwable) { GLog.w(TAG, "game component lookup failed: $t") }
            }
            // Questions about Google's packages: not installed.
            if (a.any { it is String && isGoogle(it) } && stubsOn()) {
                when (m.name) {
                    "getPackageInfo", "getApplicationInfo", "getActivityInfo", "getServiceInfo", "getReceiverInfo", "getProviderInfo",
                    "getPackageInfoVersioned" -> { note(m, a, "-> Google package: not installed"); return null }
                    "getPackageUid" -> { note(m, a, "-> Google package: not installed"); return -1 }
                    "getInstallerPackageName" -> { return null }
                }
            }
            if (mine) {
                when (m.name) {
                    "getComponentEnabledSetting" -> {
                        note(m, a, "-> default")
                        return PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                    }
                    "setComponentEnabledSetting" -> {
                        note(m, a, "-> ignored")
                        return null
                    }
                    "getPackageInfo" -> {
                        val pi = packageInfo(a)
                        if (pi != null) {
                            note(m, a, "-> from the game's APK")
                            return pi
                        }
                    }
                    "getApplicationInfo" -> {
                        note(m, a, "-> from the game's APK")
                        return g.ai
                    }
                    // Installed from Google Play, as a store-bought copy would say.
                    "getInstallerPackageName" -> if (stubsOn()) { note(m, a, "-> com.android.vending"); return "com.android.vending" }
                    "getInstallSourceInfo" -> if (stubsOn()) {
                        try {
                            val c = Class.forName("android.content.pm.InstallSourceInfo")
                            val ct = c.declaredConstructors.firstOrNull { it.parameterTypes.size >= 4 && it.parameterTypes[0] == String::class.java }
                            if (ct != null) {
                                val v = arrayOfNulls<Any?>(ct.parameterTypes.size)
                                v[2] = null; v[3] = "com.android.vending"
                                for (i in v.indices) if (ct.parameterTypes[i] == Int::class.javaPrimitiveType) v[i] = 0
                                ct.isAccessible = true
                                note(m, a, "-> installed by com.android.vending")
                                return ct.newInstance(*v)
                            }
                        } catch (t: Throwable) { GLog.w(TAG, "install source info failed: $t") }
                    }
                }
            }
            // "Is this game installed on the phone?" Android has no record of the package, so tell the game it does:
            // the same uid as this process, the signature check passing, the name for its uid.
            if (stubsOn()) {
                val myUid = android.os.Process.myUid()
                when (m.name) {
                    "getPackageUid" -> if (a.getOrNull(0) == g.pkg) { note(m, a, "-> this process's uid"); return myUid }
                    "getPackagesForUid" -> if ((a.getOrNull(0) as? Int) == myUid) { note(m, a, "-> ${g.pkg}"); return arrayOf(g.pkg) }
                    "getNameForUid" -> if ((a.getOrNull(0) as? Int) == myUid) { note(m, a, "-> ${g.pkg}"); return g.pkg }
                    "checkSignatures" -> if (a.getOrNull(0) == g.pkg || a.getOrNull(1) == g.pkg) {
                        note(m, a, "-> signatures match"); return PackageManager.SIGNATURE_MATCH
                    }
                }
            }
            try {
                val r = m.invoke(orig, *a)
                if (mine) note(m, a, "-> passed to Android")
                return r
            } catch (e: InvocationTargetException) {
                val t = e.targetException
                if (mine) note(m, a, "-> Android threw ${t.javaClass.simpleName}")
                throw t
            }
        }
    }
}
