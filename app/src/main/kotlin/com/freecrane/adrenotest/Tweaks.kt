package com.freecrane.adrenotest

import android.content.Context
import java.io.File
import android.system.Os
import android.util.Log

// Performance-related switches: light mode (no diagnostics) and EpiShaders effects on the picture the game presents.
// The choices are stored in SharedPreferences by the main app and handed to the game process through LAS_* variables.
object Tweaks {
    private const val PREFS = "las"

    // Diagnostics level: 0 Light (the default: diagnostics cost CPU on every call), 1 Normal, 2 Detailed.
    // Without a choice, the old "Light mode" switch decides: on = Light, off = everything, as it did then.
    val logLevels = listOf("Light", "Normal", "Detailed")
    fun logLevel(ctx: Context): Int = Prefs.get(ctx).let { p -> p.getInt("log_level", if (p.getBoolean("light_mode", true)) 0 else 2) }
    fun setLogLevel(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("log_level", v).commit() }
    fun light(ctx: Context): Boolean = logLevel(ctx) == 0
    fun detailed(ctx: Context): Boolean = logLevel(ctx) == 2
    fun depthCap(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("depth_cap", false) || Epi.needsDepth(ctx)
    fun depthHalf(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("depth_half", false)
    fun setDepthHalf(ctx: Context, on: Boolean) { Prefs.get(ctx).edit().putBoolean("depth_half", on).commit() }
    // HDR10 output: a game that outputs HDR itself is passed through untouched; any other game's SDR picture is expanded to HDR10 (brighter highlights,
    // wider colours) by one light pass, on an HDR screen.
    fun hdr(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("hdr10", false)
    fun setHdr(ctx: Context, on: Boolean) = Prefs.get(ctx).edit().putBoolean("hdr10", on).apply()
    val hdrWhites = intArrayOf(120, 160, 200, 250, 300)
    fun hdrWhite(ctx: Context): Int = Prefs.get(ctx).getInt("hdr_white", 200)
    fun setHdrWhite(ctx: Context, v: Int) = Prefs.get(ctx).edit().putInt("hdr_white", v).apply()
    val hdrBoosts = intArrayOf(0, 25, 50, 75, 100)
    fun hdrBoost(ctx: Context): Int = Prefs.get(ctx).getInt("hdr_boost", 50)
    fun setHdrBoost(ctx: Context, v: Int) = Prefs.get(ctx).edit().putInt("hdr_boost", v).apply()
    // What the screen says about HDR10: null when it has none, otherwise its peak brightness in nits (0 when it does not say).
    fun hdrScreen(ctx: Context): Int? {
        if (android.os.Build.VERSION.SDK_INT < 26) return null
        return try {
            val d = (ctx.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager).getDisplay(android.view.Display.DEFAULT_DISPLAY)
            val caps = d.hdrCapabilities ?: return null
            if (caps.supportedHdrTypes.none { it == android.view.Display.HdrCapabilities.HDR_TYPE_HDR10 }) null
            else caps.desiredMaxLuminance.toInt().coerceAtLeast(0)
        } catch (_: Throwable) { null }
    }
    // Asks the system for an HDR window; without it the screen stays in SDR whatever the swapchain says.
    fun applyWindow(ctx: Context, w: android.view.Window) {
        if (hdr(ctx) && android.os.Build.VERSION.SDK_INT >= 26) {
            try { w.colorMode = android.content.pm.ActivityInfo.COLOR_MODE_HDR } catch (t: Throwable) { GLog.w("GuestHost", "hdr: window colour mode failed", t) }
        }
    }
    fun kgslTrace(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("kgsl_trace", false)
    fun setKgslTrace(ctx: Context, on: Boolean) = Prefs.get(ctx).edit().putBoolean("kgsl_trace", on).apply()
    fun setDepthCap(ctx: Context, on: Boolean) { Prefs.get(ctx).edit().putBoolean("depth_cap", on).commit() }

    // Turnip (open-source Mesa driver) settings, handed over as environment variables before the driver loads.
    // Render mode: 0 = the driver decides, 1 = GMEM (tiled, on-chip memory), 2 = sysmem (direct, no tiling).
    // Extra variables: one NAME=VALUE per line (for example TU_DEBUG=noubwc, FD_MESA_DEBUG=...). Only Turnip reads them.
    val tuModes = listOf("Auto (driver decides)", "GMEM (tiled rendering)", "Sysmem (direct rendering)")
    fun tuMode(ctx: Context): Int = Prefs.get(ctx).getInt("tu_mode", 0).coerceIn(0, 2)
    fun setTuMode(ctx: Context, i: Int) { Prefs.get(ctx).edit().putInt("tu_mode", i).commit() }
    fun tuExtra(ctx: Context): String = Prefs.get(ctx).getString("tu_extra", "") ?: ""
    fun setTuExtra(ctx: Context, t: String) { Prefs.get(ctx).edit().putString("tu_extra", t).commit() }

    private fun applyTurnipEnv(ctx: Context) {
        val vars = LinkedHashMap<String, String>()
        for (raw in tuExtra(ctx).lines()) {
            val l = raw.trim()
            val i = l.indexOf('=')
            if (i <= 0) continue
            val k = l.substring(0, i).trim()
            if (!Regex("[A-Za-z_][A-Za-z0-9_]*").matches(k) || k.startsWith("LAS_") || k == "LD_PRELOAD" || k == "LD_LIBRARY_PATH") continue
            vars[k] = l.substring(i + 1).trim()
        }
        val flag = when (tuMode(ctx)) { 1 -> "gmem"; 2 -> "sysmem"; else -> null }
        if (flag != null) {
            val cur = vars["TU_DEBUG"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() && it != "gmem" && it != "sysmem" } ?: emptyList()
            vars["TU_DEBUG"] = (cur + flag).joinToString(",")
        }
        for ((k, v) in vars) Os.setenv(k, v, true)
        GLog.i("GuestHost", "turnip env: " + (if (vars.isEmpty()) "none" else vars.entries.joinToString(" ") { "${it.key}=${it.value}" }) +
            " (only the Turnip driver reads these)")
    }

    // OpenGL ES games through ANGLE (OpenGL ES translated to Vulkan, running on our Vulkan layer and custom driver).
    fun angle(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("angle", false)
    fun setAngle(ctx: Context, on: Boolean) { Prefs.get(ctx).edit().putBoolean("angle", on).commit() }

    // Saved pipeline cache (Vulkan shader compilation results kept between sessions) and sustained performance
    // (the phone's sustained-performance mode, when it has one, plus a little more priority for the render thread).
    fun pcache(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("pcache", true)
    fun setPcache(ctx: Context, on: Boolean) { Prefs.get(ctx).edit().putBoolean("pcache", on).commit() }
    fun sustained(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("sustained", false)
    fun setSustained(ctx: Context, on: Boolean) { Prefs.get(ctx).edit().putBoolean("sustained", on).commit() }

    // FSR upscaling maths in half (16-bit) precision: faster on Adreno; switch off if the picture shows artefacts.
    fun fsrHalf(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("fsr_half", true)
    fun setFsrHalf(ctx: Context, on: Boolean) { Prefs.get(ctx).edit().putBoolean("fsr_half", on).commit() }

    // Called for the game's window in the game process (when it is created, and again when it resumes).
    fun applyWindow(a: android.app.Activity) {
        applySustained(a)
        applyRefresh(a)
    }

    // With a frame limit set, ask the screen to run at a refresh rate that fits it (24 to 120 fps: the screen picks the
    // nearest mode, or a multiple of it). Without this a game limited to 30 or 60 fps can keep the panel at 120 Hz, which
    // costs power and makes the draw swing as frames land between refreshes.
    private fun applyRefresh(a: android.app.Activity) {
        try {
            val fps = pace(a)
            if (fps <= 0) return
            val lp = a.window.attributes
            lp.preferredRefreshRate = fps.toFloat()
            a.window.attributes = lp
            GLog.i("GuestHost", "performance: asked the screen for $fps Hz to match the frame limit")
        } catch (t: Throwable) { GLog.w("GuestHost", "performance: refresh hint failed: $t") }
    }

    private fun applySustained(a: android.app.Activity) {
        try {
            if (!sustained(a)) return
            val pm = a.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (pm.isSustainedPerformanceModeSupported) {
                a.window.setSustainedPerformanceMode(true)
                GLog.i("GuestHost", "performance: sustained performance mode on")
            } else GLog.i("GuestHost", "performance: this phone has no sustained performance mode (render thread priority is still raised)")
        } catch (t: Throwable) { GLog.w("GuestHost", "performance: sustained mode failed: $t") }
    }

    // Upscaler: the game renders smaller than the screen (the Resolution set here, or the game's own resolution option)
    // and the picture is upscaled to the screen: 0 = off, 1 = Snapdragon Game Super Resolution 1, 2 = AMD FSR 1 (EASU + RCAS), 3 = SGSR Quality (SGSR 1 edge-direction variant).
    val upscalers = listOf("None", "SGSR 1 (Snapdragon Game Super Resolution)", "FSR 1 (AMD FidelityFX, EASU + RCAS)", "SGSR Quality (SGSR 1 with edge direction)", "MWSR (MoonlightWeb Super Resolution)", "EGSR (Epinephro Game Super Resolution)", "EGSR-CAS (EGSR with AMD CAS sharpening)",
        "Smooth Bilinear (1 fetch, costs the same as bilinear)", "Bicubic (5 fetches, Catmull-Rom, clean and cheap)", "Bicubic Sharp (5 fetches, crisper)")
    fun upscaler(ctx: Context): Int {
        val p = Prefs.get(ctx)
        var v = p.getInt("upscaler", if (p.getBoolean("sgsr", false)) 1 else 0)
        if (p.getInt("upscaler_list", 1) < 2) {      // EpiSR (4) and EpiSR Lite (7) were removed, EpiSR 2 became EGSR: old 4 -> SGSR Quality, 5 -> MWSR, 6 and 7 -> EGSR
            v = when (v) { 4 -> 3; 5 -> 4; 6, 7 -> 5; else -> v }
            p.edit().putInt("upscaler", v).putInt("upscaler_list", 2).commit()
        }
        if (p.getInt("upscaler_list", 2) < 3) {      // FSR Lite (6) was removed: old 6 -> EGSR, old 7 (EGSR-CAS) -> 6
            v = when (v) { 6 -> 5; 7 -> 6; else -> v }
            p.edit().putInt("upscaler", v).putInt("upscaler_list", 3).commit()
        }
        return v.coerceIn(0, upscalers.size - 1)
    }
    fun setUpscaler(ctx: Context, i: Int) { Prefs.get(ctx).edit().putInt("upscaler", i).commit() }

    // FSR 1's RCAS sharpening, shown as 0..100 % (100 % = sharpest). The filter itself takes "stops" of reduction: 0 stops is
    // the sharpest, 2 stops is very soft; AMD suggests about 0.2 as a default.
    val vrsModes = listOf("Off", "Light (2x1 fragments)", "Standard (2x2 fragments)")
    fun vrs(ctx: Context): Int = Prefs.get(ctx).getInt("vrs_mode", 0).coerceIn(0, 2)
    fun setVrs(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("vrs_mode", v).commit() }
    val paceFps = intArrayOf(0, 24, 30, 40, 45, 48, 60, 72, 90, 120)
    // Stubs for Google services and the game's startup providers (on by default; turn off if a game behaves worse with them)
    fun stubs(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("gstubs", true)
    fun setStubs(ctx: Context, v: Boolean) { Prefs.get(ctx).edit().putBoolean("gstubs", v).commit() }
    // The game's own files, cache, databases, preferences and external folders (on by default; games set up before this default changed keep what they had, see migrateStorageDefault)
    // The default flipped to "on": every game that already exists keeps the setting it effectively had, once.
    fun migrateStorageDefault(ctx: Context) {
        try {
            val base = ctx.getSharedPreferences("las", Context.MODE_PRIVATE)
            if (base.getBoolean("gpaths_default_migrated", false)) return
            val cur = base.getBoolean("gpaths", false)
            java.io.File(ctx.filesDir, "guests").listFiles()?.filter { it.isDirectory }?.forEach {
                val g = Prefs.gameOnly(ctx, it.name)
                if (!g.contains("gpaths")) g.edit().putBoolean("gpaths", cur).commit()
            }
            base.edit().putBoolean("gpaths_default_migrated", true).commit()
        } catch (_: Throwable) { }
    }
    fun gpaths(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("gpaths", true)
    fun setGpaths(ctx: Context, v: Boolean) { Prefs.get(ctx).edit().putBoolean("gpaths", v).commit() }
    fun pace(ctx: Context): Int = Prefs.get(ctx).getInt("pace_fps", 0)
    fun setPace(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("pace_fps", v).commit() }
    fun casPercent(ctx: Context): Int = Prefs.get(ctx).getInt("cas_pct", 40).coerceIn(0, 100)
    fun setCasPercent(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("cas_pct", v.coerceIn(0, 100)).commit() }
    fun rcasPercent(ctx: Context): Int = Prefs.get(ctx).getInt("rcas_pct", 90).coerceIn(0, 100)
    fun setRcasPercent(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("rcas_pct", v.coerceIn(0, 100)).commit() }
    // EGSR tunables: boost x100, limit x1000, edge threshold x1000, margin x1000, compare 0/1
    val ep2Defaults = intArrayOf(200, 20, 4, 150, 0, 150, 20, 150, 20)   // 5..7: texture sharpness x100, texture clamp x1000, tap offset x100, 8: texture noise floor x1000
    // Looks for EGSR (all nine settings; the compare switch, index 4, is left alone). Measured in the lab on GTA V and RDR frames, x1.5 upscale:
    // Crisp matches FSR 1 + RCAS in sharpness (1.07) with less ringing (0.12 against 0.17) and about 0.7 dB closer to the original; Punchy is a little
    // stronger than FSR 1 (sharpness 1.11, ringing 0.18).
    val ep2Looks = listOf(
        "Natural (default)" to ep2Defaults,
        "Crisp (as sharp as FSR 1, cleaner)" to intArrayOf(200, 20, 4, 150, 0, 250, 35, 100, 20),
        "Punchy (a bit stronger than FSR 1)" to intArrayOf(300, 20, 4, 150, 0, 250, 35, 100, 20))
    fun setEp2Look(ctx: Context, n: Int) { ep2Looks[n].second.forEachIndexed { i, v -> if (i != 4) setEp2(ctx, i, v) } }
    fun ep2(ctx: Context, i: Int): Int = Prefs.get(ctx).getInt("episr2b_$i", ep2Defaults[i])
    fun setEp2(ctx: Context, i: Int, v: Int) { Prefs.get(ctx).edit().putInt("episr2b_$i", v).commit() }
    fun ep2Env(ctx: Context): String = "${ep2(ctx, 0) / 100f},${ep2(ctx, 1) / 1000f},${ep2(ctx, 2) / 1000f},${ep2(ctx, 3) / 1000f},0.12,${ep2(ctx, 4)},${ep2(ctx, 5) / 100f},${ep2(ctx, 6) / 1000f},${ep2(ctx, 7) / 100f},${ep2(ctx, 8) / 1000f}"
    fun rcasStops(pct: Int): Float = (100 - pct.coerceIn(0, 100)) / 100f * 2f

    // Frame generation (Lossless Scaling's algorithm, needs the user's Lossless.dll). Default off.
    fun lsfg(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("lsfg", false)
    fun setLsfg(ctx: Context, on: Boolean) { Prefs.get(ctx).edit().putBoolean("lsfg", on).commit() }

    // Lock the game's dynamic resolution (its scene size is kept at the largest step). Default off.
    // Frame generation quality: false = performance (lighter shaders), true = quality. Flow scale in steps of 0.05 (0..20).
    // Frame generation engine: 0 = Lossless Scaling (needs Lossless.dll), 1 = Win-FG, 2 = ZeroFG (both built in, no import)
    val fgEngines = listOf("Lossless Scaling (needs Lossless.dll)", "Win-FG (built in, nothing to import)", "ZeroFG (built in, experimental)")
    fun fgEngine(ctx: Context): Int = Prefs.get(ctx).getInt("fg_engine", 0).coerceIn(0, 2)
    fun setFgEngine(ctx: Context, e: Int) { Prefs.get(ctx).edit().putInt("fg_engine", e.coerceIn(0, 2)).commit() }
    // Win-FG's own settings (kept apart from the Lossless Scaling ones)
    val wfgMethods = listOf("Optical flow (lighter, about 2 ms)", "Bidirectional (sharper on complex motion, heavier)")
    val wfgPresets = listOf("Quality (finest flow search, most GPU)", "Balanced", "Performance (coarsest search, cheapest)")
    val wfgGms = listOf("Auto (engages when the estimate is stable)", "On", "Off")
    fun wfgMethod(ctx: Context): Int = Prefs.get(ctx).getInt("wfg_method", 1).coerceIn(0, 1)
    fun wfgPreset(ctx: Context): Int = Prefs.get(ctx).getInt("wfg_preset", 1).coerceIn(0, 2)
    fun wfgGm(ctx: Context): Int = Prefs.get(ctx).getInt("wfg_gm", 0).coerceIn(0, 2)
    // HUD box as percent of the picture: "left,top,right,bottom", or empty for none
    // automatic UI lock: pixels that do not change between two real frames are copied, so HUD and text never ghost (0 off, 1 normal, 2 strong)
    val wfgLocks = listOf("Off", "Normal (recommended)", "Strong (also locks pixels that change a little, for noisy or dithered HUDs)")
    fun wfgLock(ctx: Context): Int = Prefs.get(ctx).getInt("wfg_uilock", 1).coerceIn(0, 2)
    fun setWfgLock(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("wfg_uilock", v.coerceIn(0, 2)).commit() }
    fun wfgHud(ctx: Context): String = Prefs.get(ctx).getString("wfg_hud", "") ?: ""
    fun setWfg(ctx: Context, method: Int, preset: Int, gm: Int, hud: String) {
        Prefs.get(ctx).edit().putInt("wfg_method", method.coerceIn(0, 1)).putInt("wfg_preset", preset.coerceIn(0, 2))
            .putInt("wfg_gm", gm.coerceIn(0, 2)).putString("wfg_hud", hud).commit()
    }
    // ZeroFG's own settings: generated multiplier, which shaders, and a cap on the game's own frame rate
    fun zfgMult(ctx: Context): Int = Prefs.get(ctx).getInt("zfg_mult", 2).coerceIn(2, 4)
    fun setZfgMult(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("zfg_mult", v.coerceIn(2, 4)).commit() }
    fun zfgCompat(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("zfg_compat", false)
    fun setZfgCompat(ctx: Context, v: Boolean) { Prefs.get(ctx).edit().putBoolean("zfg_compat", v).commit() }
    val zfgCaps = listOf(0, 30, 40, 45, 60)
    fun zfgCap(ctx: Context): Int = Prefs.get(ctx).getInt("zfg_cap", 0).let { if (it in zfgCaps) it else 0 }
    fun setZfgCap(ctx: Context, v: Int) { Prefs.get(ctx).edit().putInt("zfg_cap", v).commit() }
    // present the frames from their own thread, evenly spaced (all engines)
    fun fgPace(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("fg_pace", true)
    fun setFgPace(ctx: Context, v: Boolean) { Prefs.get(ctx).edit().putBoolean("fg_pace", v).commit() }
    fun fgName(ctx: Context): String = listOf("Lossless Scaling", "Win-FG", "ZeroFG")[fgEngine(ctx)]
    fun fgMultiplier(ctx: Context): Int = if (fgEngine(ctx) == 2) zfgMult(ctx) else 2
    fun fgDescribe(ctx: Context): String =
        if (fgEngine(ctx) == 2) "ZeroFG, ${zfgMult(ctx)}x, ${if (zfgCompat(ctx)) "compatibility" else "automatic"} shaders, game frame rate cap ${zfgCap(ctx).let { if (it == 0) "off" else "$it" }}"
        else if (fgEngine(ctx) == 1) "Win-FG, ${if (wfgMethod(ctx) == 0) "optical flow" else "bidirectional"}, flow detail ${listOf("quality", "balanced", "performance")[wfgPreset(ctx)]}, camera correction ${listOf("auto", "on", "off")[wfgGm(ctx)]}, UI lock ${listOf("off", "normal", "strong")[wfgLock(ctx)]}${if (wfgHud(ctx).isNotEmpty()) ", HUD box ${wfgHud(ctx)}" else ""}"
        else "Lossless Scaling, ${if (lsfgQuality(ctx)) "quality" else "performance"}, flow ${"%.2f".format(java.util.Locale.US, lsfgFlowSteps(ctx) * 0.05)}"
    fun fgReady(ctx: Context): Boolean = fgEngine(ctx) != 0 || Lsfg.installed(ctx)
    fun lsfgQuality(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("lsfg_quality", false)
    fun setLsfgQuality(ctx: Context, q: Boolean) { Prefs.get(ctx).edit().putBoolean("lsfg_quality", q).commit() }
    fun lsfgHalf(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("lsfg_half", false)
    fun setLsfgHalf(ctx: Context, v: Boolean) = Prefs.get(ctx).edit().putBoolean("lsfg_half", v).apply()
    fun lsfgFlowSteps(ctx: Context): Int = Prefs.get(ctx).getInt("lsfg_flow", 10).coerceIn(0, 20)
    fun setLsfgFlowSteps(ctx: Context, s: Int) { Prefs.get(ctx).edit().putInt("lsfg_flow", s.coerceIn(0, 20)).commit() }

    // Temporal anti-aliasing (experimental): jitter on the scene, motion found from the pictures, temporal resolve.
    fun taa(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("taa", false)
    fun setTaa(ctx: Context, on: Boolean) { Prefs.get(ctx).edit().putBoolean("taa", on).commit() }
    // Better: coarse-to-fine motion search with a vector per 8x8 block instead of 16x16. Costs more GPU time.
    fun taaBetter(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("taa_motion_better", false)
    fun setTaaBetter(ctx: Context, on: Boolean) { Prefs.get(ctx).edit().putBoolean("taa_motion_better", on).commit() }

    // how much the TAA result is sharpened: an index into taaSharps
    val taaSharps = floatArrayOf(0f, 0.5f, 1.0f, 1.6f)
    fun taaSharp(ctx: Context): Int = Prefs.get(ctx).getInt("taa_sharp", 2).coerceIn(0, taaSharps.size - 1)
    fun setTaaSharp(ctx: Context, i: Int) { Prefs.get(ctx).edit().putInt("taa_sharp", i).commit() }

    fun drsLock(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("drs_lock", false)
    fun setDrsLock(ctx: Context, on: Boolean) { Prefs.get(ctx).edit().putBoolean("drs_lock", on).commit() }

    // Stretch to fit (default on): a game picture whose ratio differs from the screen's is stretched over the whole screen.
    // Off: the ratio is kept and black bars fill the rest (the picture then goes through the shim's own full-size swapchain).
    fun stretch(ctx: Context): Boolean = Prefs.get(ctx).getBoolean("stretch", false)
    fun setStretch(ctx: Context, on: Boolean) { Prefs.get(ctx).edit().putBoolean("stretch", on).commit() }

    // Custom resolution: the game is told the screen is this size (window size queries, Vulkan surface size, touch
    // positions) so it renders smaller and the system scales the picture up. 0x0 = the screen's own size.
    fun resW(ctx: Context): Int = Prefs.get(ctx).getInt("res_w", 0)
    fun resH(ctx: Context): Int = Prefs.get(ctx).getInt("res_h", 0)
    fun setRes(ctx: Context, w: Int, h: Int) { Prefs.get(ctx).edit().putInt("res_w", w).putInt("res_h", h).commit() }

    // The screen size in landscape order (the game runs in landscape).
    fun screenSize(ctx: Context): Pair<Int, Int> {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        val b = wm.maximumWindowMetrics.bounds
        return Pair(maxOf(b.width(), b.height()), minOf(b.width(), b.height()))
    }

    // Game process only, once the game's own settings are in use.
    fun startLogging(ctx: Context) {
        try {
            val l = light(ctx)
            Os.setenv("LAS_LIGHT", if (l) "1" else "0", true)
            Os.setenv("LAS_DETAIL", if (detailed(ctx)) "1" else "0", true)
            GLog.quiet = l
            if (!l) GuestLogFile.start(ctx.applicationContext ?: ctx)
        } catch (t: Throwable) { android.util.Log.e("GuestHost", "logging setup failed", t) }
    }

    // Called in the game process before the game's libraries load.
    fun apply(ctx: Context) {
        try {
            startLogging(ctx)
            val l = light(ctx)
            applyTurnipEnv(ctx)
            val rw = resW(ctx); val rh = resH(ctx)
            Os.setenv("LAS_RES_W", if (rw > 0 && rh > 0) rw.toString() else "0", true)
            Os.setenv("LAS_RES_H", if (rw > 0 && rh > 0) rh.toString() else "0", true)
            if (Lsfg.installed(ctx)) Os.setenv("LAS_LSFG_DLL", Lsfg.dll(ctx).path, true)
            Os.setenv("LAS_LSFG", if (lsfg(ctx) && fgReady(ctx)) "1" else "0", true)
            Os.setenv("LAS_FG_ENGINE", listOf("lsfg", "winfg", "zerofg")[fgEngine(ctx)], true)
            Os.setenv("LAS_LSFG_LIB", File(ctx.applicationInfo.nativeLibraryDir, listOf("liblsfgcore.so", "libwinfgcore.so", "libzerofgcore.so")[fgEngine(ctx)]).path, true)
            Os.setenv("LAS_FG_PACE", if (lsfg(ctx) && fgPace(ctx)) "1" else "0", true)
            Os.setenv("LAS_ZFG_MULT", zfgMult(ctx).toString(), true)
            Os.setenv("LAS_ZFG_BACKEND", if (zfgCompat(ctx)) "1" else "0", true)
            Os.setenv("LAS_ZFG_CAP", (if (lsfg(ctx) && fgEngine(ctx) == 2) zfgCap(ctx) else 0).toString(), true)
            Os.setenv("LAS_WFG_METHOD", if (wfgMethod(ctx) == 0) "3" else "4", true)
            Os.setenv("LAS_WFG_PRESET", wfgPreset(ctx).toString(), true)
            Os.setenv("LAS_WFG_GM", wfgGm(ctx).toString(), true)
            Os.setenv("LAS_WFG_HUD", wfgHud(ctx), true)
            Os.setenv("LAS_WFG_UILOCK", listOf("0", "2", "5")[wfgLock(ctx)], true)
            Os.setenv("LAS_LSFG_FP16", if (lsfgHalf(ctx)) "1" else "0", true)
            Os.setenv("LAS_LSFG_PERF", if (lsfgQuality(ctx)) "0" else "1", true)
            Os.setenv("LAS_LSFG_FLOW", "%.2f".format(java.util.Locale.US, lsfgFlowSteps(ctx) * 0.05), true)
            Os.setenv("LAS_DRS", if (drsLock(ctx)) "1" else "0", true)
            if (hdr(ctx) && hdrScreen(ctx) != null) {
                val peak = (hdrScreen(ctx) ?: 0).let { if (it <= 0) 600 else it.coerceIn(300, 1500) }
                Os.setenv("LAS_HDR", "1", true)
                Os.setenv("LAS_HDR_WHITE", hdrWhite(ctx).toString(), true)
                Os.setenv("LAS_HDR_PEAK", peak.toString(), true)
                Os.setenv("LAS_HDR_BOOST", hdrBoost(ctx).toString(), true)
            }
            Os.setenv("LAS_TAA", if (taa(ctx)) "1" else "0", true)
            Os.setenv("LAS_TAA_SHARP", taaSharps[taaSharp(ctx)].toString(), true)
            Os.setenv("LAS_TAA_MOTION", if (taaBetter(ctx)) "1" else "0", true)
            Os.setenv("LAS_DEPTHDIAG", "0", true)
            Os.setenv("LAS_DEPTHCAP", if (depthCap(ctx)) "1" else "0", true)
            Os.setenv("LAS_DEPTHHALF", if (depthHalf(ctx)) "1" else "0", true)
            if (kgslTrace(ctx) && !l) {
                val d = File(ctx.getExternalFilesDir(null), "kgsltrace"); d.mkdirs()
                Os.setenv("LAS_KGSL_TRACE", "1", true)
                Os.setenv("LAS_KGSL_TRACE_DIR", d.path, true)
            }
            val up = upscaler(ctx)
            Os.setenv("LAS_SGSR", if (up == 1) "1" else if (up == 3) "2" else if (up == 4) "4" else if (up == 5) "5" else if (up == 6) "7" else if (up == 7) "8" else if (up == 8) "9" else if (up == 9) "10" else "0", true)
            Os.setenv("LAS_FSR", if (up == 2) "1" else "0", true)
            Os.setenv("LAS_KEEP", if (stretch(ctx)) "0" else "1", true)
            Os.setenv("LAS_EGSR", ep2Env(ctx), true)
            Os.setenv("LAS_EGSR_CAS", "${casPercent(ctx) / 100f},0.04", true)
            Os.setenv("LAS_RCAS", rcasStops(rcasPercent(ctx)).toString(), true)
            Os.setenv("LAS_VRS", vrs(ctx).toString(), true)
            Os.setenv("LAS_PACE_FPS", pace(ctx).toString(), true)
            Os.setenv("LAS_CAS", "0", true)
            if (angle(ctx)) {
                Os.setenv("ANGLE_DEFAULT_PLATFORM", "vulkan", true)
                Os.setenv("LAS_ANGLE", "1", true)
            } else Os.setenv("LAS_ANGLE", "0", true)
            PerfOverlay.prepare(ctx)
            Recorder.prepare(ctx)
            Os.setenv("LAS_FSR_HALF", if (fsrHalf(ctx)) "1" else "0", true)
            val pk = Prefs.scope
            if (pcache(ctx) && pk != null) {
                val f = Caches.file(ctx, pk); f.parentFile?.mkdirs()
                Os.setenv("LAS_PCACHE", "1", true); Os.setenv("LAS_PCACHE_FILE", f.path, true)
            } else Os.setenv("LAS_PCACHE", "0", true)
            Os.setenv("LAS_PRIO", if (sustained(ctx)) "1" else "0", true)
            Epi.apply(ctx)
            GLog.i("GuestHost", "tweaks: diagnostics ${logLevels[logLevel(ctx).coerceIn(0, 2)]}; depth capture ${if (depthCap(ctx)) (if (depthHalf(ctx)) "on (half size)" else "on") else "off"}; resolution ${if (rw > 0 && rh > 0) "${rw}x$rh" else "native"}; upscaler ${upscalers[upscaler(ctx)].substringBefore(" (")}${if (upscaler(ctx) == 2 || upscaler(ctx) == 6) " (RCAS ${rcasPercent(ctx)}%)" else ""}; ${if (stretch(ctx)) "stretch to fit" else "keep ratio"}; ANGLE ${if (angle(ctx)) "on" else "off"}; pipeline cache ${if (pcache(ctx)) "on" else "off"}; sustained performance ${if (sustained(ctx)) "on" else "off"}; steady resolution ${if (drsLock(ctx)) "on" else "off"}; frame generation ${if (lsfg(ctx) && fgReady(ctx)) "on" else "off"} (${fgDescribe(ctx)})")
        } catch (t: Throwable) {
            GLog.w("GuestHost", "tweaks failed: $t")
        }
    }
}

// The saved pipeline caches (files/pcache/<game>/<driver>.bin) and the app's temporary files, for the Driver page.
object Caches {
    fun root(ctx: Context) = File(ctx.filesDir, "pcache")
    fun file(ctx: Context, pkg: String): File {
        val key = Drivers.selectedId(ctx).ifEmpty { "bundled" }.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return File(File(root(ctx), pkg), "$key.bin")
    }
    private fun size(f: File): Long = if (f.isFile) f.length() else (f.listFiles()?.sumOf { size(it) } ?: 0L)
    fun gameSize(ctx: Context, pkg: String): Long = size(File(root(ctx), pkg))
    fun games(ctx: Context): List<String> = root(ctx).listFiles { f -> f.isDirectory }?.map { it.name }?.sorted() ?: emptyList()
    fun totalSize(ctx: Context): Long = size(root(ctx))
    fun clear(ctx: Context, pkg: String?) { if (pkg == null) root(ctx).deleteRecursively() else File(root(ctx), pkg).deleteRecursively() }
    fun tempSize(ctx: Context): Long = size(ctx.cacheDir)
    fun clearTemp(ctx: Context) { ctx.cacheDir.listFiles()?.forEach { it.deleteRecursively() } }
    // Things left behind by removed or interrupted games: import staging, game folders with no APK, and per-game folders
    // (data, pipeline caches, overrides, dex cache) of games that are no longer imported.
    fun leftovers(ctx: Context): List<File> {
        val out = ArrayList<File>()
        val f = ctx.filesDir
        val have = GameMeta.games(ctx).toSet()
        File(f, "import_staging").takeIf { it.exists() }?.let { out.add(it) }
        File(f, "guests").listFiles()?.forEach { if (it.isDirectory && !File(it, "base.apk").exists()) out.add(it) }
        for (top in listOf("guestdata", "pcache", "overrides", "overrides_orig"))
            File(f, top).listFiles()?.forEach { if (it.name !in have) out.add(it) }
        File(ctx.codeCacheDir, "guestdex").listFiles()?.forEach { d -> if (have.none { d.name.contains(it) }) out.add(d) }
        return out
    }
    fun leftoverSize(ctx: Context): Long = leftovers(ctx).sumOf { size(it) }
    fun clearLeftovers(ctx: Context) { leftovers(ctx).forEach { it.setWritable(true); it.deleteRecursively() } }
    // where the app's space goes: the biggest items of the app's private folders, largest first
    fun breakdown(ctx: Context): String {
        val rows = ArrayList<Pair<String, Long>>()
        fun add(label: String, d: File?) { d?.listFiles()?.forEach { rows.add("$label/${it.name}" to size(it)) } }
        add("files", ctx.filesDir); add("files/guests", File(ctx.filesDir, "guests")); add("cache", ctx.cacheDir); add("code_cache", ctx.codeCacheDir)
        try { ctx.getExternalFilesDirs(null).forEach { add("external-files", it) }; ctx.externalCacheDirs.forEach { add("external-cache", it) }; ctx.obbDirs.forEach { add("obb", it) } } catch (_: Throwable) { }
        return rows.filter { it.second > 20L * 1048576 && it.first != "files/guests" }.sortedByDescending { it.second }.take(14).joinToString("\n") { it.first + ": " + fmt(it.second) } + "\nTotal of the app's own folders: " + fmt(listOf(ctx.filesDir, ctx.cacheDir, ctx.codeCacheDir).sumOf { size(it) })
    }
    fun fmt(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "%.0f KB".format(java.util.Locale.US, b / 1024.0)
        b < 1024L * 1024 * 1024 -> "%.1f MB".format(java.util.Locale.US, b / 1048576.0)
        else -> "%.2f GB".format(java.util.Locale.US, b / 1073741824.0)
    }
}
