package com.freecrane.adrenotest

import android.app.Activity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.zip.ZipFile

object Native {
    init { System.loadLibrary("probe") }

    external fun probe(
        tmpDir: String, hookDir: String,
        driverDir: String, driverName: String,
        custom: Boolean
    ): String

    external fun render(
        surface: Surface,
        tmpDir: String, hookDir: String,
        driverDir: String, driverName: String,
        custom: Boolean
    ): String

    external fun bindShim(): String
    external fun bench(tmpDir: String, hookDir: String, driverDir: String, driverName: String, custom: Boolean, inW: Int, inH: Int, outW: Int, outH: Int): String
    external fun threadProbe(names: String)
    external fun installFindClassHook(loader: ClassLoader): String
    external fun snapshot(tag: String)
    external fun installFileHooks(pkg: String, extDir: String)
    // virtual gamepad: made-up input events for native games (handed out through the hooked AInputQueue_getEvent)
    external fun padKey(action: Int, code: Int, device: Int): Int
    external fun padAxes(device: Int, lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float, hx: Float, hy: Float): Int
    external fun padStatus(): Int
    external fun recSurface(surface: android.view.Surface): Long
    external fun recSurfaceRelease(window: Long)

    external fun openCustom(
        tmpDir: String, hookDir: String,
        driverDir: String, driverName: String
    ): String
}

// A library that links libvulkan.so like a game would.
object Guest {
    fun load() { System.loadLibrary("guesttest") }
    external fun vulkanInfo(): String
}

class MainActivity : Activity() {

    private val pickRequest = 1001
    private val driverRequest = 1002
    private val lsfgRequest = 1003
    private val iconRequest = 1004
    private val lutRequest = 1005
    private val overrideRequest = 1006
    private var iconPkg: String? = null

    private var surface: Surface? = null
    private lateinit var outView: TextView

    @Volatile
    private var busy = false
    private var customOpened = false
    private var guestLoaded = false

    private fun runProbe(custom: Boolean, out: TextView) {
        if (busy) { out.text = "Busy, wait for the current task to finish"; return }
        val p = Util.paths(this, custom)
        if (custom) customOpened = true
        out.text = Native.probe(p[0], p[1], p[2], p[3], custom)
    }

    private fun runRender(custom: Boolean, out: TextView) {
        if (busy) { out.text = "Busy, wait for the current task to finish"; return }
        val s = surface
        if (s == null) {
            out.text = "No surface yet"
            return
        }
        val p = Util.paths(this, custom)
        if (custom) customOpened = true
        busy = true
        out.text = "Rendering..."
        Thread {
            val result = Native.render(s, p[0], p[1], p[2], p[3], custom)
            runOnUiThread {
                out.text = result
                busy = false
            }
        }.start()
    }

    private fun linkedTest(custom: Boolean, out: TextView) {
        if (busy) { out.text = "Busy, wait for the current task to finish"; return }
        if (guestLoaded) {
            out.text = "A linked test already ran in this launch.\n" +
                "Fully close and reopen the app to run another one."
            return
        }
        if (!custom && customOpened) {
            out.text = "The custom driver was already opened in this launch, " +
                "so this control would be misleading.\n" +
                "Fully close and reopen the app, then press Linked: system first."
            return
        }
        if (custom) {
            val p = Util.paths(this, true)
            Native.probe(p[0], p[1], p[2], p[3], true)   // opens the custom driver
            customOpened = true
        }
        Guest.load()
        guestLoaded = true
        val label = if (custom) "[custom driver opened first]" else "[system only]"
        out.text = label + "\n" + Guest.vulkanInfo()
    }

    private fun linkedShim(out: TextView) {
        if (busy) { out.text = "Busy, wait for the current task to finish"; return }
        if (guestLoaded) {
            out.text = "A linked test already ran in this launch.\n" +
                "Fully close and reopen the app to run another one."
            return
        }
        try {
            val p = Util.paths(this, true)
            Native.probe(p[0], p[1], p[2], p[3], true)   // opens the custom driver
            customOpened = true
            val bound = Native.bindShim()

            val src = File(applicationInfo.nativeLibraryDir, "libguesttest.so")
            val dir = File(filesDir, "guestlibs").apply { mkdirs() }
            val dst = File(dir, "libguesttest.so")
            val patched = Util.patchVulkanName(src, dst)

            System.load(dst.absolutePath)
            guestLoaded = true
            out.text = "[shim]\n$bound\nrenamed $patched reference(s)\n" + Guest.vulkanInfo()
        } catch (e: Throwable) {
            out.text = "Shim test failed: $e"
        }
    }

    // ---------- guest import (one APK, several APKs, or a bundle) ----------

    private fun pickApk() {
        if (busy) { outView.text = "Busy, wait for the current task to finish"; return }
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(i, pickRequest)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == iconRequest) {
            val u = if (resultCode == RESULT_OK) data?.data else null
            val pkg = iconPkg
            if (u != null && pkg != null) {
                val ok = GameMeta.setIconFrom(this, pkg, u)
                outView.text = if (ok) "Icon changed." else "Couldn't read that picture."
                refreshPage()
            }
            return
        }
        if (requestCode == overrideRequest) {
            val pkg = iconPkg
            val uris = ArrayList<Uri>()
            if (resultCode == RESULT_OK && data != null) {
                val clip = data.clipData
                if (clip != null) {
                    for (k in 0 until clip.itemCount) uris.add(clip.getItemAt(k).uri)
                } else {
                    data.data?.let { uris.add(it) }
                }
            }
            if (pkg != null && uris.isNotEmpty()) {
                outView.text = "Importing ${uris.size} file(s)..."
                Thread {
                    val msg = Overrides.import(this, pkg, uris)
                    runOnUiThread { outView.text = msg; refreshPage() }
                }.start()
            }
            return
        }
        if (requestCode == lutRequest) {
            val u = if (resultCode == RESULT_OK) data?.data else null
            if (u != null) {
                outView.text = "Importing the LUT picture..."
                Thread {
                    val msg = Epi.importLut(this, u)
                    runOnUiThread { outView.text = msg; refreshPage() }
                }.start()
            }
            return
        }
        if (requestCode == lsfgRequest) {
            val u = if (resultCode == RESULT_OK) data?.data else null
            if (u != null) {
                outView.text = "Importing Lossless.dll and checking it..."
                Thread {
                    val msg = Lsfg.import(this, u)
                    runOnUiThread { outView.text = msg }
                }.start()
            }
            return
        }
        if (requestCode == driverRequest) {
            val u = if (resultCode == RESULT_OK) data?.data else null
            AppReport.step(this, "driver import: file picker closed, ${if (u != null) "a file was chosen" else "nothing chosen"}")
            if (u != null) {
                importDriver(u)
            }
            return
        }
        if (requestCode != pickRequest || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (k in 0 until clip.itemCount) uris.add(clip.getItemAt(k).uri)
        } else {
            val one = data.data
            if (one != null) uris.add(one)
        }
        if (uris.isNotEmpty()) importFiles(uris)
    }

    private fun importFiles(uris: List<Uri>) {
        busy = true
        outView.text = "Importing... large games can take several minutes."
        val wait = MaterialAlertDialogBuilder(this).setTitle("Importing").setMessage("Large games can take several minutes.")
            .setView(loading()).setCancelable(false).show()
        Thread {
            val msg = try {
                Importer.importAll(this, uris) { p -> runOnUiThread { outView.text = p } }
            } catch (e: Throwable) {
                "Import failed: $e"
            }
            runOnUiThread {
                try { wait.dismiss() } catch (_: Throwable) { }
                outView.text = msg
                busy = false
                refreshPage()
            }
        }.start()
    }

    private fun showImported(out: TextView) {
        val dirs = File(filesDir, "guests").listFiles { f -> f.isDirectory }
        if (dirs == null || dirs.isEmpty()) {
            out.text = "Nothing imported yet."
            return
        }
        out.text = dirs.joinToString("\n\n") { d ->
            val r = File(d, "report.txt")
            if (r.exists()) r.readText().trim() else d.name
        }
    }

    // ---------- launching a game ----------

    private fun chooseMode(pkg: String) {
        val dir = File(filesDir, "guests/$pkg")
        val adapter = try {
            File(dir, "adapter.txt").readText().trim()
        } catch (e: Exception) {
            "unity"
        }
        if (Engines.is32BitOnly(dir)) {
            outView.text = "This game only has 32-bit libraries (${File(dir, "abis.txt").readText().trim()}), and this app runs games as 64-bit, so it can't start. Look for a build of the game that includes arm64-v8a."
            return
        }
        // games imported before engine detection existed: look again once (never for a native game that already runs)
        if (adapter == "unknown" || (adapter == "unity" && !File(dir, "engine.txt").exists())) {
            outView.text = "Looking at the game's files to find its launcher..."
            busy = true
            Thread {
                val found = try {
                    Importer.reanalyze(this, pkg)
                } catch (e: Throwable) {
                    "unknown"
                }
                runOnUiThread {
                    busy = false
                    if (found == "unknown") {
                        outView.text = "I couldn't find how to start this game: no Unity player, no NativeActivity, and no launcher activity with native libraries. " +
                            "Send the Guest log's import report so it can be added."
                    } else {
                        outView.text = "Found its launcher: $found"
                        chooseMode(pkg)
                    }
                }
            }.start()
            return
        }
        if (adapter == "native") {
            // games imported before launcher detection existed: look again once
            if (GuestRuntime.nativeValue(dir, "activity") == null && GuestRuntime.nativeValue(dir, "lib") == null) {
                try { Importer.reanalyze(this, pkg) } catch (e: Throwable) { }
            }
            val real = GuestRuntime.nativeActivity(dir)
            if (real == null) {
                outView.text = "I couldn't find this game's start screen, so it can't be started. Send the Guest log's import report so it can be added."
                return
            }
            startReal(pkg, real)
            return
        }
        // Unity: the game's own launcher activity runs through the same set-up as any other game (its Application class, its
        // startup providers such as Firebase, the package manager answers), which commercial Unity games depend on. The
        // older launcher, where this app creates the Unity player itself, has none of that, so it stays as the fallback.
        val real = GuestRuntime.nativeActivity(dir)
        val older = { vulkan: Boolean ->
            val i = Intent(this, GuestActivity::class.java)
            i.putExtra("pkg", pkg)
            if (vulkan) i.putExtra("unity", "-force-vulkan")
            startActivity(i)
        }
        val modes = if (real != null) arrayOf(
            "1. Vulkan (forced)",
            "2. Auto graphics (Unity chooses)",
            "3. Older launcher, Vulkan (forced)",
            "4. Older launcher, auto graphics")
        else arrayOf("1. Vulkan (forced)", "2. Auto graphics (Unity chooses)")
        MaterialAlertDialogBuilder(this)
            .setTitle("Launch mode")
            .setItems(modes) { _, which ->
                if (real != null && which < 2) startReal(pkg, real, if (which == 0) "-force-vulkan" else null)
                else older(which % 2 == 0)
            }
            .show()
    }

    // Starts the game's own activity class through the proxy. The game process is stopped
    // first so every launch begins clean (drivers and game libraries load once per process).
    private fun startReal(pkg: String, activity: String, unityArgs: String? = null) {
        outView.text = "Starting $activity ..."
        Util.killGuestProcess(this)
        Handler(Looper.getMainLooper()).postDelayed({
            val i = Intent(this, GuestRuntime.proxyFor(this, File(filesDir, "guests/$pkg/base.apk"), activity))
            i.putExtra(GuestRuntime.EXTRA_PKG, pkg)
            i.putExtra(GuestRuntime.EXTRA_ACTIVITY, activity)
            if (unityArgs != null) i.putExtra("unity", unityArgs)      // the Unity player reads its command line from this extra
            startActivity(i)
        }, 600)
    }

    // Used by the build script: adb shell am start -n <app>/.MainActivity --es launch <pkg>
    private fun autoLaunch(pkg: String) {
        GLog.i("GuestHost", "auto launch requested: $pkg")
        val dir = File(filesDir, "guests/$pkg")
        if (!File(dir, "base.apk").exists()) {
            outView.text = "Auto launch: game not imported: $pkg"
            Log.e("GuestHost", "auto launch: game not imported: $pkg")
            return
        }
        Thread {
            var act = GuestRuntime.nativeActivity(dir)
            if (act == null) {
                try { Importer.reanalyze(this, pkg) } catch (t: Throwable) { }
                act = GuestRuntime.nativeActivity(dir)
            }
            val found = act
            runOnUiThread {
                if (found != null) {
                    startReal(pkg, found)
                } else {
                    outView.text = "Auto launch: no game activity recorded for $pkg"
                    Log.e("GuestHost", "auto launch: no game activity recorded for $pkg")
                }
            }
        }.start()
    }

    // ---------- log viewer ----------

    private fun readLog(lines: Int): String = try {
        val p = ProcessBuilder("logcat", "-d", "-t", lines.toString())
            .redirectErrorStream(true).start()
        p.inputStream.bufferedReader().readText()
    } catch (e: Throwable) {
        "Can't read the log: $e"
    }

    private fun showLog() {
        outView.text = "Reading log..."
        Thread {
            val text = readLog(250)
            runOnUiThread { outView.text = text }
        }.start()
    }

    private fun importDriver(u: Uri) {
        outView.text = "Importing the driver..."
        Thread {
            val msg = Drivers.import(this, u)
            AppReport.step(this, "driver import finished: ${msg.substringBefore('\n')}")
            runOnUiThread { outView.text = msg }
        }.start()
    }

    // A panel that rises from the bottom, with full-size rows.
    private fun sheet(title: String, sub: String?, build: (LinearLayout, () -> Unit) -> Unit) {
        val d = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(28)) }
        box.addView(com.google.android.material.bottomsheet.BottomSheetDragHandleView(this))
        box.addView(label(title, 26f, cText, true).apply { setPadding(dp(8), dp(4), dp(8), if (sub == null) dp(16) else dp(4)) })
        if (sub != null) box.addView(label(sub, 14f, cSub).apply { setPadding(dp(8), 0, dp(8), dp(16)) })
        build(box) { d.dismiss() }
        d.setContentView(androidx.core.widget.NestedScrollView(this).apply { addView(box) })
        d.findViewById<android.view.View>(com.google.android.material.R.id.design_bottom_sheet)?.background =
            android.graphics.drawable.GradientDrawable().apply {
                setColor(cBg); val r = dp(32).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        d.behavior.skipCollapsed = true
        d.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        d.show()
    }

    // one row of a sheet: the chosen one is filled, and a row that can be removed carries its own button
    private fun option(g: LinearLayout, title: String, sub: String?, chosen: Boolean = false, remove: (() -> Unit)? = null, onClick: () -> Unit) {
        val c = card(g, onClick)
        c.minimumHeight = dp(68)
        if (chosen) (c.parent as com.google.android.material.card.MaterialCardView).setCardBackgroundColor(Theme.mix(cCard, cur.first, 0.3f))
        c.addView(texts(title, sub), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (chosen) c.addView(android.widget.ImageView(this).apply { setImageResource(R.drawable.ic_check); setColorFilter(cText); contentDescription = "In use" },
            LinearLayout.LayoutParams(dp(24), dp(24)))
        if (remove != null) c.addView(label("Remove", 13f, cAccent, true).apply {
            gravity = android.view.Gravity.CENTER; minWidth = dp(64); minHeight = dp(44); isClickable = true; isFocusable = true
            setOnClickListener { remove() }
        })
    }

    // one choice out of a list; a text in brackets becomes the row's second line
    private fun pick(title: String, labels: List<String>, current: Int, onPick: (Int) -> Unit): Unit = sheet(title, null) { box, close ->
        group(box, null) { g ->
            labels.forEachIndexed { i, l ->
                val more = if (l.endsWith(")") && l.contains(" (")) l.substringAfter(" (").dropLast(1) else null
                option(g, if (more == null) l else l.substringBefore(" ("), more, i == current) { close(); onPick(i) }
            }
        }
    }

    private fun chooseDriverImport(): Unit = sheet("Import a driver", "A .zip driver package or a single .so file") { box, close ->
        group(box, null) { g ->
            option(g, "System file picker", "Android's own file window") { close(); systemDriverPicker() }
            option(g, "Browse in Epinephro", "Use this if the app closes while you are picking") {
                close()
                val top = android.os.Environment.getExternalStorageDirectory()
                val downloads = java.io.File(top, android.os.Environment.DIRECTORY_DOWNLOADS)
                browseDriver(if (downloads.listFiles() != null) downloads else top)
            }
        }
    }

    // Choosing the driver inside the app: on low-memory phones Android closes the app while the system's file picker is in front.
    private fun browseDriver(dir: java.io.File) {
        val top = android.os.Environment.getExternalStorageDirectory()
        val all = dir.listFiles()
        if (all == null) { systemDriverPicker(); return }
        val shown = all.filter { !it.name.startsWith(".") && (it.isDirectory || it.name.endsWith(".zip", true) || it.name.endsWith(".so", true)) }
            .sortedWith(compareBy<java.io.File>({ !it.isDirectory }, { it.name.lowercase() }))
        val up = if (dir != top) dir.parentFile else null
        AppReport.step(this, "driver import: browsing ${dir.path}")
        sheet(if (dir == top) "Choose a driver" else dir.name, if (shown.isEmpty()) "No folders, .zip or .so files here." else null) { box, close ->
            group(box, null) { g ->
                if (up != null) option(g, "\u2191 Up a folder", null) { close(); browseDriver(up) }
                for (f in shown) option(g, f.name, if (f.isDirectory) "Folder" else Caches.fmt(f.length())) {
                    close()
                    if (f.isDirectory) browseDriver(f) else importDriver(Uri.fromFile(f))
                }
            }
        }
    }

    private fun systemDriverPicker() {
        AppReport.step(this, "driver import: opening the file picker")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, driverRequest)
    }

    private fun appReport() {
        Thread {
            val ok = AppReport.write(applicationContext)
            runOnUiThread { outView.text = if (ok) "Saved to Epinephro/logs/latestappcrash.txt on the phone's storage. Send that file." else "Couldn't save it: allow storage access for Epinephro." }
        }.start()
    }

    private fun copyLog() {
        Thread {
            val text = readLog(700)
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("log", text))
                outView.text = "Copied the last 700 log lines to the clipboard."
            }
        }.start()
    }

    private fun chooseGpu(out: TextView): Unit = pick("GPU the game sees", GpuSpoof.presets.map { it.label }, GpuSpoof.index(this)) { which ->
        GpuSpoof.set(this, which)
        out.text = "GPU spoof: ${GpuSpoof.presets[which].label}\nApplies the next time the game starts."
    }

    private fun chooseDevice(out: TextView): Unit = pick("Phone the game sees", GpuSpoof.devices.map { it.label }, GpuSpoof.deviceIndex(this)) { which ->
        GpuSpoof.setDevice(this, which)
        out.text = "Device spoof: ${GpuSpoof.devices[which].label}\nGPU: ${GpuSpoof.presets[GpuSpoof.index(this)].label}\n" +
            "CPU: ${GpuSpoof.cpus[GpuSpoof.cpuIndex(this)].label}\nApplies the next time the game starts."
    }

    // ---------- Vulkan driver choice ----------

    private fun chooseDriver(out: TextView) {
        val drivers = Drivers.list(this)
        if (drivers.isEmpty()) { out.text = "No driver found."; return }
        val used = Drivers.currentId(this)
        sheet("Vulkan driver", "Applies the next time the game starts") { box, close ->
            group(box, null) { g ->
                for (d in drivers) {
                    val about = if (d.id == Drivers.SYSTEM_ID) "The phone's own" else listOf(d.kind, d.version).filter { it.isNotEmpty() }.joinToString(" · ")
                    val delete: (() -> Unit)? = if (d.id == Drivers.SYSTEM_ID) null else ({
                        MaterialAlertDialogBuilder(this).setTitle("Delete this driver?").setMessage(d.name)
                            .setPositiveButton("Delete") { _, _ ->
                                close()
                                out.text = if (Drivers.delete(this, d.id)) "Deleted ${d.name}." else "Couldn't delete ${d.name}."
                                refreshPage()
                            }.setNegativeButton("Cancel", null).show()
                    })
                    option(g, d.name, about, d.id == used, delete) {
                        close()
                        Drivers.select(this, d.id)
                        out.text = "Driver: ${d.label}\nApplies the next time the game starts. If the game then fails to start, pick another driver or the system driver."
                        refreshPage()
                    }
                }
            }
            group(box, "Add more") { g ->
                option(g, "Download drivers", "From GitHub") { close(); chooseDriverRepo() }
                option(g, "Import a driver", "From a file on this phone") { close(); chooseDriverImport() }
            }
        }
    }

    // ----- downloading drivers from GitHub -----

    private fun chooseDriverRepo(): Unit = sheet("Download drivers", if (Drivers.isMali()) "These are for Adreno GPUs" else "Pick a source") { box, close ->
        group(box, null) { g ->
            for (r in DriverRepo.list(this)) {
                val forget: (() -> Unit)? = if (r.builtIn) null else ({ close(); DriverRepo.remove(this, r.path); chooseDriverRepo() })
                option(g, r.title, r.path, remove = forget) { close(); listDrivers(r) }
            }
        }
        group(box, null) { g -> option(g, "Add a repository", "Any GitHub repository with driver .zip files") { close(); addDriverRepo() } }
    }

    private fun addDriverRepo() {
        val input = android.widget.EditText(this).apply { hint = "owner/name or a github.com link"; setSingleLine() }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(label("A driver is code that runs inside your games. Only add repositories you trust.", 12f, cSub))
        }
        MaterialAlertDialogBuilder(this).setTitle("Add a repository").setView(wrap)
            .setPositiveButton("Add") { _, _ ->
                val path = DriverRepo.parse(input.text.toString())
                if (path == null) outView.text = "That isn't a GitHub repository. Type it as owner/name."
                else { DriverRepo.add(this, path); chooseDriverRepo() }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun listDrivers(repo: DriverRepo.Repo) {
        var cancelled = false
        val wait = MaterialAlertDialogBuilder(this).setTitle(repo.title).setMessage("Looking for drivers...").setView(loading())
            .setNegativeButton("Cancel") { _, _ -> cancelled = true }.setCancelable(false).show()
        Thread {
            val found = try { Result.success(DriverRepo.assets(repo.path)) } catch (t: Throwable) { Result.failure(t) }
            runOnUiThread {
                if (cancelled || isFinishing || isDestroyed) return@runOnUiThread
                wait.dismiss()
                val list = found.getOrNull()
                if (list == null || list.isEmpty()) {
                    val why = found.exceptionOrNull()?.let { if (it is java.io.IOException) "Couldn't reach GitHub. Check the internet connection." else it.message }
                        ?: "This repository has no driver .zip files in its releases."
                    MaterialAlertDialogBuilder(this).setTitle(repo.title).setMessage(why)
                        .setPositiveButton("Back") { _, _ -> chooseDriverRepo() }.setNegativeButton("Close", null).show()
                } else {
                    sheet(repo.title, repo.path) { box, close ->
                        group(box, null) { g ->
                            for (a in list) option(g, a.name.removeSuffix(".zip"), "${a.tag} · ${Caches.fmt(a.size)}") { close(); downloadDriver(a) }
                        }
                        group(box, null) { g -> option(g, "Back to sources", null) { close(); chooseDriverRepo() } }
                    }
                }
            }
        }.start()
    }

    private fun loading(): android.view.View = android.widget.FrameLayout(this).apply {
        setPadding(0, dp(16), 0, 0)
        addView(com.google.android.material.loadingindicator.LoadingIndicator(this@MainActivity),
            android.widget.FrameLayout.LayoutParams(dp(64), dp(64), android.view.Gravity.CENTER))
    }

    private fun downloadDriver(a: DriverRepo.Asset) {
        if (driverDownloading) { outView.text = "A driver is already downloading."; return }
        driverDownloading = true
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val bar = com.google.android.material.progressindicator.LinearProgressIndicator(this).apply {
            isIndeterminate = true
            trackThickness = dp(8); trackCornerRadius = dp(4)
            setWaveAmplitude(dp(3)); setWavelength(dp(40)); setWaveSpeed(dp(20))
        }
        val wrap = LinearLayout(this).apply {
            setPadding(dp(24), dp(16), dp(24), 0)
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("Downloading driver").setMessage(a.name.removeSuffix(".zip")).setView(wrap)
            .setNegativeButton("Cancel") { _, _ -> cancelled.set(true) }.setCancelable(false).show()
        val app = applicationContext
        Thread {
            var added: Drivers.Info? = null
            val msg = DriverRepo.install(app, a, { cancelled.get() }, { p -> runOnUiThread { bar.setProgressCompat(p, true) } }) { added = it }
            runOnUiThread {
                driverDownloading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                dialog.dismiss()
                val d = added
                if (d == null) outView.text = msg
                else MaterialAlertDialogBuilder(this).setTitle("Driver added")
                    .setMessage(d.label + if (d.minApi > android.os.Build.VERSION.SDK_INT) "\n\nWarning: it asks for Android API ${d.minApi} and this phone has ${android.os.Build.VERSION.SDK_INT}." else "")
                    .setPositiveButton("Use it") { _, _ ->
                        Drivers.select(this, d.id); outView.text = "Driver: ${d.label}\nApplies the next time the game starts. If the game then fails to start, pick another driver or the system driver."; refreshPage()
                    }
                    .setNegativeButton("Not now", null).show()
            }
        }.start()
    }
    private var driverDownloading = false

    private fun toggleDepthCap(out: TextView) {
        val on = !Tweaks.depthCap(this)
        Tweaks.setDepthCap(this, on)
        out.text = if (on) "Depth capture ON: the layer keeps a copy of the game's scene depth for the depth effects. Costs some memory bandwidth; games with multisampled depth are not captured. It is also switched on by itself when a depth effect is enabled. Applies the next time the game starts."
                   else "Depth capture OFF (stays on while a depth effect is enabled). Applies the next time the game starts."
    }

    private fun toggleDepthHalf(out: TextView) {
        val on = !Tweaks.depthHalf(this)
        Tweaks.setDepthHalf(this, on)
        out.text = if (on) "Half-size depth ON: the depth copy is a quarter of the data (less memory traffic, good for weaker GPUs such as Adreno 6xx). Depth edges are coarser, so AO and GI are slightly softer at object edges. Falls back to full size if the GPU cannot shrink depth. Applies the next time the game starts."
                   else "Half-size depth OFF: full-size depth copy. Applies the next time the game starts."
    }

    private fun toggleKgslTrace(out: TextView) {
        val on = !Tweaks.kgslTrace(this)
        Tweaks.setKgslTrace(this, on)
        out.text = if (on) "GPU command trace ON (needs Light mode OFF). Play the same scene for about 2 minutes with the driver you want to record, then send the files in Android/data/<this app>/files/kgsltrace (trace.txt and submit_*.kgt). Run it once with Turnip and once with the stock driver to compare. It only observes. Applies the next time the game starts."
                   else "GPU command trace OFF. Applies the next time the game starts."
    }

    private fun toggleHdr(out: TextView) {
        val screen = Tweaks.hdrScreen(this)
        if (screen == null) {
            out.text = "This screen does not report HDR10 support, so HDR output can't be turned on."
            return
        }
        val on = !Tweaks.hdr(this)
        Tweaks.setHdr(this, on)
        out.text = if (on) "HDR10 output ON (screen peak ${if (screen > 0) "$screen nits" else "not reported, 600 assumed"}). A game that has its own HDR output is passed through untouched, with no extra pass. Any other game gets its picture expanded to HDR10 (brighter highlights, wide gamut) by one light full-screen pass: that is a guess, not real HDR. The Guest log says whether the game outputs HDR itself (Light mode OFF to see it). Applies the next time the game starts."
                   else "HDR10 output OFF. Applies the next time the game starts."
    }

    // GPU time of each upscaler's shader, measured in the app with the system or the selected custom driver, no game
    private fun benchUpscalers() {
        if (busy) { outView.text = "Busy, wait for the current task to finish"; return }
        MaterialAlertDialogBuilder(this).setTitle("Test with which driver?")
            .setItems(arrayOf("System driver", "Custom driver (the selected one)")) { _, d ->
                val custom = d == 1
                val pcts = intArrayOf(77, 67, 59, 50)
                val labels = arrayOf("Ultra Quality (game at 77 % of the screen)", "Quality (67 %)", "Balanced (59 %)", "Performance (50 %)")
                MaterialAlertDialogBuilder(this).setTitle("Game resolution")
                    .setItems(labels) { _, r -> runBench(custom, pcts[r]) }.setNegativeButton("Cancel", null).show()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun runBench(custom: Boolean, pct: Int) {
        val dm = resources.displayMetrics
        val ow = maxOf(dm.widthPixels, dm.heightPixels); val oh = minOf(dm.widthPixels, dm.heightPixels)
        val iw = (ow * pct / 100) and 1.inv(); val ih = (oh * pct / 100) and 1.inv()
        val p = Util.paths(this, custom)
        if (custom) customOpened = true
        busy = true
        outView.text = "Measuring the upscalers at ${iw}x${ih} to ${ow}x${oh}. This takes a few seconds, keep the app open."
        Thread {
            val r = try { Native.bench(p[0], p[1], p[2], p[3], custom, iw, ih, ow, oh) } catch (t: Throwable) { "The test failed: $t" }
            runOnUiThread {
                busy = false
                outView.text = r
                MaterialAlertDialogBuilder(this).setTitle("Upscaler GPU cost (" + (if (custom) "custom driver" else "system driver") + ")").setMessage(r).setPositiveButton("Close", null).show()
            }
        }.start()
    }

    private fun customResolution(out: TextView, sw: Int, sh: Int) {
        val wBox = android.widget.EditText(this).apply { hint = "width"; inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(Tweaks.resW(this@MainActivity).takeIf { it > 0 }?.toString() ?: "") }
        val hBox = android.widget.EditText(this).apply { hint = "height"; inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(Tweaks.resH(this@MainActivity).takeIf { it > 0 }?.toString() ?: "") }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0); addView(wBox); addView(hBox) }
        MaterialAlertDialogBuilder(this)
            .setTitle("Custom resolution (landscape, e.g. 1280 x 576)")
            .setView(box)
            .setPositiveButton("Set") { _, _ ->
                val w = wBox.text.toString().toIntOrNull() ?: 0
                val h = hBox.text.toString().toIntOrNull() ?: 0
                if (w < 320 || h < 180 || w > sw * 2 || h > sh * 2) { out.text = "Not set: width at least 320, height at least 180, and no more than twice the screen." }
                else {
                    Tweaks.setRes(this, w, h)
                    out.text = "Resolution: $w x $h, scaled to the screen. Applies the next time the game starts. If the game misbehaves, set it back to Native."
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseUpscaler(out: TextView): Unit = pick("Upscaler", Tweaks.upscalers, Tweaks.upscaler(this)) { which ->
        Tweaks.setUpscaler(this, which)
        out.text = if (which == 0) "No upscaler: Android does a plain scale. Applies the next time the game starts."
        else "Upscaler: ${Tweaks.upscalers[which]}. Whenever the game renders smaller than the screen (the Resolution you set here, " +
            "or the game's own resolution option) the picture is upscaled to the screen. " +
            (if (Tweaks.resW(this) <= 0 && which != 6) "With Resolution on Native it only works if the game itself is set below the screen size. " else "") +
            "Applies the next time the game starts. If the screen goes black, turn the upscaler off."
    }

    private fun editTurnipEnv(out: TextView) {
        val et = android.widget.EditText(this).apply {
            setText(Tweaks.tuExtra(this@MainActivity))
            hint = "TU_DEBUG=noubwc\nFD_MESA_DEBUG=..."
            setHorizontalScrollBarEnabled(false)
            minLines = 3
            gravity = android.view.Gravity.TOP
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Turnip environment variables")
            .setMessage("One NAME=VALUE per line. Only the Turnip driver reads them. A gmem/sysmem choice above is added to TU_DEBUG.")
            .setView(et)
            .setPositiveButton("Save") { _, _ ->
                Tweaks.setTuExtra(this, et.text.toString())
                out.text = "Turnip variables saved. Applies the next time the game starts."
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseRcas(out: TextView) {
        val bar = M3Seek(this, 100, Tweaks.rcasPercent(this@MainActivity)) { }
        val label = TextView(this).apply { setPadding(48, 32, 48, 0) }
        fun show(p: Int) { label.text = "RCAS sharpness: $p %  (${"%.2f".format(Tweaks.rcasStops(p))} stops; 100 % is the sharpest; 0 % skips the sharpening pass, which is faster)" }
        show(bar.progress)
        bar.addOnChangeListener { _, v, _ -> show(v.toInt()) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 16, 24, 0); addView(label); addView(bar) }
        MaterialAlertDialogBuilder(this)
            .setTitle("FSR 1 sharpening (RCAS)")
            .setView(box)
            .setPositiveButton("Set") { _, _ ->
                Tweaks.setRcasPercent(this, bar.progress)
                out.text = "RCAS sharpness ${bar.progress} %. Only used when the upscaler is FSR 1. Applies the next time the game starts."
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseCas(out: TextView) {
        val bar = M3Seek(this, 100, Tweaks.casPercent(this@MainActivity)) { }
        val label = TextView(this).apply { setPadding(48, 32, 48, 0) }
        fun show(p: Int) { label.text = "CAS strength: $p %  (0 % = no sharpening and the extra reads are skipped; flat areas are always skipped)" }
        show(bar.progress)
        bar.addOnChangeListener { _, v, _ -> show(v.toInt()) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 16, 24, 0); addView(label); addView(bar) }
        MaterialAlertDialogBuilder(this)
            .setTitle("EGSR-CAS sharpening")
            .setView(box)
            .setPositiveButton("Set") { _, _ ->
                Tweaks.setCasPercent(this, bar.progress)
                out.text = "CAS strength ${bar.progress} %. Only used when the upscaler is EGSR-CAS. Applies the next time the game starts."
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseEpiSr2(out: TextView) {
        data class P(val idx: Int, val name: String, val max: Int, val fmt: (Int) -> String)
        val ps = listOf(
            P(0, "Edge boost (0 = plain cubic, 2.00 default)", 400) { "%.2f".format(it / 100f) },
            P(1, "Edge soft limit (smaller = gentler on strong edges)", 150) { "%.3f".format(it / 1000f) },
            P(2, "Edge threshold (smaller = more pixels count as edges)", 40) { "%.3f".format(it / 1000f) },
            P(3, "Edge overshoot margin (share of local contrast, 0 = hard clamp)", 400) { "%.3f".format(it / 1000f) },
            P(5, "Detail sharpness, LumaSharpen style (0 = off, works away from edges)", 400) { "%.2f".format(it / 100f) },
            P(6, "Detail sharpness clamp (largest change per pixel)", 100) { "%.3f".format(it / 1000f) },
            P(7, "Detail sharpness reach (1.00 = about one output pixel)", 300) { "%.2f".format(it / 100f) },
            P(8, "Texture noise floor (0 = off, higher = leave smooth areas alone)", 100) { "%.3f".format(it / 1000f) })
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 16, 24, 0) }
        val bars = ps.map { p ->
            val bar = M3Seek(this, p.max, Tweaks.ep2(this, p.idx).coerceIn(0, p.max)) { }
            val label = TextView(this).apply { setPadding(24, 24, 24, 0) }
            fun show(v: Int) { label.text = "${p.name}: ${p.fmt(v)}" }
            show(bar.progress); bar.addOnChangeListener { _, v, _ -> show(v.toInt()) }
            box.addView(label); box.addView(bar); p.idx to bar
        }
        val cmp = com.google.android.material.checkbox.MaterialCheckBox(this).apply { text = "Compare: left half of the screen is plain bilinear"; isChecked = Tweaks.ep2(this@MainActivity, 4) == 1 }
        box.addView(cmp)
        MaterialAlertDialogBuilder(this)
            .setTitle("EGSR tuning")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Set") { _, _ ->
                bars.forEach { (i, b) -> Tweaks.setEp2(this, i, b.progress) }
                Tweaks.setEp2(this, 4, if (cmp.isChecked) 1 else 0)
                out.text = "EGSR set. Only used when the upscaler is EGSR. Applies the next time the game starts."
            }
            .setNeutralButton("Defaults") { _, _ ->
                Tweaks.ep2Defaults.forEachIndexed { i, v -> Tweaks.setEp2(this, i, v) }
                out.text = "EGSR back to defaults."
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleStretch(out: TextView) {
        val on = !Tweaks.stretch(this)
        Tweaks.setStretch(this, on)
        out.text = if (on) "Stretch to fit ON: a picture with a different ratio than the screen is stretched over the whole screen. Applies the next time the game starts."
                   else "Stretch to fit OFF: the picture keeps its ratio, with black bars at the sides or top and bottom (for a Resolution with another ratio, or a game resolution of another ratio). " +
                        "Applies the next time the game starts."
    }

    private fun importLossless(out: TextView) {
        out.text = "Pick Lossless.dll from your copy of Lossless Scaling (Steam: steamapps/common/Lossless Scaling/Lossless.dll). " +
            "It is only read on this phone to get the frame generation shaders; the app does not include it."
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(i, lsfgRequest)
    }

    private fun checkLossless(out: TextView) {
        out.text = "Checking Lossless.dll..."
        Thread {
            val msg = Lsfg.check(this)
            runOnUiThread { out.text = msg }
        }.start()
    }

    private fun toggleLsfg(out: TextView) {
        if (!Tweaks.fgReady(this)) { out.text = "Import Lossless.dll first (the button below), or choose the Win-FG or ZeroFG engine in the frame generation settings."; return }
        val on = !Tweaks.lsfg(this)
        Tweaks.setLsfg(this, on)
        out.text = if (on) "Frame generation ON (${Tweaks.fgMultiplier(this)}x), using ${listOf("the shaders from your Lossless.dll", "the built-in Win-FG engine", "the built-in ZeroFG engine")[Tweaks.fgEngine(this)]}. " +
                "It costs GPU time, so it may help less when the game is already GPU-bound, and it adds about one frame of delay. " +
                "Applies the next time the game starts. If the picture breaks or the game stalls, turn it off and send the Guest log."
                   else "Frame generation OFF. Applies the next time the game starts."
    }

    private fun chooseLsfg(out: TextView) {
        val ctx = this
        val modes = arrayOf("Performance (lighter, faster)", "Quality (heavier, cleaner motion)")
        val group = android.widget.RadioGroup(this).apply { setPadding(48, 24, 48, 0) }
        modes.forEachIndexed { i, s -> group.addView(com.google.android.material.radiobutton.MaterialRadioButton(ctx).apply { text = s; id = 100 + i }) }
        group.check(100 + (if (Tweaks.lsfgQuality(this)) 1 else 0))
        val bar = M3Seek(this, 20, Tweaks.lsfgFlowSteps(ctx)) { }
        val label = TextView(this).apply { setPadding(48, 32, 48, 0) }
        fun show(p: Int) { label.text = "Flow scale: ${"%.2f".format(java.util.Locale.US, p * 0.05)}  (lower = faster but rougher motion; values below 0.25 run as 0.25)" }
        show(bar.progress)
        bar.addOnChangeListener { _, v, _ -> show(v.toInt()) }
        val half = android.widget.CheckBox(this).apply { text = "Half precision shaders (experimental, Lossless only; falls back to 32-bit if the DLL has none)"; isChecked = Tweaks.lsfgHalf(ctx); setPadding(48, 24, 48, 0) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 16, 24, 0); addView(group); addView(label); addView(bar); addView(half) }
        MaterialAlertDialogBuilder(this)
            .setTitle("Lossless Scaling settings")
            .setView(box)
            .setPositiveButton("Set") { _, _ ->
                Tweaks.setLsfgQuality(this, group.checkedRadioButtonId == 101)
                Tweaks.setLsfgFlowSteps(this, bar.progress)
                Tweaks.setLsfgHalf(this, half.isChecked)
                out.text = "Lossless Scaling: ${if (Tweaks.lsfgQuality(this)) "quality" else "performance"} mode, flow scale ${"%.2f".format(java.util.Locale.US, bar.progress * 0.05)}. Applies the next time the game starts."
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseWinFg(out: TextView) {
        val ctx = this
        fun group(items: List<String>, checked: Int, base: Int) = android.widget.RadioGroup(ctx).apply {
            setPadding(48, 8, 48, 0)
            items.forEachIndexed { i, s -> addView(com.google.android.material.radiobutton.MaterialRadioButton(ctx).apply { text = s; id = base + i }) }
            check(base + checked)
        }
        fun title(t: String) = TextView(ctx).apply { text = t; setPadding(48, 28, 48, 0); setTypeface(typeface, android.graphics.Typeface.BOLD) }
        val method = group(Tweaks.wfgMethods, Tweaks.wfgMethod(ctx), 300)
        val preset = group(Tweaks.wfgPresets, Tweaks.wfgPreset(ctx), 310)
        val gm = group(Tweaks.wfgGms, Tweaks.wfgGm(ctx), 320)
        val lock = group(Tweaks.wfgLocks, Tweaks.wfgLock(ctx), 330)
        val hud = Tweaks.wfgHud(ctx).split(',').map { it.trim() }.let { if (it.size == 4) it else listOf("", "", "", "") }
        fun num(hint: String, v: String) = android.widget.EditText(ctx).apply {
            this.hint = hint; setText(v); inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val l = num("left %", hud[0]); val t = num("top %", hud[1]); val r = num("right %", hud[2]); val bt = num("bottom %", hud[3])
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(48, 0, 48, 0); addView(l); addView(t); addView(r); addView(bt) }
        val note = TextView(ctx).apply {
            text = "HUD box: the part of the picture that is not warped, so text and overlays don't ghost. Give its edges as percent of the picture " +
                "(for example 0, 0, 100, 12 is the top strip; 0, 85, 100, 100 the bottom strip). Leave empty for none."
            setPadding(48, 4, 48, 0); textSize = 12f
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; setPadding(24, 8, 24, 0)
            addView(title("Method")); addView(method)
            addView(title("Flow detail")); addView(preset)
            addView(title("Camera-motion correction")); addView(gm)
            addView(title("Automatic UI lock")); addView(lock)
            addView(title("HUD exclusion box")); addView(row); addView(note)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Win-FG settings")
            .setView(android.widget.ScrollView(ctx).apply { addView(box) })
            .setPositiveButton("Set") { _, _ ->
                val v = listOf(l, t, r, bt).map { it.text.toString().trim().toFloatOrNull() }
                var h = ""
                if (v.all { it != null }) {
                    val f = v.map { it!!.coerceIn(0f, 100f) }
                    if (f[0] < f[2] && f[1] < f[3]) h = f.joinToString(",") { "%.1f".format(java.util.Locale.US, it) }
                }
                Tweaks.setWfgLock(this, lock.checkedRadioButtonId - 330)
                Tweaks.setWfg(this, method.checkedRadioButtonId - 300, preset.checkedRadioButtonId - 310, gm.checkedRadioButtonId - 320, h)
                out.text = "Win-FG: ${Tweaks.fgDescribe(this).removePrefix("Win-FG, ")}. Applies the next time the game starts."
                refreshPage()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleDrs(out: TextView) {
        val on = !Tweaks.drsLock(this)
        Tweaks.setDrsLock(this, on)
        out.text = if (on) "Steady resolution ON: the game is made to think the GPU is fast, so its own dynamic resolution stays at the largest step and the picture stays sharp when you look around. The frame rate can drop in heavy scenes. Applies the next time the game starts."
                   else "Steady resolution OFF: the game changes its own resolution as it likes. Applies the next time the game starts."
    }

    private fun chooseCpu(out: TextView): Unit = pick("CPU the game sees", GpuSpoof.cpus.map { it.label }, GpuSpoof.cpuIndex(this)) { which ->
        GpuSpoof.setCpu(this, which)
        out.text = "CPU spoof: ${GpuSpoof.cpus[which].label}\nApplies the next time the game starts."
    }

    // ---------- UI ----------
    // A home screen with the games, a side menu (three lines, top left) with the settings sections, and a settings page
    // per game (press and hold a game). Settings changed on a game's page belong to that game only (see Prefs).

    // Colours come from Theme (dark or light, see Theme.kt). cur is the colour pair of the section being built.
    private val cBg get() = Theme.bg
    private val cBar get() = Theme.inset
    private val cCard get() = Theme.card
    private val cText get() = Theme.text
    private val cSub get() = Theme.sub
    private var cur: Pair<Int, Int> = Theme.pairFor("games")
    private val cAccent get() = Theme.accentText(cur)

    private lateinit var content: android.widget.FrameLayout
    private lateinit var toolbar: com.google.android.material.appbar.MaterialToolbar
    private lateinit var drawerPanel: LinearLayout
    private lateinit var scrim: android.view.View
    private lateinit var statusPanel: LinearLayout
    private var page = "games"          // games | graphics | framegen | device | tools | diag | game:<pkg>
    private var drawerOpen = false
    private var pageScroll: ScrollView? = null
    private val ui = Handler(Looper.getMainLooper())
    private var watched: android.content.SharedPreferences? = null
    private var quiet = false
    // saves a change the screen already shows; anything that needs other rows redrawn calls refreshPage() itself
    private fun quietly(change: () -> Unit) {
        quiet = true
        try { change() } finally { quiet = false }
    }
    private val prefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (quiet) return@OnSharedPreferenceChangeListener
        ui.removeCallbacks(refreshRunnable); ui.postDelayed(refreshRunnable, 150)
    }
    private val refreshRunnable = Runnable { refreshPage() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color)
        if (bold) typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)   // Material 3 uses the medium weight, not bold
    }

    private fun roundBg(color: Int, r: Int = 14) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color); cornerRadius = dp(r).toFloat()
    }

    // A section header (Material 3 label): the title in the section's colour; the switch cards after it use the same pair.
    private fun header(b: LinearLayout, text: String) {
        b.addView(label(text, 14f, cAccent, true).apply { setPadding(dp(8), dp(20), 0, dp(8)) })
    }

    // ----- Material 3 segmented lists: the rows of a group sit together, large corners outside and small ones inside -----

    // ----- rows that depend on a switch -----
    // A switch must not rebuild the page: that stalls its animation and swaps it for a new one already at the end. So
    // whatever depends on a switch is registered here and changes just itself. Cleared for every page that is built.
    private val live = ArrayList<() -> Unit>()
    private fun syncParts() { for (f in live.toList()) f() }
    private val syncRunnable = Runnable { syncParts() }

    // What `build` adds to `parent` is built again, in the same place, whenever `state` changes. `grouped` is false when
    // the parent is the page itself rather than one group of cards.
    private fun part(parent: LinearLayout, grouped: Boolean = true, state: () -> Any, build: (LinearLayout) -> Unit) {
        val marker = android.view.View(this).apply { visibility = android.view.View.GONE }
        parent.addView(marker)
        val mine = ArrayList<android.view.View>()
        fun add() {
            val from = parent.childCount
            build(parent)
            mine.clear()
            for (i in from until parent.childCount) mine.add(parent.getChildAt(i))
        }
        var last = state()
        add()
        live.add {
            val now = state()
            if (now != last) {
                last = now
                val had = ArrayList<Pair<String, android.view.View>>().also { out -> mine.forEach { rows(it, out) } }.map { it.first }.toSet()
                mine.forEach { parent.removeView(it) }
                add()
                var at = parent.indexOfChild(marker) + 1
                for (v in mine) { parent.removeView(v); parent.addView(v, at++) }
                if (grouped) roundGroup(parent)
                for (v in mine) {
                    val inside = ArrayList<Pair<String, android.view.View>>().also { rows(v, it) }
                    if (inside.isNotEmpty() && inside.all { it.first in had }) continue
                    val lp = v.layoutParams as LinearLayout.LayoutParams
                    val width = parent.width - parent.paddingLeft - parent.paddingRight - lp.leftMargin - lp.rightMargin
                    v.measure(android.view.View.MeasureSpec.makeMeasureSpec(maxOf(0, width), android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED))
                    open(v, v.measuredHeight)
                }
            }
        }
    }

    // Big corners at the ends of a run of cards, small ones between them. Run again when a row is put in or taken out.
    private fun roundGroup(g: LinearLayout) {
        val seen = (0 until g.childCount).map { g.getChildAt(it) }.filter { it.visibility != android.view.View.GONE }
        val n = seen.size
        for (i in 0 until n) {
            val v = seen[i] as? com.google.android.material.card.MaterialCardView ?: continue
            val first = i == 0 || seen[i - 1] !is com.google.android.material.card.MaterialCardView
            val last = i == n - 1 || seen[i + 1] !is com.google.android.material.card.MaterialCardView
            val round = com.google.android.material.shape.CornerFamily.ROUNDED
            val top = dp(if (first) 20 else 4).toFloat()
            val bottom = dp(if (last) 20 else 4).toFloat()
            v.shapeAppearanceModel = v.shapeAppearanceModel.toBuilder()
                .setTopLeftCorner(round, top).setTopRightCorner(round, top)
                .setBottomLeftCorner(round, bottom).setBottomRightCorner(round, bottom).build()
            (v.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(if (last) 0 else 2)
            val row = v.getChildAt(0)
            v.tag = Pair(top, bottom)
            if (row.foreground != null) row.foreground = cardRipple(top, bottom)
        }
    }

    private fun group(b: LinearLayout, title: String?, build: (LinearLayout) -> Unit) {
        val g = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        build(g)
        if (g.childCount == 0) return
        if (title != null) header(b, title)
        roundGroup(g)
        b.addView(g, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(if (title == null) 10 else 0) })
    }

    // rarely used rows, folded away until asked for
    private val openAdvanced = HashSet<String>()
    private fun advanced(b: LinearLayout, key: String, what: String, build: (LinearLayout) -> Unit) {
        val open = key in openAdvanced
        b.addView(android.widget.Space(this), LinearLayout.LayoutParams(1, dp(12)))
        group(b, null) { g ->
            action(g, "Advanced", if (open) "Tap to hide" else what) { if (!openAdvanced.remove(key)) openAdvanced.add(key); refreshPage() }
            val row = (g.getChildAt(0) as ViewGroup).getChildAt(0) as ViewGroup
            row.getChildAt(row.childCount - 1).rotation = if (open) -90f else 90f
            if (open) build(g)
        }
    }

    // a long explanation shows two lines; the info button shows all of it
    private fun addRowTexts(c: LinearLayout, title: String, sub: String?) {
        val t = texts(title, sub)
        val long = sub != null && sub.length > 80
        if (long) (t.getChildAt(1) as TextView).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        // in a card that stacks downwards, a zero width with a weight would squeeze the text away into a tall empty strip
        val line = if (c.orientation == LinearLayout.VERTICAL) LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            .also { c.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) } else c
        line.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (long) line.addView(android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_info); setColorFilter(cSub); setPadding(dp(12), dp(12), dp(12), dp(12))
            contentDescription = "About $title"
            val tv = android.util.TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) setBackgroundResource(tv.resourceId)
            setOnClickListener { MaterialAlertDialogBuilder(this@MainActivity).setTitle(title).setMessage(sub).setPositiveButton("Close", null).show() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
    }

    // the press highlight of a card's row, cut to the card's corners (a plain row ripple is a square)
    private fun morph(row: android.view.View) {
        val mc = row.parent as com.google.android.material.card.MaterialCardView
        Expressive.morphOnPress(row, mc,
            { @Suppress("UNCHECKED_CAST") (mc.tag as? Pair<Float, Float>) ?: Pair(dp(16).toFloat(), dp(16).toFloat()) },
            { (row.foreground as? android.graphics.drawable.RippleDrawable)?.findDrawableByLayerId(android.R.id.mask) as? android.graphics.drawable.GradientDrawable },
            dp(28).toFloat())
    }

    private fun cardRipple(top: Float, bottom: Float): android.graphics.drawable.Drawable {
        val tv = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.colorControlHighlight, tv, true)
        val color = if (tv.resourceId != 0) androidx.core.content.ContextCompat.getColorStateList(this, tv.resourceId)!!
            else android.content.res.ColorStateList.valueOf(tv.data)
        val mask = android.graphics.drawable.GradientDrawable().apply {
            setColor(android.graphics.Color.WHITE)
            cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
        }
        return android.graphics.drawable.RippleDrawable(color, null, mask)
    }

    // A Material 3 filled card; the returned layout is the row inside it.
    private fun card(b: LinearLayout, onClick: (() -> Unit)?): LinearLayout {
        val mc = com.google.android.material.card.MaterialCardView(this, null, com.google.android.material.R.attr.materialCardViewFilledStyle).apply {
            setCardBackgroundColor(cCard); radius = dp(16).toFloat(); cardElevation = 0f; strokeWidth = 0
        }
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            if (onClick != null) { isClickable = true; foreground = cardRipple(dp(16).toFloat(), dp(16).toFloat()); setOnClickListener { onClick() } }
        }
        mc.addView(c, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        b.addView(mc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        if (onClick != null) morph(c)
        return c
    }

    private fun texts(title: String, sub: String?): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(label(title, 16f, cText))
        if (!sub.isNullOrEmpty()) addView(label(sub, 13f, cSub).apply { setPadding(0, dp(2), 0, 0) })
    }

    private fun action(b: LinearLayout, title: String, sub: String?, danger: Boolean = false, opens: Boolean = true, onClick: () -> Unit) {
        val c = card(b, onClick)
        addRowTexts(c, title, sub)
        if (danger) ((c.getChildAt(0) as ViewGroup).getChildAt(0) as TextView).setTextColor(if (Theme.light) 0xFFB3261E.toInt() else 0xFFFFB4AB.toInt())
        if (opens) c.addView(android.widget.ImageView(this).apply { setImageResource(R.drawable.ic_chevron); setColorFilter(cSub) }, LinearLayout.LayoutParams(dp(24), dp(24)))
    }

    // a row that does its work on the spot: no arrow, since nothing opens
    private fun command(b: LinearLayout, title: String, sub: String?, onClick: () -> Unit) = action(b, title, sub, opens = false, onClick = onClick)

    // a row that only tells something: nothing happens when it is tapped
    private fun info(b: LinearLayout, title: String, sub: String?) = addRowTexts(card(b, null), title, sub)

    // Settings that only do something on an Adreno GPU get "(Adreno)" on a Mali phone; Adreno phones see the plain name.
    private fun ad(title: String): String = if (Drivers.isMali()) "$title (Adreno)" else title

    private fun toggle(b: LinearLayout, title: String, sub: String?, get: () -> Boolean, flip: () -> Unit) {
        val c = card(b, null)
        val sw = com.google.android.material.materialswitch.MaterialSwitch(this)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        sw.trackTintList = android.content.res.ColorStateList(states, intArrayOf(cur.first, Theme.mix(cCard, cSub, 0.25f)))
        sw.thumbTintList = android.content.res.ColorStateList(states, intArrayOf(android.graphics.Color.WHITE, cSub))
        var guard = false
        sw.isChecked = get()
        sw.setOnCheckedChangeListener { _, _ ->
            if (guard) return@setOnCheckedChangeListener
            holdRefresh()                       // let the switch finish its animation before the page is rebuilt
            quietly(flip)
            guard = true; sw.isChecked = get(); guard = false
            redraw()
            syncParts()
        }
        c.setOnClickListener { sw.toggle() }
        c.isClickable = true
        c.foreground = cardRipple(dp(16).toFloat(), dp(16).toFloat())
        morph(c)
        addRowTexts(c, title, sub)
        c.addView(sw)
    }

    // The one bold element of a page: a whole feature's on/off, filled with the section's colour while it is on.
    private fun mainSwitch(b: LinearLayout, title: String, sub: String?, get: () -> Boolean, flip: () -> Unit) {
        val fill = cur.first
        val onFill = if (android.graphics.Color.luminance(fill) > 0.35f) 0xFF15131A.toInt() else android.graphics.Color.WHITE
        val c = card(b, null)
        val mc = c.parent as com.google.android.material.card.MaterialCardView
        fun corner(on: Boolean) = dp(if (on) 44 else 20).toFloat()
        (mc.layoutParams as LinearLayout.LayoutParams).apply { topMargin = dp(8); bottomMargin = dp(8) }
        c.setPadding(dp(22), dp(18), dp(20), dp(18))
        val name = label(title, 18f, cText, true)
        val info = label(sub ?: "", 13f, cSub).apply { setPadding(0, dp(3), 0, 0) }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(name); if (!sub.isNullOrEmpty()) addView(info) }
        c.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(12) })
        val sw = com.google.android.material.materialswitch.MaterialSwitch(this)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        sw.trackTintList = android.content.res.ColorStateList(states, intArrayOf(onFill, Theme.mix(cCard, cSub, 0.25f)))
        sw.thumbTintList = android.content.res.ColorStateList(states, intArrayOf(fill, cSub))
        fun paint(on: Boolean, move: Boolean) {
            name.setTextColor(if (on) onFill else cText)
            info.setTextColor(if (on) onFill else cSub)
            if (!move) { mc.setCardBackgroundColor(if (on) fill else cCard); mc.radius = corner(on); return }
            val from = mc.radius
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280
                interpolator = android.view.animation.OvershootInterpolator(1.6f)
                addUpdateListener {
                    val f = it.animatedValue as Float
                    mc.radius = from + (corner(on) - from) * f
                    mc.setCardBackgroundColor(Theme.mix(if (on) cCard else fill, if (on) fill else cCard, f.coerceIn(0f, 1f)))
                }
                start()
            }
        }
        var guard = false
        sw.isChecked = get(); paint(sw.isChecked, false)
        sw.setOnCheckedChangeListener { _, _ ->
            if (guard) return@setOnCheckedChangeListener
            holdRefresh()
            quietly(flip)
            guard = true; sw.isChecked = get(); guard = false
            redraw()
            paint(sw.isChecked, true)
            c.foreground = cardRipple(corner(sw.isChecked), corner(sw.isChecked))
            // a whole feature's rows are many to build, so they come in once the switch has finished moving
            ui.removeCallbacks(syncRunnable); ui.postDelayed(syncRunnable, 330)
        }
        c.isClickable = true
        c.foreground = cardRipple(corner(get()), corner(get()))
        c.setOnClickListener { sw.toggle() }
        c.addView(sw)
    }

    // A setting with a few fixed values: they are all on the row, the chosen one filled, so no dialog is needed.
    private fun choices(b: LinearLayout, title: String, sub: String?, labels: List<String>, current: Int, perRow: Int = labels.size, icons: IntArray? = null, onPick: (Int) -> Unit): LinearLayout {
        val c = card(b, null)
        c.orientation = LinearLayout.VERTICAL
        c.gravity = android.view.Gravity.START
        addRowTexts(c, title, sub)
        val fill = cur.first
        val onFill = if (android.graphics.Color.luminance(fill) > 0.35f) 0xFF15131A.toInt() else android.graphics.Color.WHITE
        val themed = android.view.ContextThemeWrapper(this, R.style.ThemeOverlay_Epi_Choice)
        val checked = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        labels.indices.chunked(perRow).forEachIndexed { r, items ->
            val row = com.google.android.material.button.MaterialButtonToggleGroup(this).apply { isSingleSelection = true }
            var chosen = android.view.View.NO_ID
            for (i in items) {
                val btn = com.google.android.material.button.MaterialButton(themed).apply {
                    id = android.view.View.generateViewId()
                    text = labels[i]; isAllCaps = false; textSize = 13f; maxLines = 1
                    isCheckable = true
                    minWidth = 0; minimumWidth = 0
                    setPadding(dp(2), 0, dp(2), 0)
                    backgroundTintList = android.content.res.ColorStateList(checked, intArrayOf(fill, cBar))
                    setTextColor(android.content.res.ColorStateList(checked, intArrayOf(onFill, cText)))
                    contentDescription = "$title: ${labels[i]}"
                    if (icons != null) {        // a small picture in front of the word, in the word's colour
                        setIconResource(icons[i]); iconSize = dp(18); iconPadding = dp(4)
                        iconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START
                        iconTint = android.content.res.ColorStateList(checked, intArrayOf(onFill, cText))
                    }
                    setOnClickListener { holdRefresh(); quietly { onPick(i) }; redraw(); refreshPage() }   // the shapes finish moving first
                }
                if (i == current) chosen = btn.id
                row.addView(btn, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
            if (chosen != android.view.View.NO_ID) { row.check(chosen); row.isSelectionRequired = true }
            val whole = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(row, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, items.size.toFloat()))
                if (items.size < perRow) addView(android.widget.Space(this@MainActivity), LinearLayout.LayoutParams(0, 1, (perRow - items.size).toFloat()))
            }
            c.addView(whole, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(if (r == 0) 10 else 2) })
        }
        return c
    }

    // the drawings of the page on screen, so that they can start moving the moment a setting changes
    private var resPicture: ResolutionPicture? = null
    private var framePicture: GeneratedFrames? = null
    private var resWords: (() -> Unit)? = null      // brings the sentence under the resolution picture up to date
    private fun redraw() {
        val (sw, sh) = Tweaks.screenSize(this)
        val w = Tweaks.resW(this); val h = Tweaks.resH(this)
        val moved = (if (w <= 0 || h <= 0) resPicture?.show(sw, sh) else resPicture?.show(w, h)) == true
        // rebuilding the page stalls the screen for a moment: wait until the drawing has finished moving
        resPicture?.let { if (moved && it.isAttachedToWindow) { holdRefresh(it.moveMs + 40); resWords?.invoke() } }
        framePicture?.show(Tweaks.lsfg(this) && Tweaks.fgReady(this), Tweaks.fgMultiplier(this))
    }

    // What the game will draw and what happens to it on the way to the screen, at the top of the graphics page.
    private fun renderReadout(b: LinearLayout) {
        val (sw, sh) = Tweaks.screenSize(this)
        val rw = Tweaks.resW(this); val rh = Tweaks.resH(this); val up = Tweaks.upscaler(this)
        val native = rw <= 0 || rh <= 0
        val w = if (native) sw else rw; val h = if (native) sh else rh
        fun sentence(): String {
            val screen = "$sw × $sh"
            var path = when {
                native && up == 0 -> "the screen's own size"
                native -> "the screen's own size, unless the game renders lower"
                up == 0 -> "scaled to $screen without an upscaler"
                else -> "upscaled to $screen with ${Tweaks.upscalers[up].substringBefore(" (")}"
            }
            if (Tweaks.lsfg(this) && Tweaks.fgReady(this)) path += ", with frame generation"
            if (w.toLong() * sh != h.toLong() * sw) path += if (Tweaks.stretch(this)) ", stretched to fill" else ", with black bars"
            return path.replaceFirstChar { it.uppercase() }
        }
        val path = sentence()
        val fill = cur.first
        val onFill = if (android.graphics.Color.luminance(fill) > 0.35f) 0xFF15131A.toInt() else android.graphics.Color.WHITE
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = roundBg(cCard, 28); setPadding(dp(14), dp(14), dp(14), dp(14)); tag = "readout"
            val drawing = ResolutionPicture(this@MainActivity, "res:${Prefs.scope}", sw, sh, w, h, fill, onFill, Theme.mix(cCard, cSub, 0.6f))
            resPicture = drawing
            addView(drawing,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val words = label(path, 13f, cSub).apply { gravity = android.view.Gravity.CENTER; setPadding(0, dp(10), 0, 0) }
            addView(words)
            contentDescription = "Game resolution $w by $h. $path"
            val card = this
            val update = { val now = sentence(); words.text = now; card.contentDescription = "Game resolution ${Tweaks.resW(this@MainActivity).takeIf { it > 0 } ?: sw} by ${Tweaks.resH(this@MainActivity).takeIf { it > 0 } ?: sh}. $now" }
            resWords = update
            live.add { update() }
        }
        b.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
    }

    // a drawing in a card of its own, with a line saying how to read it
    private fun picture(b: LinearLayout, view: android.view.View, caption: String): TextView {
        val c = card(b, null)
        c.orientation = LinearLayout.VERTICAL
        c.tag = "picture"       // on the inner row: group() uses the card's own tag
        c.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val words = label(caption, 12f, cSub).apply { setPadding(0, dp(8), 0, 0) }
        c.addView(words)
        return words
    }

    private fun resolutionChoices(b: LinearLayout) {
        val (sw, sh) = Tweaks.screenSize(this)
        val pcts = intArrayOf(100, 90, 80, 75, 66, 50)
        fun sized(p: Int) = Pair((sw * p / 100) / 2 * 2, (sh * p / 100) / 2 * 2)
        val w = Tweaks.resW(this); val h = Tweaks.resH(this)
        val at = if (w <= 0) 0 else pcts.indices.firstOrNull { sized(pcts[it]) == Pair(w, h) } ?: pcts.size
        choices(b, "Resolution", "The game is told the screen is this size, so a smaller one means fewer pixels to draw",
            pcts.map { if (it == 100) "Native" else "$it%" } + "Custom", at, 4) { i ->
            if (i == pcts.size) customResolution(outView, sw, sh)
            else { val (nw, nh) = if (pcts[i] == 100) Pair(0, 0) else sized(pcts[i]); Tweaks.setRes(this, nw, nh) }
        }
    }

    // ----- settings groups (the same code serves the defaults and a game's own page) -----

    private fun addGraphics(b: LinearLayout) {
        renderReadout(b)
        group(b, "Picture") { g ->
            resolutionChoices(g)
            toggle(g, "Stretch to fit", "Scales the picture to fill the whole screen even if its shape differs. Off: keeps the shape, with black bars", { Tweaks.stretch(this) }) { toggleStretch(outView) }
            toggle(g, "Steady resolution", "For games that lower their resolution when the GPU is busy. The game is shown GPU frame times 8 times shorter than they really are, so it stays at its largest size. Only works if the game times itself with Vulkan GPU timestamps. The frame rate can drop in heavy scenes.", { Tweaks.drsLock(this) }) { toggleDrs(outView) }
        }
        // each upscaler's own settings are shown only while it is the one chosen (their stored values are kept either way)
        val up = Tweaks.upscaler(this)
        group(b, "Upscaling") { g ->
            action(g, "Upscaler", if (up == 0) "None. A smaller game picture gets Android's plain scaling" else Tweaks.upscalers[up].substringBefore(" (") + ". Enlarges a smaller game picture to fill the screen") { chooseUpscaler(outView) }
            if (up == 5 || up == 6) {
                egsrPresets(g)
                action(g, "EGSR tuning", "Edge strength and limits, detail sharpness, split-screen compare") { chooseEpiSr2(outView) }
            }
            if (up == 6) action(g, "CAS strength", "${Tweaks.casPercent(this)} %. Sharpens soft detail after the upscale, skips flat areas") { chooseCas(outView) }
            if (up == 2) {
                action(g, "RCAS sharpness", "${Tweaks.rcasPercent(this)} %. FSR 1's second pass; 0 % skips it") { chooseRcas(outView) }
                toggle(g, ad("FSR half precision"), "Runs the FSR upscale in 16-bit maths, which is faster on Adreno GPUs. Turn it off if the picture shows odd colours or noise. Applies the next time the game starts.",
                    { Tweaks.fsrHalf(this) }) { Tweaks.setFsrHalf(this, !Tweaks.fsrHalf(this)); outView.text = "FSR half precision ${if (Tweaks.fsrHalf(this)) "ON" else "OFF"}. Applies the next time the game starts." }
            }
            toggle(g, "TAA (experimental)", "Temporal anti-aliasing: smooths jagged and shimmering edges by building each frame from several. Works before the upscaler, with any of them. Expect some blur or ghosting, and turn it off in games with their own TAA. Applies the next time the game starts.",
                { Tweaks.taa(this) }) { Tweaks.setTaa(this, !Tweaks.taa(this)); outView.text = "TAA ${if (Tweaks.taa(this)) "ON" else "OFF"}. Applies the next time the game starts." }
            part(g, state = { Tweaks.taa(this) }) { p ->
                if (Tweaks.taa(this)) {
                    choices(p, "TAA motion quality", "Better follows movement more closely, with finer and wider-reaching motion search, but costs more GPU time. Applies the next time the game starts.",
                        listOf("Fast", "Better"), if (Tweaks.taaBetter(this)) 1 else 0) { Tweaks.setTaaBetter(this, it == 1) }
                    choices(p, "TAA sharpness", "Brings back detail that the blending softens. Applies the next time the game starts.",
                        listOf("Off", "Soft", "Medium", "Strong"), Tweaks.taaSharp(this)) { Tweaks.setTaaSharp(this, it) }
                }
            }
            if (Prefs.scope == null) command(g, "Test upscaler GPU cost", "Times every upscaler on this phone's GPU, no game needed") { benchUpscalers() }
        }
        group(b, "Display") { g ->
            choices(g, "Frame pacing", "Holds frames back to even intervals, which reduces stutter. Pick a rate the game can hold (fps)",
                Tweaks.paceFps.map { if (it == 0) "Off" else "$it" }, Tweaks.paceFps.indexOf(Tweaks.pace(this)).coerceAtLeast(0), 5) { Tweaks.setPace(this, Tweaks.paceFps[it]) }
            toggle(g, "HDR10 output (experimental)", "Games with their own HDR output are passed through as they are. Other games get a light expansion to HDR10: brighter highlights, wider colours", { Tweaks.hdr(this) }) { toggleHdr(outView) }
            part(g, state = { Tweaks.hdr(this) }) { p ->
                if (Tweaks.hdr(this)) {
                    choices(p, "HDR paper white", "How bright SDR white becomes, in nits", Tweaks.hdrWhites.map { "$it" }, Tweaks.hdrWhites.indexOf(Tweaks.hdrWhite(this))) { Tweaks.setHdrWhite(this, Tweaks.hdrWhites[it]) }
                    choices(p, "HDR highlight boost", "How far sun, lights and glows are pushed towards the screen's peak (%)", Tweaks.hdrBoosts.map { if (it == 0) "Off" else "$it" }, Tweaks.hdrBoosts.indexOf(Tweaks.hdrBoost(this))) { Tweaks.setHdrBoost(this, Tweaks.hdrBoosts[it]) }
                }
            }
        }
        advanced(b, "graphics", "Shading rate, sustained performance, pipeline cache") { g ->
            choices(g, ad("Variable-rate shading (experimental)"), "Shades smoke, glows and fog in small blocks to save GPU work. Needs driver support",
                Tweaks.vrsModes.map { it.substringBefore(" (") }, Tweaks.vrs(this)) { Tweaks.setVrs(this, it) }
            toggle(g, "Sustained performance", "Asks the phone for steady speed instead of short bursts that then throttle (if it has the mode) and gives the render thread a little more priority. Applies the next time the game starts.",
                { Tweaks.sustained(this) }) { Tweaks.setSustained(this, !Tweaks.sustained(this)) }
            toggle(g, "Pipeline cache", "Keeps the shader work the driver has done between sessions, so areas stutter less the second time. Applies the next time the game starts.",
                { Tweaks.pcache(this) }) { Tweaks.setPcache(this, !Tweaks.pcache(this)) }
        }
    }

    // The EGSR presets; none is marked after the tuning has been changed by hand.
    private fun egsrPresets(b: LinearLayout) {
        val current = Tweaks.ep2Looks.indexOfFirst { look -> look.second.indices.all { it == 4 || Tweaks.ep2(this, it) == look.second[it] } }
        choices(b, "EGSR preset" + if (current < 0) " (custom)" else "", null, Tweaks.ep2Looks.map { it.first.substringBefore(" (") }, current) { n ->
            Tweaks.setEp2Look(this, n)
            outView.text = "EGSR preset: ${Tweaks.ep2Looks[n].first}. Applies the next time the game starts."
        }
    }

    private fun addFrameGen(b: LinearLayout, withDll: Boolean) {
        mainSwitch(b, "Frame generation", if (Tweaks.fgReady(this)) "Makes frames in between the game's own, so motion looks smoother" else "Import Lossless.dll first, or pick a built-in engine",
            { Tweaks.lsfg(this) }) { toggleLsfg(outView) }
        group(b, "Engine") { g ->
            val making = Tweaks.lsfg(this) && Tweaks.fgReady(this)
            val frames = GeneratedFrames(this, making, Tweaks.fgMultiplier(this), cur.first)
            framePicture = frames
            fun words(on: Boolean) = if (on) "Filled: frames the game draws. Outlined: frames made in between" else "The frames the game draws. Turn it on to see where the made ones go"
            val caption = picture(g, frames, words(making))
            live.add { caption.text = words(Tweaks.lsfg(this) && Tweaks.fgReady(this)) }
            val engines = choices(g, "Frame generation engine", "Win-FG and ZeroFG (experimental) are built in; Lossless needs your Lossless.dll", listOf("Lossless", "Win-FG", "ZeroFG"), Tweaks.fgEngine(this)) { Tweaks.setFgEngine(this, it) }
            // which upstream release each bundled engine was taken from
            fun engineVersion() = when (Tweaks.fgEngine(this)) { 1 -> "Win-FG 0.3.0"; 2 -> "ZeroFG 1.3"; else -> "lsfg-vk 1.0, modified" }
            val version = label(engineVersion(), 12f, cSub).apply { setPadding(0, dp(8), 0, 0) }
            engines.addView(version)
            live.add { version.text = engineVersion() }
            part(g, state = { listOf(Tweaks.lsfg(this) && Tweaks.fgReady(this), Tweaks.fgEngine(this)) }) { p ->
                if (Tweaks.lsfg(this) && Tweaks.fgReady(this)) {
                    if (Tweaks.fgEngine(this) == 2) zeroFgSettings(p)
                    else if (Tweaks.fgEngine(this) == 1)
                        action(p, "Win-FG settings", Tweaks.fgDescribe(this).removePrefix("Win-FG, ")) { chooseWinFg(outView) }
                    else
                        action(p, "Lossless Scaling settings", Tweaks.fgDescribe(this).removePrefix("Lossless Scaling, ")) { chooseLsfg(outView) }
                    toggle(p, "Even frame pacing", "Shows the frames evenly spaced, from a thread of their own. Turn off if a game freezes or crashes with frame generation",
                        { Tweaks.fgPace(this) }) { Tweaks.setFgPace(this, !Tweaks.fgPace(this)) }
                }
            }
            if (withDll && Tweaks.fgEngine(this) == 0) {
                action(g, "Import Lossless.dll", if (Lsfg.installed(this)) "Imported" else "Not imported") { importLossless(outView) }
                command(g, "Check Lossless.dll", "Tests that the shaders can be used on this phone") { checkLossless(outView) }
            }
        }
    }

    private fun zeroFgSettings(p: LinearLayout) {
        choices(p, "Multiplier", "Frames shown for each game frame. 3x and 4x need a fast phone and a high refresh screen, and may look uneven",
            listOf("2x", "3x", "4x"), Tweaks.zfgMult(this) - 2) { Tweaks.setZfgMult(this, it + 2) }
        choices(p, "Game frame rate cap", "Holds the game to this rate, which leaves the GPU time for the made frames",
            Tweaks.zfgCaps.map { if (it == 0) "Off" else "$it" }, Tweaks.zfgCaps.indexOf(Tweaks.zfgCap(this))) { Tweaks.setZfgCap(this, Tweaks.zfgCaps[it]) }
        choices(p, "Shaders", "Try Compatibility if ZeroFG crashes the game or the picture breaks",
            listOf("Automatic", "Compatibility"), if (Tweaks.zfgCompat(this)) 1 else 0) { Tweaks.setZfgCompat(this, it == 1) }
    }

    // ----- EpiShaders: a switch for each effect, its own settings appear underneath while it is on -----

    private fun addEpi(b: LinearLayout) {
        mainSwitch(b, "EpiShaders", "Off turns every effect off without forgetting your choices",
            { Epi.master(this) }) { Epi.setMaster(this, !Epi.master(this)) }
        part(b, grouped = false, state = { Epi.master(this) }) { p ->
            group(p, null) { m ->
                if (Epi.master(this)) toggle(m, "Run before the upscaler", "On: effects work at the game's own size, then the upscaler enlarges the result. Much cheaper, slightly softer. Off: effects work at screen size, sharper but dearer. Only matters when the game renders below the screen size.",
                    { Epi.beforeUpscale(this) }) { Epi.setBeforeUpscale(this, !Epi.beforeUpscale(this)) }
            }
            if (Epi.master(this)) {
                p.addView(label("Each effect costs some speed. Applies the next time the game starts. If the screen goes black, turn the effect off.",
                    12f, cSub).apply { setPadding(dp(8), dp(8), dp(8), 0) })
                for (eg in Epi.groups) group(p, eg.title) { g ->
                    for (e in eg.effects) effectRow(g, e)
                }
            }
        }
        group(b, "Depth capture (experimental)") { g ->
            toggle(g, "Depth capture (experimental)", "The game already works out how far away each pixel is (its depth buffer). This keeps the main scene's copy each frame and gives it to the depth effects, which turn it on by themselves. Costs memory bandwidth; does not work if the game's depth is multisampled (MSAA). Experimental.", { Tweaks.depthCap(this) }) { toggleDepthCap(outView) }
            part(g, state = { Tweaks.depthCap(this) }) { p ->
                if (Tweaks.depthCap(this)) toggle(p, "Depth capture: half size", "Copies depth at half width and height, a quarter of the data. Edges in SSAO and GI get slightly softer. Try it if frame times suffer", { Tweaks.depthHalf(this) }) { toggleDepthHalf(outView) }
            }
        }
    }

    // An effect's switch with its settings under it. Switching puts them in or takes them out right there, without
    // rebuilding the page, so it works while the page is being scrolled.
    private fun effectRow(g: LinearLayout, e: Epi.Effect) {
        var row: android.view.View? = null
        var panel: android.view.View? = null
        fun add(): android.view.View {
            addEpiParams(g, e)
            val p = g.getChildAt(g.childCount - 1)
            g.removeView(p)
            g.addView(p, g.indexOfChild(row) + 1)
            return p
        }
        toggle(g, e.name, e.info, { Epi.on(this, e.id) }) {
            Epi.setOn(this, e.id, !Epi.on(this, e.id))
            panel?.let { g.removeView(it) }
            panel = null
            if (Epi.on(this, e.id)) {
                val p = add()
                panel = p
                val lp = p.layoutParams as LinearLayout.LayoutParams
                p.measure(android.view.View.MeasureSpec.makeMeasureSpec(maxOf(0, g.width - lp.leftMargin - lp.rightMargin), android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED))
                open(p, p.measuredHeight)
            }
            roundGroup(g)
        }
        row = g.getChildAt(g.childCount - 1)
        if (Epi.on(this, e.id)) panel = add()
    }

    // a view grows from nothing to its height
    private fun open(row: android.view.View, full: Int) {
        val lp = row.layoutParams
        if (full <= 0 || lp == null) return
        val own = lp.height
        lp.height = 0; row.alpha = 0f
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            interpolator = android.view.animation.DecelerateInterpolator(1.6f)
            addUpdateListener {
                val f = it.animatedValue as Float
                lp.height = if (f < 1f) (full * f).toInt() else own
                row.alpha = f
                row.requestLayout()
            }
            start()
        }
    }

    private fun addEpiParams(b: LinearLayout, e: Epi.Effect) {
        val ps = Epi.params(this, e.id)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = roundBg(cBar, 12); setPadding(dp(14), dp(8), dp(14), dp(10))
        }
        b.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8); leftMargin = dp(10) })
        if (ps == null) {
            box.addView(label("This effect's settings couldn't be read. It may still run with its defaults.", 12f, cSub))
            return
        }
        if (ps.isEmpty()) box.addView(label("No settings.", 12f, cSub))
        var lastCat = ""
        for (p in ps) {
            if (p.cat.isNotEmpty() && p.cat != lastCat) {
                lastCat = p.cat
                box.addView(label(p.cat, 12f, cAccent, true).apply { setPadding(0, dp(10), 0, dp(2)) })
            }
            val cur = Epi.value(this, e.id, p.name) ?: p.def
            val isInt = p.type == "int" || p.type == "uint"
            if (p.items.isNotEmpty() && p.rows == 1) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isClickable = true; setPadding(0, dp(8), 0, dp(8)) }
                val idx = cur[0].toInt().coerceIn(0, p.items.size - 1)
                row.addView(label(p.label, 14f, cText))
                row.addView(label(p.items[idx] + "  ›", 12f, cSub))
                row.setOnClickListener {
                    MaterialAlertDialogBuilder(this).setTitle(p.label)
                        .setSingleChoiceItems(p.items.toTypedArray(), idx) { d, which ->
                            Epi.setValue(this, e.id, p.name, doubleArrayOf(which.toDouble())); d.dismiss(); refreshPage()
                        }.show()
                }
                box.addView(row)
            } else if (p.type == "bool" || p.ui == "checkbox") {
                val sw = com.google.android.material.materialswitch.MaterialSwitch(this).apply { text = p.label; setTextColor(cText); isChecked = cur[0] != 0.0; setPadding(0, dp(8), 0, dp(8)) }
                sw.setOnCheckedChangeListener { _, on -> quietly { Epi.setValue(this, e.id, p.name, doubleArrayOf(if (on) 1.0 else 0.0)) } }
                box.addView(sw)
            } else {
                val comps = p.rows.coerceIn(1, 4)
                val names = if (p.ui == "color") listOf("red", "green", "blue", "alpha") else listOf("x", "y", "z", "w")
                for (ci in 0 until comps) {
                    val mn = p.min ?: 0.0
                    val mx = p.max ?: (if (p.ui == "color") 1.0 else maxOf(1.0, (p.def.getOrElse(ci) { 1.0 }) * 3.0))
                    val st = p.step?.takeIf { it > 0.0 } ?: if (isInt) 1.0 else (mx - mn) / 200.0
                    val n = Math.round((mx - mn) / st).toInt().coerceIn(1, 2000)
                    val v0 = cur.getOrElse(ci) { cur.lastOrNull() ?: 0.0 }
                    fun fmt(v: Double) = if (isInt) v.toLong().toString() else "%.3g".format(java.util.Locale.US, v)
                    val title = p.label + (if (comps > 1) " (${names[ci]})" else "")
                    val head = label("$title: ${fmt(v0)}", 13f, cText).apply { setPadding(0, dp(8), 0, 0) }
                    val bar = M3Seek(this, n, Math.round((v0 - mn) / st).toInt().coerceIn(0, n)) { }
                    fun valueAt(pr: Int) = (mn + pr * st).coerceIn(mn, mx)
                    bar.addOnChangeListener { _, v, _ -> head.text = "$title: ${fmt(valueAt(v.toInt()))}" }
                    bar.onStop = { pr ->
                        val a = (Epi.value(this@MainActivity, e.id, p.name) ?: p.def).copyOf(maxOf(comps, p.def.size))
                        a[ci] = valueAt(pr)
                        quietly { Epi.setValue(this@MainActivity, e.id, p.name, a) }
                    }
                    box.addView(head)
                    box.addView(bar)
                }
            }
            if (p.tip.isNotEmpty() && p.tip.length <= 110) box.addView(label(p.tip, 11f, cSub))
        }
        if (e.id == "LUT") {
            val has = Epi.lutFile(this) != null
            box.addView(label(if (has) "Your LUT picture: ${Epi.lutTile(this)} tiles of ${Epi.lutTile(this)}x${Epi.lutTile(this)}" else "Using the bundled LUT picture", 13f, cText).apply { setPadding(0, dp(12), 0, 0) })
            val imp = label("Import LUT (strip, Hald or .cube)", 13f, cAccent).apply { setPadding(0, dp(6), 0, dp(2)); isClickable = true }
            imp.setOnClickListener {
                outView.text = "Pick a LUT: a strip picture (256x16, 1024x32 or 4096x64), a Hald CLUT picture, or a 3D .cube file."
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, lutRequest)
            }
            box.addView(imp)
            if (has) {
                val rm = label("Go back to the bundled LUT", 13f, cAccent).apply { setPadding(0, dp(6), 0, dp(2)); isClickable = true }
                rm.setOnClickListener { Epi.clearLut(this); outView.text = "Using the bundled LUT picture."; refreshPage() }
                box.addView(rm)
            }
        }
        val reset = label("Reset this effect's settings", 13f, cAccent).apply { setPadding(0, dp(12), 0, dp(2)); isClickable = true }
        reset.setOnClickListener { Epi.resetEffect(this, e.id); refreshPage() }
        box.addView(reset)
    }

    // ----- virtual gamepad (an Xbox 360 controller on the screen) -----

    private fun addPad(b: LinearLayout) {
        mainSwitch(b, "On-screen Xbox 360 controller", "The game sees a controller plugged in; the buttons are drawn over the game",
            { Pad.on(this) }) { Pad.setOn(this, !Pad.on(this)); outView.text = "Virtual gamepad ${if (Pad.on(this)) "ON" else "OFF"}. Applies the next time the game starts." }
        part(b, grouped = false, state = { Pad.on(this) }) { p ->
            group(p, "Virtual gamepad") { g ->
                if (!Pad.on(this)) return@group
                action(g, "Edit layout", "Move, resize and hide the controls") {
                    startActivity(Intent(this, PadEditorActivity::class.java).putExtra("pkg", Prefs.scope))
                }
                action(g, "Transparency", "${Pad.opacity(this)} % visible") { choosePadOpacity() }
                choices(g, "Stick update rate", "Most updates per second sent to the game; All sends every touch sample",
                    Pad.stickRates.map { if (it == 0) "All" else "$it" }, Pad.stickRates.indexOf(Pad.stickHz(this))) { Pad.setStickHz(this, Pad.stickRates[it]) }
                toggle(g, "Vibrate on press", "A tiny tick when a button is pressed", { Pad.haptics(this) }) { Pad.setHaptics(this, !Pad.haptics(this)) }
                command(g, "Reset layout", "Back to the standard Xbox layout") { Pad.resetLayout(this); outView.text = "Layout reset."; refreshPage() }
            }
        }
    }

    private fun choosePadOpacity() {
        val bar = M3Seek(this, 85, Pad.opacity(this@MainActivity) - 15) { }
        val label = TextView(this).apply { setPadding(dp(20), dp(16), dp(20), 0) }
        fun show(p: Int) { label.text = "${p + 15} % visible" }
        show(bar.progress)
        bar.addOnChangeListener { _, v, _ -> show(v.toInt()) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(label); addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(16), dp(8), dp(16), dp(8)) }) }
        MaterialAlertDialogBuilder(this).setTitle("Controller transparency").setView(box)
            .setPositiveButton("Save") { _, _ -> Pad.setOpacity(this, bar.progress + 15); refreshPage() }
            .setNegativeButton("Cancel", null).show()
    }

    // The recorder's controls are a notification: if Android blocks this app's notifications, open the page that allows them.
    private fun needNotifications() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 26 || getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()) return
            outView.text = "Allow notifications for this app, or the recorder's Start and Stop can't be shown."
            startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
        } catch (t: Throwable) { }
    }

    // Screen recorder: the Start/Stop controls are in a notification while the game runs.
    private fun addOverlay(b: LinearLayout) {
        mainSwitch(b, "Performance overlay", "FusionHUD: FPS with a frame-time graph and 1% / 0.01% lows, GPU and CPU load and temperature, memory, battery and power. Tap to change its size, drag to move, long-press to lock.",
            { PerfOverlay.enabled(this) }) { PerfOverlay.setEnabled(this, !PerfOverlay.enabled(this)); outView.text = "Performance overlay ${if (PerfOverlay.enabled(this)) "ON" else "OFF"}. Applies the next time the game starts." }
        part(b, grouped = false, state = { PerfOverlay.enabled(this) }) { p ->
            group(p, null) { g ->
                if (PerfOverlay.enabled(this)) choices(g, "Overlay size", "In the game, tap the card to change size, drag to move, long-press to lock",
                    PerfOverlay.sizes.map { it.second }, PerfOverlay.sizes.indexOfFirst { it.first == PerfOverlay.size(this) }.coerceAtLeast(0), 3) { PerfOverlay.setSize(this, PerfOverlay.sizes[it].first) }
            }
        }
        mainSwitch(b, "Screen recorder (experimental)", "Puts Start and Stop in a notification while the game runs and records the game's picture (and its sound, if you turn that on below), with the upscaler and effects as you see them. Applies the next time the game starts.",
                { Recorder.enabled(this) }) {
                Recorder.setEnabled(this, !Recorder.enabled(this)); outView.text = "Screen recorder ${if (Recorder.enabled(this)) "ON" else "OFF"}. Applies the next time the game starts."
                if (Recorder.enabled(this)) needNotifications()
            }
        part(b, grouped = false, state = { Recorder.enabled(this) }) { p ->
            group(p, null) { g ->
                if (!Recorder.enabled(this)) return@group
                if (RecAudio.supported()) toggle(g, "Record game sound", "Adds the game's sound to the video. The first time you press Start, Android asks to allow capturing sound; a microphone permission is needed for that, but the microphone itself is not recorded.",
                    { RecAudio.enabled(this) }) { RecAudio.setEnabled(this, !RecAudio.enabled(this)); outView.text = "Game sound ${if (RecAudio.enabled(this)) "ON" else "OFF"} for recordings." }
                choices(g, "Video size", "The video's short side; never larger than the game's picture", listOf("Game", "1080p", "720p", "480p"), Recorder.res(this)) { Recorder.setRes(this, it) }
                choices(g, "Frame rate", "Frames the game shows faster than this are not recorded", Recorder.fpsNames, Recorder.fps(this)) { Recorder.setFps(this, it) }
                choices(g, "Quality", null, listOf("Small file", "Balanced", "High"), Recorder.quality(this)) { Recorder.setQuality(this, it) }
                choices(g, "Video format", "HEVC files are about half the size of H.264. AV1 only if the phone has it", listOf("Auto", "HEVC", "H.264", "AV1"), Recorder.codec(this)) { Recorder.setCodec(this, it) }
            }
            if (Recorder.enabled(this)) p.addView(label("Videos are saved in Epinephro/Screenrecords on the phone's storage. The phone's hardware encoder does the work, so the game's CPU time is untouched; the sound is copied into the file without re-encoding; a recording that is cut off by a crash is not saved.", 12f, cSub).apply { setPadding(dp(8), dp(8), dp(8), 0) })
        }
        group(b, "Credits") { g ->
            action(g, "FusionHUD by The412Banner", "The performance overlay. GPL-3.0 with an additional attribution term. github.com/The412Banner/FusionHUD") {
                try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/The412Banner/FusionHUD"))) } catch (_: Throwable) { }
            }
        }
    }

    private fun addDriver(b: LinearLayout) {
        group(b, "Driver") { g ->
            val drv = try { Drivers.list(this).firstOrNull { it.id == Drivers.currentId(this) }?.label } catch (t: Throwable) { null }
            action(g, "Vulkan driver", drv ?: "System driver") { chooseDriver(outView) }
            choices(g, ad("Turnip render mode"), "GMEM draws the screen in tiles, Sysmem straight into memory. Auto lets the driver decide",
                listOf("Auto", "GMEM", "Sysmem"), Tweaks.tuMode(this)) { Tweaks.setTuMode(this, it) }
            toggle(g, "OpenGL ES via ANGLE", "For games that use OpenGL ES instead of Vulkan: translates it to Vulkan so it runs on the custom driver and the layer. Experimental. The first start afterwards rewrites the game's libraries.",
                { Tweaks.angle(this) }) { Tweaks.setAngle(this, !Tweaks.angle(this)) }
        }
        val download = com.google.android.material.button.MaterialButton(android.view.ContextThemeWrapper(this, R.style.ThemeOverlay_Epi_WideButton)).apply {
            text = "Download drivers"; isAllCaps = false; textSize = 16f
            backgroundTintList = android.content.res.ColorStateList.valueOf(cur.first)
            setTextColor(if (android.graphics.Color.luminance(cur.first) > 0.35f) 0xFF15131A.toInt() else android.graphics.Color.WHITE)
            setOnClickListener { chooseDriverRepo() }
        }
        b.addView(download, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        group(b, "If a game misbehaves") { g ->
            toggle(g, "Game's own storage folders", "Gives the game its own files, cache, databases and preferences like a real install, instead of sharing this app's. Saves a game kept in the shared folders before are not seen with this on; turn it off to get them back.",
                { Tweaks.gpaths(this) }) { Tweaks.setGpaths(this, !Tweaks.gpaths(this)); outView.text = "Game storage folders ${if (Tweaks.gpaths(this)) "ON" else "OFF"}. Applies the next time the game starts." }
            toggle(g, "Google service stubs + startup providers", "Tells the game Google Play Services and the Play Store are not installed, and starts the game's own startup libraries (Firebase, ads, analytics) the way Android would. Turn off if a game works worse with it.",
                { Tweaks.stubs(this) }) { Tweaks.setStubs(this, !Tweaks.stubs(this)); outView.text = "Google service stubs ${if (Tweaks.stubs(this)) "ON" else "OFF"}. Applies the next time the game starts." }
            action(g, "Display over other apps", if (DrawOver.allowed(this)) "Allowed: games can float windows above other apps" else "Not allowed: tap to allow (some games need it)") { try { startActivity(DrawOver.settings(this)) } catch (_: Throwable) { } }
        }
        group(b, "Spoofing") { g ->
            action(g, ad("GPU spoof"), GpuSpoof.presets[GpuSpoof.index(this)].label + ". The game is told it has this GPU; the real one still draws") { chooseGpu(outView) }
            action(g, "CPU spoof", GpuSpoof.cpus[GpuSpoof.cpuIndex(this)].label + ". The game reads this chip's name; speed is unchanged") { chooseCpu(outView) }
            action(g, "Device spoof", GpuSpoof.devices[GpuSpoof.deviceIndex(this)].label + ". The game sees this phone model; also sets the matching GPU and CPU") { chooseDevice(outView) }
        }
        advanced(b, "driver", "Environment variables, GPU trace") { g ->
            action(g, if (Drivers.isMali()) "Driver environment variables (PANVK_* for PanVK; TU_* is Adreno)" else "Turnip environment variables", Tweaks.tuExtra(this).lines().count { it.contains('=') }.let { if (it == 0) "None" else "$it set" }) { editTurnipEnv(outView) }
            toggle(g, ad("GPU command trace (experimental)"), "Records what the GPU driver asks the kernel to do, to compare Turnip with the Qualcomm driver. Needs Diagnostics set above Light", { Tweaks.kgslTrace(this) }) { toggleKgslTrace(outView) }
        }
        group(b, "Cache") { addCaches(it) }
    }

    // Cache manager: what the saved pipeline caches take, and a way to delete them.
    private fun addCaches(b: LinearLayout) {
        val scope = Prefs.scope
        if (scope != null) {
            val n = Caches.gameSize(this, scope)
            command(b, "Pipeline cache of this game", if (n > 0) Caches.fmt(n) + ". Tap to delete." else "Nothing saved yet") {
                if (n > 0) Caches.clear(this, scope).also { outView.text = "Pipeline cache deleted."; refreshPage() }
            }
        } else {
            val games = Caches.games(this)
            info(b, "Pipeline caches", Caches.fmt(Caches.totalSize(this)) + " in total" + if (games.isEmpty()) " (nothing saved yet)" else "")
            for (g in games) {
                action(b, GameMeta.name(this, g), Caches.fmt(Caches.gameSize(this, g)) + ". Tap to delete.") {
                    MaterialAlertDialogBuilder(this).setTitle("Delete this cache?").setMessage("${GameMeta.name(this, g)} will build its shaders again the next time you play. Nothing else is lost.")
                        .setPositiveButton("Delete") { _, _ -> Caches.clear(this, g); outView.text = "Pipeline cache deleted."; refreshPage() }
                        .setNegativeButton("Cancel", null).show()
                }
            }
            if (games.isNotEmpty()) action(b, "Delete all pipeline caches", null) {
                MaterialAlertDialogBuilder(this).setTitle("Delete all pipeline caches?").setMessage("Games will build their shaders again the next time you play. Nothing else is lost.")
                    .setPositiveButton("Delete") { _, _ -> Caches.clear(this, null); outView.text = "Pipeline caches deleted."; refreshPage() }
                    .setNegativeButton("Cancel", null).show()
            }
            command(b, "Temporary files", Caches.fmt(Caches.tempSize(this)) + ". Tap to delete.") {
                Caches.clearTemp(this); outView.text = "Temporary files deleted."; refreshPage()
            }
            val left = Caches.leftoverSize(this)
            command(b, "Leftovers of removed games", if (left > 0) Caches.fmt(left) + " left behind by removed or interrupted imports. Tap to delete." else "Nothing left behind") {
                if (left > 0) Thread { Caches.clearLeftovers(this); runOnUiThread { outView.text = "Leftovers deleted."; refreshPage() } }.start()
            }
            command(b, "Where the space goes", "Shows the biggest items in the app's storage") {
                Thread { val t = Caches.breakdown(this); runOnUiThread { outView.text = t.ifEmpty { "Nothing big." } } }.start()
            }
        }
    }

    // ----- pages -----

    private fun gamesPage(box: LinearLayout) {
        val games = GameMeta.games(this)
        val wDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val cols = maxOf(2, (wDp / 120f).toInt())
        val grid = android.widget.GridLayout(this).apply { columnCount = cols }
        fun lp() = android.widget.GridLayout.LayoutParams(
            android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED),
            android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)).apply {
            width = 0; setMargins(dp(6), dp(6), dp(6), dp(10)); setGravity(android.view.Gravity.FILL_HORIZONTAL)
        }
        for (pkg in games) {
            val tile = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL; isClickable = true }
            val img = android.widget.ImageView(this).apply {
                setImageBitmap(GameMeta.icon(this@MainActivity, pkg))
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: android.view.View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(28).toFloat()) }
                }
                clipToOutline = true
            }
            tile.addView(img, LinearLayout.LayoutParams(dp(84), dp(84)))
            tile.addView(label(GameMeta.name(this, pkg), 13f, cText).apply {
                gravity = android.view.Gravity.CENTER; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(6), 0, 0)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            tile.setOnClickListener { playGame(pkg) }
            tile.setOnLongClickListener {
                try { tile.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) } catch (t: Throwable) { }
                showPage("game:$pkg"); true
            }
            Expressive.squish(tile)
            grid.addView(tile, lp())
        }
        if (games.isEmpty()) {
            box.addView(label("No games yet. Tap + and Add game to import one (its APK files and OBB).", 14f, cSub).apply { setPadding(dp(4), dp(8), dp(4), dp(8)) })
        } else {
            box.addView(label("Tap a game to play. Press and hold for its settings.", 12f, cSub).apply { setPadding(dp(4), 0, dp(4), dp(8)) })
        }
        box.addView(grid, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    // A game's page is a short list of categories ("game:<pkg>"), each opening its own page ("sec:<category>:<pkg>").
    // The defaults pages in the side menu show the same categories.
    private class Category(val id: String, val title: String, val icon: Int)
    private val categories = listOf(
        Category("graphics", "Graphics", R.drawable.ic_cat_graphics),
        Category("epi", "Effects", R.drawable.ic_cat_effects),
        Category("framegen", "Frame generation", R.drawable.ic_cat_framegen),
        Category("pad", "Controls", R.drawable.ic_cat_pad),
        Category("overlay", "Overlay and recording", R.drawable.ic_cat_overlay),
        Category("driver", "Driver and compatibility", R.drawable.ic_cat_driver),
        Category("diagnostics", "Diagnostics", R.drawable.ic_cat_diagnostics),
        Category("manage", "Manage game", R.drawable.ic_cat_manage))

    // what a category is currently set to, shown under its name
    private fun summary(id: String): String = when (id) {
        "graphics" -> {
            val rw = Tweaks.resW(this); val rh = Tweaks.resH(this); val up = Tweaks.upscaler(this)
            (if (rw > 0 && rh > 0) "$rw x $rh" else "Native") + " · " + (if (up == 0) "No upscaler" else Tweaks.upscalers[up].substringBefore(" ("))
        }
        "epi" -> {
            val n = if (Epi.master(this)) Epi.enabledCount(this) else 0
            (if (n == 0) "No effects" else if (n == 1) "1 effect on" else "$n effects on") + (if (Tweaks.depthCap(this)) " · Depth capture" else "")
        }
        "framegen" -> if (Tweaks.lsfg(this) && Tweaks.fgReady(this)) "On · " + Tweaks.fgName(this) else "Off"
        "pad" -> if (Pad.on(this)) "On-screen controller on" else "On-screen controller off"
        "overlay" -> "Overlay " + (if (PerfOverlay.enabled(this)) "on" else "off") + " · Recorder " + (if (Recorder.enabled(this)) "on" else "off")
        "driver" -> (try { Drivers.list(this).firstOrNull { it.id == Drivers.currentId(this) }?.label } catch (t: Throwable) { null }) ?: "System driver"
        "diagnostics" -> Tweaks.logLevels[Tweaks.logLevel(this)] + " logging"
        else -> "Name, files, shortcut, reset, remove"
    }

    private fun categoryRow(b: LinearLayout, c: Category, pkg: String) {
        val pair = Theme.pairFor(c.title)
        val row = card(b) { showPage("sec:${c.id}:$pkg") }
        row.addView(android.widget.ImageView(this).apply {
            setImageResource(c.icon); setColorFilter(Theme.accentText(pair)); setPadding(dp(12), dp(12), dp(12), dp(12))
            background = Expressive.shape(c.id, Theme.mix(cCard, pair.first, 0.3f))
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(16) })
        row.addView(texts(c.title, summary(c.id)), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(android.widget.ImageView(this).apply { setImageResource(R.drawable.ic_chevron); setColorFilter(cSub) }, LinearLayout.LayoutParams(dp(24), dp(24)))
    }

    private fun gameSettingsPage(box: LinearLayout, pkg: String) {
        group(box, null) { g ->
            val head = card(g, null)
            head.orientation = LinearLayout.VERTICAL
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
            top.addView(android.widget.ImageView(this).apply {
                setImageBitmap(GameMeta.icon(this@MainActivity, pkg))
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: android.view.View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(16).toFloat()) }
                }
                clipToOutline = true
            }, LinearLayout.LayoutParams(dp(64), dp(64)).apply { rightMargin = dp(16) })
            top.addView(texts(GameMeta.name(this, pkg), Engines.read(File(filesDir, "guests/$pkg"))?.let { Engines.hint(it) } ?: pkg), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            head.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val play = com.google.android.material.button.MaterialButton(android.view.ContextThemeWrapper(this, R.style.ThemeOverlay_Epi_WideButton)).apply {
                text = "Play"; isAllCaps = false; setIconResource(R.drawable.ic_play)
                iconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START
                setOnClickListener { playGame(pkg) }
            }
            head.addView(play, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        }
        box.addView(label("Settings here are for this game only. Anything you never change follows the defaults from the menu.", 12f, cSub).apply { setPadding(dp(8), dp(4), dp(8), dp(12)) })
        group(box, null) { g -> for (c in categories) categoryRow(g, c, pkg) }
    }

    private fun addSection(box: LinearLayout, id: String, pkg: String?) {
        when (id) {
            "graphics" -> addGraphics(box)
            "epi" -> addEpi(box)
            "framegen" -> addFrameGen(box, pkg == null)
            "pad" -> addPad(box)
            "overlay" -> addOverlay(box)
            "driver" -> addDriver(box)
            "diagnostics" -> addDiagnostics(box, pkg)
            "manage" -> if (pkg != null) addManage(box, pkg)
        }
    }

    private fun addDiagnostics(box: LinearLayout, pkg: String?) {
        group(box, "Logging") { g ->
            choices(g, "Level", "Light writes no log of its own, only errors, and costs the least. Normal keeps a guest log with errors and what each feature did. Detailed adds deep tracing, for when a bug report asks for it. Applies the next time the game starts.",
                Tweaks.logLevels, Tweaks.logLevel(this)) { Tweaks.setLogLevel(this, it) }
            if (pkg != null) command(g, "Guest log", "Copies this game's last log: send it when something is wrong") { GuestLog.copy(this, outView, pkg) }
        }
    }

    private fun addManage(box: LinearLayout, pkg: String) {
        group(box, "Game") { g ->
            action(g, "Name", GameMeta.name(this, pkg)) { renameGame(pkg) }
            action(g, "Icon", if (GameMeta.hasCustomIcon(this, pkg)) "Custom picture" else "The game's own") { chooseIcon(pkg) }
            info(g, "Package", pkg)
        }
        group(box, "Files") { g ->
            action(g, "Files", "Browse this game's data and OBB") { startActivity(Intent(this, FileManagerActivity::class.java).putExtra("pkg", pkg)) }
            action(g, "Override files", if (Overrides.enabled(this, pkg)) "On, ${Overrides.list(this, pkg).size} file(s)" else "Off. Replace files in this game's folder with your own") { showPage("override:$pkg") }
        }
        group(box, "Starting") { g ->
            command(g, "Add shortcut to the home screen", "Starts this game directly") { pinShortcut(pkg) }
        }
        group(box, "Reset and remove") { g ->
            action(g, "Reset this game's settings", "Go back to the defaults") {
                MaterialAlertDialogBuilder(this).setTitle("Reset settings?").setMessage("${GameMeta.name(this, pkg)} will follow the default settings again.")
                    .setPositiveButton("Reset") { _, _ ->
                        Prefs.gameOnly(this, pkg).edit().clear().commit()
                        outView.text = "Settings reset. Applies the next time the game starts."
                        refreshPage()
                    }.setNegativeButton("Cancel", null).show()
            }
            action(g, "Remove game", "Deletes the game and all its data from the app: files, OBB, saves, settings and shader cache", danger = true) { removeGame(pkg) }
        }
    }

    // the game a page belongs to (its settings are the ones read and written there)
    private fun pageGame(p: String): String? = when {
        p.startsWith("game:") -> p.removePrefix("game:")
        p.startsWith("sec:") -> p.split(':', limit = 3)[2]
        else -> null
    }

    // The override page: the switch with the Import button beside it, then the imported files.
    private fun overridePage(box: LinearLayout, pkg: String) {
        header(box, "Override files")
        val c = card(box, null)
        val sw = com.google.android.material.materialswitch.MaterialSwitch(this)
        sw.isChecked = Overrides.enabled(this, pkg)
        sw.setOnCheckedChangeListener { _, on ->
            holdRefresh(); Overrides.setEnabled(this, pkg, on)
            if (on) {
                outView.text = "Override files ON. Each time the game starts, files in its folder with the same name as an imported file are replaced first. The originals are kept aside."
            } else if (guestRunning()) {
                outView.text = "Override files OFF. The originals are put back the next time the game starts (it is running now)."
            } else {
                outView.text = "Override files OFF. Putting the originals back..."
                Thread {
                    val n = Overrides.restore(this, pkg)
                    runOnUiThread { outView.text = if (n > 0) "Override files OFF. $n original file(s) are back in the game." else "Override files OFF. The game's own files are used."; refreshPage() }
                }.start()
            }
        }
        c.addView(texts("Override files", "Replace same-named files in the game's folder before it starts"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val imp = com.google.android.material.button.MaterialButton(this).apply {
            text = "Import"; isAllCaps = false
            setOnClickListener {
                iconPkg = pkg
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }, overrideRequest)
            }
        }
        c.addView(imp, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) })
        c.addView(sw)
        val files = Overrides.list(this, pkg)
        header(box, "Imported files")
        if (files.isEmpty()) box.addView(label("Nothing imported yet. Tap Import and pick one or more files. A file replaces the file with the same name wherever it is in the game's folders (the game's files, OBB and data). Names that aren't found are noted in the Guest log.", 12f, cSub).apply { setPadding(dp(4), 0, dp(4), dp(8)) })
        for (f in files) {
            val r = card(box, null)
            r.addView(texts(f.name, Caches.fmt(f.length())), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val rm = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Remove"; isAllCaps = false
                setOnClickListener {
                    if (guestRunning()) { outView.text = "The game is running. Close it first, then remove ${f.name}."; return@setOnClickListener }
                    Thread {
                        val n = Overrides.remove(this@MainActivity, pkg, f.name)
                        runOnUiThread { outView.text = "Removed ${f.name} from the list." + if (n > 0) " $n original file(s) are back in the game." else ""; refreshPage() }
                    }.start()
                }
            }
            r.addView(rm)
        }
        val kept = Overrides.savedCount(this, pkg)
        box.addView(label("Originals are never deleted: a file is moved aside before it is replaced, and moved back when the switch is turned off or its replacement is removed from this list." + if (kept > 0) " $kept original(s) are set aside right now." else "", 12f, cSub).apply { setPadding(dp(4), dp(8), dp(4), 0) })
    }

    // asks first (with the space it frees), then deletes in the background and goes back to the games list
    private fun removeGame(pkg: String) {
        val name = GameMeta.name(this, pkg)
        if (guestRunning()) { outView.text = "$name is running. Close the game first, then remove it."; return }
        Thread {
            val bytes = GameMeta.size(this, pkg)
            runOnUiThread {
                MaterialAlertDialogBuilder(this).setTitle("Remove $name?")
                    .setMessage("This deletes $name from the app together with everything it stored here: its files and OBB, its saves and data, its settings, its shader cache and its home screen shortcut. About ${Caches.fmt(bytes)} will be freed. This can't be undone.")
                    .setPositiveButton("Remove") { _, _ -> doRemoveGame(pkg, name) }
                    .setNegativeButton("Cancel", null).show()
            }
        }.start()
    }

    private fun doRemoveGame(pkg: String, name: String) {
        showPage("games")       // leave the game's page first, so its settings file is not written again
        outView.text = "Removing $name..."
        Thread {
            val freed = try { GameMeta.remove(this, pkg) } catch (t: Throwable) { -1L }
            runOnUiThread {
                outView.text = if (freed >= 0) "Removed $name. Freed ${Caches.fmt(freed)}." else "Couldn't remove $name completely. Try again, or delete its folder in the File manager."
                refreshPage()
            }
        }.start()
    }

    // true while the game process is on screen; a cached one left over from an earlier game is harmless to delete under
    private fun guestRunning(): Boolean = try {
        val am = getSystemService(android.app.ActivityManager::class.java)
        am?.runningAppProcesses?.any { it.processName == "$packageName:guest" && it.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE } == true
    } catch (t: Throwable) { false }

    // The licence texts of everything that travels inside the APK (assets/licenses, one file each, "Name - Licence").
    // where each part comes from, by the start of its licence file's name (the effects bundle has many sources: no one link)
    private val projects = mapOf(
        "Epinephro" to "Freecranegami/Epinephro",
        "AMD FidelityFX CAS" to "GPUOpen-Effects/FidelityFX-CAS",
        "AMD FidelityFX FSR 1" to "GPUOpen-Effects/FidelityFX-FSR",
        "ANGLE" to "google/angle",
        "FusionHUD by The412Banner" to "The412Banner/FusionHUD",
        "MWSR by Bruno Martin" to "linckosz/moonlight-web",
        "Material Components, AndroidX, Kotlin" to "material-components/material-components-android",
        "ReShade FX compiler" to "crosire/reshade",
        "Rendu (FXAA)" to "kosua20/Rendu",
        "SMAA" to "iryoku/smaa",
        "SPIRV-Headers" to "KhronosGroup/SPIRV-Headers",
        "Snapdragon Game Super Resolution" to "SnapdragonGameStudios/snapdragon-gsr",
        "Win-FG" to "The412Banner/win-fg",
        "ZeroFG" to "ZeroFGLabs/ZeroFG",
        "dxbc (DXVK)" to "doitsujin/dxvk",
        "libadrenotools" to "bylaws/libadrenotools",
        "liblinkernsbypass" to "bylaws/liblinkernsbypass",
        "lsfg-vk" to "PancakeTAS/lsfg-vk",
        "pe-parse" to "trailofbits/pe-parse",
        "stb_image" to "nothings/stb",
        "volk" to "zeux/volk",
    )

    private fun openLink(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
        catch (_: Throwable) { outView.text = "No browser found. The address is $url" }
    }

    private fun licencesPage(box: LinearLayout) {
        box.addView(label("Created by Freecranegami · Licensed under GPL-3.0", 16f, cText, true).apply { setPadding(dp(8), dp(4), dp(8), dp(4)) })
        box.addView(label("Epinephro is built on other people's work. Each part keeps its own licence.", 14f, cSub).apply { setPadding(dp(8), 0, dp(8), dp(12)) })
        group(box, null) { g ->
            for (file in (assets.list("licenses") ?: emptyArray()).sortedWith(compareBy({ !it.startsWith("Epinephro") }, { it.lowercase() }))) {
                val name = file.removeSuffix(".txt")
                val title = name.substringBefore(" - ")
                action(g, title, name.substringAfter(" - ", "").ifEmpty { null }) {
                    val text = try { assets.open("licenses/$file").bufferedReader().use { it.readText() } } catch (t: Throwable) { "Couldn't read this licence." }
                    sheet(title, null) { sheetBox, _ ->
                        projects[title]?.let { repo -> action(sheetBox, "View project", "github.com/$repo", opens = false) { openLink("https://github.com/$repo") } }
                        sheetBox.addView(label(text, 12f, cSub).apply { setPadding(dp(8), 0, dp(8), 0) })
                    }
                }
            }
        }
    }

    private fun toolsPage(box: LinearLayout) {
        header(box, "Updates")
        toggle(box, "Check for updates", "Looks on GitHub for a newer release when the app starts. Nothing is downloaded by itself.", { UpdateCheck.enabled(this) }) { UpdateCheck.setEnabled(this, !UpdateCheck.enabled(this)) }
        action(box, "Check now", "You have version ${UpdateCheck.installed(this)}", opens = false) { checkForUpdate(asked = true) }
        header(box, "Games")
        action(box, "Import game", "APK files and OBB") { pickApk() }
        command(box, "Imported list", "What was imported and how it was read") { showImported(outView) }
        action(box, "File manager", "Browse every game's files") { startActivity(Intent(this, FileManagerActivity::class.java)) }
        header(box, "Logs")
        command(box, "Guest log", "Copies the game's log: send this when something is wrong") { GuestLog.copy(this, outView) }
        command(box, "Show log", "The last lines of the phone's log, here") { showLog() }
        command(box, "Copy log", "The last 700 lines to the clipboard") { copyLog() }
        command(box, "App crash report", "If Epinephro itself closed: saves why, to send") { appReport() }
    }

    private fun diagPage(box: LinearLayout) {
        addDiagnostics(box, null)
        header(box, "Tests")
        command(box, "Probe: system driver", null) { runProbe(false, outView) }
        command(box, "Probe: custom driver", null) { runProbe(true, outView) }
        command(box, "Render: system driver", null) { runRender(false, outView) }
        command(box, "Render: custom driver", null) { runRender(true, outView) }
        command(box, "Linked: system driver", null) { linkedTest(false, outView) }
        command(box, "Linked: custom driver", null) { linkedTest(true, outView) }
        command(box, "Linked: shim", null) { linkedShim(outView) }
        val sv = SurfaceView(this)
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { surface = h.surface }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) { surface = null }
        })
        box.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(180)))
    }

    private fun pageTitle(p: String): String = when {
        p == "games" -> "Games"
        p == "tools" -> "Tools"
        p == "diag" -> "Diagnostics"
        p == "licences" -> "Licences"
        p == "appearance" -> "Appearance"
        p.startsWith("game:") -> GameMeta.name(this, p.removePrefix("game:"))
        p.startsWith("sec:") -> categories.first { it.id == p.split(':')[1] }.title
        p.startsWith("override:") -> "Override files"
        else -> categories.firstOrNull { it.id == p }?.title ?: "Epinephro"
    }

    private fun pageSubtitle(p: String): String? = when {
        p.startsWith("sec:") -> GameMeta.name(this, p.split(':', limit = 3)[2])
        p.startsWith("override:") -> GameMeta.name(this, p.removePrefix("override:"))
        categories.any { it.id == p } -> "Defaults for every game"
        else -> null
    }

    private fun showPage(p: String) {
        page = p
        setScope(pageGame(p))
        closeDrawer()
        pageScroll = null
        buildPage()
    }

    // A switch animates for a moment. Rebuilding the page during that time replaces it with a new, already finished one,
    // which looks like a snap (or a stall just before the end). So page refreshes wait until the animation is over.
    private var holdRefreshUntil = 0L
    private fun holdRefresh(ms: Long = 320) { holdRefreshUntil = android.os.SystemClock.uptimeMillis() + ms }

    private fun refreshPage() {
        ui.removeCallbacks(refreshRunnable)
        val wait = holdRefreshUntil - android.os.SystemClock.uptimeMillis()
        if (wait > 0) { ui.postDelayed(refreshRunnable, wait + 20); return }
        buildPage(keepScroll = true)
    }

    // The rows of a page, group containers opened up, each named by its first text (its title).
    private fun rows(v: android.view.View, out: ArrayList<Pair<String, android.view.View>>) {
        if (v.tag !is String && v is LinearLayout && v.orientation == LinearLayout.VERTICAL) { for (i in 0 until v.childCount) rows(v.getChildAt(i), out); return }
        fun text(x: android.view.View): String? = when (x) {
            is TextView -> x.text.toString()
            is ViewGroup -> (0 until x.childCount).firstNotNullOfOrNull { text(x.getChildAt(it)) }
            else -> null
        }
        // the pictures carry a fixed name, since their captions change with the settings
        out.add(((v.tag as? String) ?: (v as? ViewGroup)?.getChildAt(0)?.tag as? String ?: text(v)?.removeSuffix(" (custom)") ?: v.javaClass.name) to v)
    }

    // Rows that were not on the page before open up from nothing, pushing the ones below down.
    private fun reveal(before: android.view.View, after: android.view.View) {
        val had = ArrayList<Pair<String, android.view.View>>().also { rows(before, it) }.groupingBy { it.first }.eachCount().toMutableMap()
        val now = ArrayList<Pair<String, android.view.View>>().also { rows(after, it) }
        for ((name, row) in now) {
            val left = had[name] ?: 0
            if (left > 0) { had[name] = left - 1; continue }
            open(row, row.measuredHeight)
        }
    }

    // A new page comes in quickly: from the right when going deeper, from the left when going back, a fade between equals.
    private var shownDepth = -1
    private var shownPage = ""
    private fun enterPage(v: android.view.View) {
        val depth = when { page == "games" -> 0; page.startsWith("sec:") -> 2; page.startsWith("override:") -> 3; else -> 1 }
        val before = shownDepth
        shownDepth = depth
        val same = shownPage == page
        shownPage = page
        if (before < 0) return
        v.alpha = 0f
        // another section at the same depth comes in like a deeper one; only a redraw of the same page just fades
        v.translationX = dp(if (depth < before) -32 else if (depth > before || !same) 32 else 0).toFloat()
        v.animate().alpha(1f).setDuration(140).start()
        if (depth != before || !same) Expressive.spring(v, androidx.dynamicanimation.animation.DynamicAnimation.TRANSLATION_X, 0f, 700f, 0.78f)
    }

    private fun buildPage(keepScroll: Boolean = false) {
        toolbar.title = pageTitle(page)
        toolbar.subtitle = pageSubtitle(page)
        val inside = page.startsWith("game:") || page.startsWith("sec:") || page.startsWith("override:")
        toolbar.setNavigationIcon(if (inside) R.drawable.ic_back else R.drawable.ic_menu)
        toolbar.setNavigationIconTint(cText)
        toolbar.setNavigationOnClickListener { if (inside) onBackPressed() else openDrawer() }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(24)) }
        cur = pairForPage(page)
        theme.applyStyle(Theme.rolesFor(cur.first), true)       // sliders, switches and dialogs made from here on
        resPicture = null; framePicture = null
        live.clear()
        if (::scrim.isInitialized) markDrawer()
        when {
            page == "games" -> gamesPage(box)
            categories.any { it.id == page } -> addSection(box, page, null)
            page.startsWith("sec:") -> addSection(box, page.split(':')[1], pageGame(page))
            page == "tools" -> toolsPage(box)
            page == "diag" -> diagPage(box)
            page == "licences" -> licencesPage(box)
            page == "appearance" -> appearancePage(box)
            page.startsWith("game:") -> gameSettingsPage(box, page.removePrefix("game:"))
            page.startsWith("override:") -> overridePage(box, page.removePrefix("override:"))
        }
        val old = pageScroll
        if (keepScroll && old != null && old.parent === content) {
            val was = old.getChildAt(0)
            // Measured and laid out before it goes in: a child with no height yet would let a scroll throw the page to the top.
            val w = old.width - old.paddingLeft - old.paddingRight
            if (page == "games") box.setPadding(box.paddingLeft, box.paddingTop, box.paddingRight, dp(120))
            if (w > 0) {
                box.measure(android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED))
                box.layout(0, 0, w, box.measuredHeight)
            }
            old.removeAllViews()
            old.addView(box)
            if (w > 0 && was != null) reveal(was, box)
        } else {
            val sc = ScrollView(this).apply { addView(box); isFillViewport = false }
            pageScroll = sc
            content.removeAllViews()
            content.addView(sc, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            enterPage(sc)
        }
        for (i in content.childCount - 1 downTo 1) content.removeViewAt(i)
        closeAddMenu = null
        addColumn = null
        if (page == "games") addGameButton(box, !keepScroll)
        clearGestureBar()
        if (page == "games") loadGameMeta()
    }

    // The plus button. Tapping it turns it into a cross and lifts two choices out of it; a tap anywhere else puts them back.
    private var closeAddMenu: (() -> Boolean)? = null
    private fun addGameButton(box: LinearLayout, arriving: Boolean) {
        box.setPadding(box.paddingLeft, box.paddingTop, box.paddingRight, dp(120))     // room to scroll clear of the button
        val spring = androidx.dynamicanimation.animation.DynamicAnimation.SCALE_X to androidx.dynamicanimation.animation.DynamicAnimation.SCALE_Y
        fun pop(v: android.view.View) {
            v.scaleX = 0.6f; v.scaleY = 0.6f
            Expressive.spring(v, spring.first, 1f, 500f, 0.6f); Expressive.spring(v, spring.second, 1f, 500f, 0.6f)
        }
        val layer = android.widget.FrameLayout(this)
        val scrim = android.view.View(this).apply { setBackgroundColor(Theme.mix(cBg, cBg and 0x00FFFFFF, 0.2f)); visibility = android.view.View.GONE }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.END; clipChildren = false; clipToPadding = false }
        val items = ArrayList<android.view.View>()
        val fab = com.google.android.material.floatingactionbutton.FloatingActionButton(this).apply {
            setImageResource(R.drawable.ic_add); contentDescription = "Add"
            // the accent at full strength: the theme's container shade all but disappears into the tinted background
            backgroundTintList = android.content.res.ColorStateList.valueOf(Theme.seed)
            imageTintList = android.content.res.ColorStateList.valueOf(if (android.graphics.Color.luminance(Theme.seed) > 0.35f) 0xFF15131A.toInt() else android.graphics.Color.WHITE)
            // flat like the rest, at rest and while pressed
            compatElevation = 0f; compatPressedTranslationZ = 0f; compatHoveredFocusedTranslationZ = 0f
            stateListAnimator = null; elevation = 0f
        }
        var open = false
        fun show(on: Boolean) {
            open = on
            scrim.visibility = if (on) android.view.View.VISIBLE else android.view.View.GONE
            for (v in items) { v.visibility = if (on) android.view.View.VISIBLE else android.view.View.GONE; if (on) pop(v) }
            fab.contentDescription = if (on) "Close" else "Add"
            fab.animate().rotation(if (on) 45f else 0f).setDuration(180).start()
        }
        fun item(text: String, icon: Int, run: () -> Unit) {
            val b = com.google.android.material.button.MaterialButton(android.view.ContextThemeWrapper(this, R.style.ThemeOverlay_Epi_WideButton)).apply {
                this.text = text; isAllCaps = false; setIconResource(icon); visibility = android.view.View.GONE
                setOnClickListener { show(false); run() }
            }
            items.add(b)
            column.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
        item("Add game", R.drawable.ic_cat_pad) { pickApk() }
        item("Import driver", R.drawable.ic_cat_driver) { chooseDriverImport() }
        item("Download driver", R.drawable.ic_download) { chooseDriverRepo() }
        fab.setOnClickListener { show(!open) }
        column.addView(fab, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        scrim.setOnClickListener { show(false) }
        closeAddMenu = { if (open) { show(false); true } else false }
        layer.addView(scrim, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        layer.addView(column, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM or android.view.Gravity.END))
        column.setPadding(dp(16), dp(16), dp(16), dp(16))
        layer.clipChildren = false
        addColumn = column
        content.addView(layer, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (arriving) pop(fab)
    }

    // Settings are read and written through Prefs; while a game's page is open its package is the scope.
    private fun setScope(pkg: String?) {
        Prefs.scope = pkg
        try { watched?.unregisterOnSharedPreferenceChangeListener(prefListener) } catch (t: Throwable) { }
        watched = Prefs.get(this)
        watched?.registerOnSharedPreferenceChangeListener(prefListener)
    }

    private var metaLoading = false
    private fun loadGameMeta() {
        if (metaLoading) return
        val todo = GameMeta.games(this).filter { !File(filesDir, "guests/$it/meta_tried").exists() }
        if (todo.isEmpty()) return
        metaLoading = true
        Thread {
            for (p in todo) GameMeta.ensureDefaults(this, p)
            runOnUiThread { metaLoading = false; if (page == "games") refreshPage() }
        }.start()
    }

    // ----- game actions -----

    private fun playGame(pkg: String) {
        if (busy) { outView.text = "Busy, wait for the current task to finish"; return }
        // a game that floats windows above other apps needs this app to have that permission; asked once per game
        if (DrawOver.wanted(this, pkg) && !DrawOver.allowed(this) && !Prefs.gameOnly(this, pkg).getBoolean("draw_over_asked", false)) {
            Prefs.gameOnly(this, pkg).edit().putBoolean("draw_over_asked", true).commit()
            MaterialAlertDialogBuilder(this).setTitle("Display over other apps")
                .setMessage("This game floats windows above other apps (a floating button or toolbar, for example). That only works if Epinephro is allowed to display over other apps. Allow it now? You can also change this later under Settings.")
                .setPositiveButton("Allow") { _, _ -> try { startActivity(DrawOver.settings(this)) } catch (_: Throwable) { outView.text = "Couldn't open the settings page." }; outView.text = "After allowing it, press Play again." }
                .setNegativeButton("Not now") { _, _ -> chooseMode(pkg) }
                .show()
            return
        }
        if (offerDriver(pkg)) return
        chooseMode(pkg)
    }

    // The app comes without a driver. Once, before the first game on an Adreno phone that has none, offer to download one.
    private fun offerDriver(pkg: String): Boolean {
        val base = getSharedPreferences("las", Context.MODE_PRIVATE)
        if (base.getBoolean("driver_offered", false) || Drivers.isMali()) return false
        if (Drivers.selectedId(this).isNotEmpty() || Drivers.list(this).size > 1) return false
        base.edit().putBoolean("driver_offered", true).commit()
        MaterialAlertDialogBuilder(this).setTitle("Download a driver?")
            .setMessage("Epinephro runs games best on a Turnip driver, which is not included in the app. You can download one now, or use the phone's own driver and download later under Driver and compatibility.")
            .setPositiveButton("Choose a driver") { _, _ ->
                showPage("games")       // picked from here, the driver is the default for every game
                listDrivers(DriverRepo.list(this).first())
            }
            .setNegativeButton("Use the phone's driver") { _, _ -> chooseMode(pkg) }
            .show()
        return true
    }

    private fun renameGame(pkg: String) {
        val box = android.widget.EditText(this).apply { setText(GameMeta.name(this@MainActivity, pkg)); setSelectAllOnFocus(true); setSingleLine() }
        val wrap = LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        MaterialAlertDialogBuilder(this).setTitle("Game name").setView(wrap)
            .setPositiveButton("Save") { _, _ -> GameMeta.setName(this, pkg, box.text.toString()); refreshPage() }
            .setNeutralButton("Original name") { _, _ -> GameMeta.setName(this, pkg, ""); refreshPage() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun chooseIcon(pkg: String) {
        val items = if (GameMeta.hasCustomIcon(this, pkg)) arrayOf("Pick a picture...", "Use the game's own icon") else arrayOf("Pick a picture...")
        MaterialAlertDialogBuilder(this).setTitle("Icon").setItems(items) { _, which ->
            if (which == 0) {
                iconPkg = pkg
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }, iconRequest)
            } else { GameMeta.clearIcon(this, pkg); refreshPage() }
        }.show()
    }

    private fun pinShortcut(pkg: String) {
        try {
            val sm = getSystemService(android.content.pm.ShortcutManager::class.java)
            if (sm == null || !sm.isRequestPinShortcutSupported) {
                outView.text = "This launcher can't add shortcuts from an app. Try a different home screen app, or add the shortcut from the launcher's own menu."
                return
            }
            val i = Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra("play", pkg)
            val name = GameMeta.name(this, pkg)
            val info = android.content.pm.ShortcutInfo.Builder(this, "game_$pkg")
                .setShortLabel(name).setLongLabel(name)
                .setIcon(android.graphics.drawable.Icon.createWithBitmap(GameMeta.icon(this, pkg)))
                .setIntent(i).build()
            sm.requestPinShortcut(info, null)
            outView.text = "Asked the launcher to add a shortcut for $name. Confirm it on the prompt that appears."
        } catch (t: Throwable) {
            outView.text = "Couldn't add the shortcut: $t"
        }
    }

    // ----- side menu -----

    private fun openDrawer() {
        drawerOpen = true
        scrim.visibility = android.view.View.VISIBLE
        scrim.animate().alpha(1f).setDuration(160).start()
        (drawerSlide ?: drawerPanel).animate().translationX(0f).setDuration(200).start()
    }

    private fun closeDrawer() {
        if (!drawerOpen) return
        drawerOpen = false
        scrim.animate().alpha(0f).setDuration(160).withEndAction { if (!drawerOpen) scrim.visibility = android.view.View.GONE }.start()
        (drawerSlide ?: drawerPanel).animate().translationX(-dp(290).toFloat()).setDuration(200).start()
    }

    private fun pairForPage(p: String): Pair<Int, Int> =
        Theme.pairFor(when { p == "tools" -> "logs"; p == "diag" -> "device"; else -> { val id = if (p.startsWith("sec:")) p.split(':')[1] else p; categories.firstOrNull { it.id == id }?.title ?: p.takeWhile { it != ':' } } })

    private val drawerItems = ArrayList<Pair<String, TextView>>()

    // a menu entry: 56 dp high, with the pill-shaped Material 3 indicator while its page is open
    private fun drawerItem(text: String, p: String): TextView {
        val tv = label(text, 15f, cText, true)
        tv.gravity = android.view.Gravity.CENTER_VERTICAL
        tv.setPadding(dp(16), 0, dp(16), 0); tv.isClickable = true
        tv.setOnClickListener { showPage(p) }
        drawerItems.add(p to tv)
        return tv
    }

    private fun markDrawer() {
        for ((p, tv) in drawerItems) {
            val on = p == page
            tv.background = if (on) roundBg(Theme.container, 28) else null
            tv.setTextColor(if (on) Theme.onContainer else cText)
        }
    }

    private fun drawerHeader(text: String): TextView = label(text, 14f, cSub, true).apply {
        setPadding(dp(28), dp(18), dp(16), dp(8))
    }

    // How the app looks: one global choice each (never per game). A change rebuilds the screen in the new colours.
    private fun appearancePage(box: LinearLayout) {
        group(box, null) { g ->
            choices(g, "Theme", "System follows the phone's light or dark setting", listOf("Light", "Dark", "System"), Theme.mode,
                icons = intArrayOf(R.drawable.ic_light_mode, R.drawable.ic_dark_mode, R.drawable.ic_system_mode)) { i ->
                if (i != Theme.mode) { Theme.setMode(this, i); ui.postDelayed({ recreate() }, 350) }     // after the shapes have moved
            }
            val c = card(g, null)
            c.orientation = LinearLayout.VERTICAL
            c.gravity = android.view.Gravity.START
            addRowTexts(c, "Accent colour", Theme.accents[Theme.accent].name)
            Theme.accentOrder.chunked(4).forEach { items ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (i in items) row.addView(swatch(i), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                c.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
            }
            toggle(g, "Use accent colour everywhere", "Settings sections drop their own colours and use the accent", { Theme.mono }) {
                Theme.setMono(this, !Theme.mono); ui.postDelayed({ recreate() }, 350)      // after the switch has moved
            }
        }
    }

    // a colour to tap: a circle, or a scalloped shape with a tick when it is the one in use
    private fun swatch(i: Int): android.view.View {
        val a = Theme.accents[i]
        val on = i == Theme.accent
        fun filled(color: Int): android.graphics.drawable.Drawable = if (on) Expressive.shape("accent", color)
            else android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(color) }
        val dot = android.widget.FrameLayout(this).apply {
            background = if (a.plain) SplitSwatch(filled(cSub), filled(a.seed), dp(2)) else filled(a.seed)
            if (on) addView(android.widget.ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_check)
                setColorFilter(if (a.plain || android.graphics.Color.luminance(a.seed) > 0.35f) 0xFF15131A.toInt() else android.graphics.Color.WHITE)
            }, android.widget.FrameLayout.LayoutParams(dp(24), dp(24), android.view.Gravity.CENTER))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL
            isClickable = true; isFocusable = true; contentDescription = a.name + if (on) ", chosen" else ""
            addView(dot, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(label(a.name, 11f, if (on) cText else cSub, on).apply { gravity = android.view.Gravity.CENTER; maxLines = 1; setPadding(0, dp(4), 0, 0) })
            setOnClickListener { if (i != Theme.accent) { Theme.setAccent(this@MainActivity, i); recreate() } }
            Expressive.squish(this)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("page", page)
    }

    override fun onBackPressed() {
        if (drawerOpen) { closeDrawer(); return }
        if (closeAddMenu?.invoke() == true) return
        if (page.startsWith("override:")) { showPage("sec:manage:" + page.removePrefix("override:")); return }
        if (page.startsWith("sec:")) { showPage("game:" + pageGame(page)); return }
        if (page != "games") { showPage("games"); return }
        super.onBackPressed()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val play = intent?.getStringExtra("play")
        if (play != null) { showPage("games"); playGame(play) }
    }

    override fun onResume() {
        super.onResume()
        if (::content.isInitialized) refreshPage()
        if (Recorder.enabled(this)) askNotifications()
        Thread { GuestLog.saveIfNewer(applicationContext) }.also { it.isDaemon = true }.start()
    }

    // Android 13+ hides notifications until the user allows them; the recorder controls live in a notification
    private fun askNotifications() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED && !askedNotif) {
                askedNotif = true
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4712)
            }
        } catch (t: Throwable) { }
    }
    private var askedNotif = false

    // the Epinephro/logs folder on the phone's storage: asked for once, created as soon as storage access is granted
    private fun prepareLogFolder() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23 && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE, android.Manifest.permission.READ_EXTERNAL_STORAGE), 4711)
            else Thread { GuestLog.ensureFolder() }.start()
        } catch (t: Throwable) { }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 4711) Thread { if (GuestLog.ensureFolder()) GuestLog.saveIfNewer(applicationContext) }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Theme.applyTo(this)                   // dialogs, edit fields and the like follow the theme and accent
        super.onCreate(savedInstanceState)
        prepareLogFolder()
        Tweaks.migrateStorageDefault(this)
        try { actionBar?.hide() } catch (t: Throwable) { }
        window.statusBarColor = cBg
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        // dark icons on the light bars in light mode
        window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or (if (Theme.light)
            android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)

        val out = TextView(this).apply { textSize = 12f; setTextColor(cText); setTextIsSelectable(true) }
        outView = out

        // top app bar (Material 3)
        toolbar = com.google.android.material.appbar.MaterialToolbar(this).apply {
            title = "Epinephro"
            setBackgroundColor(cBg)
            setNavigationIcon(R.drawable.ic_menu)
            setNavigationIconTint(cText)
            setTitleTextAppearance(this@MainActivity, com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall)
            setTitleTextColor(cText)
            setSubtitleTextColor(cSub)
        }
        val bar = toolbar

        content = android.widget.FrameLayout(this)

        // output panel (shown when there is something to say)
        val clear = label("✕", 16f, cSub).apply { setPadding(dp(14), dp(6), dp(14), dp(6)); isClickable = true; setOnClickListener { out.text = "" } }
        val statusHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
            addView(label("Message", 12f, cSub, true).apply { setPadding(dp(14), 0, 0, 0) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(clear)
        }
        val outScroll = ScrollView(this).apply { addView(out); setPadding(dp(14), 0, dp(14), dp(10)) }
        statusPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = roundBg(cCard, 16); visibility = android.view.View.GONE
            addView(statusHead)
            addView(outScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)))
        }
        out.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                statusPanel.visibility = if (s.isNullOrEmpty()) android.view.View.GONE else android.view.View.VISIBLE
                clearGestureBar()
            }
        })

        val main = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(cBg)
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)))
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(statusPanel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(12), dp(4), dp(12), dp(12)) })
        }

        // side menu (Material 3 navigation drawer): just the name, then the sections
        scrim = android.view.View(this).apply { setBackgroundColor(0x99000000.toInt()); alpha = 0f; visibility = android.view.View.GONE; setOnClickListener { closeDrawer() } }
        drawerPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            addView(label("Epinephro", 22f, cText, true).apply { setPadding(dp(28), dp(32), dp(16), dp(4)) })
            addView(label("Defaults below apply to every game unless you change them in the game's own settings (press and hold a game).", 13f, cSub).apply { setPadding(dp(28), 0, dp(20), dp(8)) })
            val lp = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { setMargins(dp(12), 0, dp(12), 0) } }
            addView(drawerItem("Games", "games"), lp())
            addView(drawerHeader("Default settings"))
            for (c in categories) if (c.id != "manage" && c.id != "diagnostics") addView(drawerItem(c.title, c.id), lp())
            addView(drawerHeader("More"))
            addView(drawerItem("Appearance", "appearance"), lp())
            addView(drawerItem("Tools and logs", "tools"), lp())
            addView(drawerItem("Diagnostics", "diag"), lp())
            addView(drawerItem("Licences", "licences"), lp())
            setPadding(0, 0, 0, dp(24))
        }
        val drawerScroll = ScrollView(this).apply {
            addView(drawerPanel)
            isVerticalScrollBarEnabled = false      // a straight bar doesn't belong on a rounded panel
            val r = dp(16).toFloat()
            background = android.graphics.drawable.GradientDrawable().apply { setColor(cBar); cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f) }
            elevation = dp(8).toFloat()
        }

        val root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(cBg)
            addView(main, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(scrim, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(drawerScroll, android.widget.FrameLayout.LayoutParams(dp(290), ViewGroup.LayoutParams.MATCH_PARENT))
        }
        setContentView(root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            navBottom = insets.systemWindowInsetBottom
            v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, 0)
            drawerPanel.setPadding(0, 0, 0, dp(24) + navBottom)
            clearGestureBar()
            insets
        }
        drawerScroll.translationX = -dp(290).toFloat()
        drawerPanel.translationX = 0f
        drawerSlide = drawerScroll

        // after a switch between dark and light the same page comes back
        val restored = savedInstanceState?.getString("page")
        if (restored != null) page = restored
        setScope(pageGame(page))
        buildPage()

        if (savedInstanceState == null) {      // not again when the screen is only being rebuilt
            val auto = intent?.getStringExtra("launch")
            if (auto != null) autoLaunch(auto)
            val play = intent?.getStringExtra("play")
            if (play != null) playGame(play)
            if (auto == null && play == null && UpdateCheck.enabled(this) && !UpdateCheck.checkedThisRun) checkForUpdate(asked = false)
        }
    }

    // At start-up this says nothing unless there is a newer release; asked for by hand it always answers.
    private fun checkForUpdate(asked: Boolean) {
        UpdateCheck.checkedThisRun = true
        if (asked) outView.text = "Checking GitHub for a newer release..."
        val have = UpdateCheck.installed(this)
        Thread {
            val found = runCatching { UpdateCheck.latest() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val r = found.getOrNull()
                if (r == null) { if (asked) outView.text = "Couldn't check for updates: ${found.exceptionOrNull()?.message}"; return@runOnUiThread }
                val isNew = UpdateCheck.newer(r.tag, have)
                // the Actions build ("Epinephro Dev") shows the window on a manual check even when nothing is newer, to try it out
                if (isNew || (asked && packageName == "com.freecrane.adrenotest")) { if (asked) outView.text = ""; offerUpdate(r, have) }
                else if (asked) outView.text = "You have the newest release ($have)."
            }
        }.start()
    }

    private fun offerUpdate(r: UpdateCheck.Release, have: String) {
        val never = com.google.android.material.checkbox.MaterialCheckBox(this).apply {
            text = "Don't show again"; isChecked = !UpdateCheck.enabled(this@MainActivity)
        }
        val holder = android.widget.FrameLayout(this).apply { setPadding(dp(20), 0, dp(20), 0); addView(never) }
        MaterialAlertDialogBuilder(this)
            .setTitle("Update available")
            .setMessage("${r.name} is on GitHub. You have version $have.")
            .setView(holder)
            .setPositiveButton("Open release page") { _, _ ->
                try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(r.url))) }
                catch (_: Throwable) { outView.text = "No browser found. The release is at ${r.url}" }
            }
            .setNegativeButton("Not now") { _, _ ->
                UpdateCheck.setEnabled(this, !never.isChecked)
                if (never.isChecked) { outView.text = "Update checks are off. Turn them back on under Tools and logs."; refreshPage() }
            }
            .show()
    }

    private var drawerSlide: android.view.View? = null

    // Pages scroll behind the see-through navigation bar, so the space it covers is added after their last row.
    private var navBottom = 0
    private var addColumn: android.view.View? = null
    private fun clearGestureBar() {
        if (!::statusPanel.isInitialized) return
        val panel = statusPanel.visibility == android.view.View.VISIBLE
        (statusPanel.layoutParams as? LinearLayout.LayoutParams)?.let { it.bottomMargin = dp(12) + navBottom; statusPanel.layoutParams = it }
        val under = if (panel) 0 else navBottom       // the message panel already stands between the page and the bar
        pageScroll?.let { it.clipToPadding = false; it.setPadding(0, 0, 0, under) }
        addColumn?.let { c -> (c.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { it.bottomMargin = under; c.layoutParams = it } }
    }
}
