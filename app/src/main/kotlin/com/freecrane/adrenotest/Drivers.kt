package com.freecrane.adrenotest

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

// Vulkan driver packages in the libadrenotools format: a zip with meta.json and the driver library
// (Mesa Turnip builds and Qualcomm proprietary Adreno builds use the same format). Imported and downloaded drivers
// live in files/drivers/<id>/ and one of them can be chosen for the game. The app ships none: without a choice the game
// gets the phone's own driver, except on installs from before 3.2, which keep the driver they had (see keepOldDefault).
object Drivers {
    class Info(val id: String, val dir: File, val name: String, val library: String, val kind: String,
               val version: String, val minApi: Int) {
        val label: String get() = "$name  [$kind${if (version.isNotEmpty()) ", $version" else ""}]" + if (id == SYSTEM_ID) "  (the phone's own)" else ""
    }

    const val SYSTEM_ID = "system"
    // The phone's own Vulkan driver (no custom library): the loader gets an empty folder and name and opens libvulkan.so.
    fun system() = Info(SYSTEM_ID, File(""), "System driver", "", "System", "", 0)

    private var mali: Boolean? = null
    // An Arm Mali GPU, judged from the phone's Vulkan/EGL hardware names and the Mali kernel device. Cached.
    fun isMali(): Boolean {
        mali?.let { return it }
        fun prop(k: String): String = try {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
                .invoke(null, k, "") as String
        } catch (t: Throwable) { "" }
        val names = listOf("ro.hardware.vulkan", "ro.hardware.egl").map { prop(it).lowercase() }
        val v = names.any { it.contains("mali") } ||
            (names.none { it.contains("adreno") } && (File("/dev/mali0").exists() || File("/sys/class/misc/mali0").exists()))
        mali = v
        return v
    }

    private const val PREFS = "las"
    private const val KEY = "driver_sel"
    private const val MAX_BYTES = 300L shl 20

    private fun root(ctx: Context) = File(ctx.filesDir, "drivers").apply { mkdirs() }

    private fun kindOf(meta: JSONObject): String {
        val s = (meta.optString("name") + " " + meta.optString("vendor") + " " + meta.optString("description") +
            " " + meta.optString("libraryName")).lowercase()
        return when {
            s.contains("panvk") || s.contains("panfrost") || s.contains("mali") -> "PanVK"
            s.contains("turnip") || s.contains("mesa") || s.contains("freedreno") -> "Turnip"
            s.contains("qualcomm") || s.contains("qcom") || s.contains("adreno") -> "Qualcomm"
            else -> "custom"
        }
    }

    private fun read(dir: File, id: String): Info? = try {
        val m = JSONObject(File(dir, "meta.json").readText())
        val lib = m.getString("libraryName")
        if (!File(dir, lib).isFile) null
        else Info(id, dir, m.optString("name", id), lib, kindOf(m), m.optString("driverVersion"), m.optInt("minApi", 0))
    } catch (t: Throwable) { null }

    // Earlier versions came with a driver, unpacked into files/driver, and used it while no driver was chosen. The app's data
    // stays through an update, so that copy is moved in with the other drivers and stays the default of this install.
    private const val KEY_OLD = "driver_old_default"

    @Synchronized
    private fun keepOldDefault(ctx: Context) {
        val old = File(ctx.filesDir, "driver")
        if (!File(old, "meta.json").isFile) return
        try {
            val info = read(old, "") ?: return
            val id = safeName(info.name) + "_" + java.lang.Long.toHexString(File(old, info.library).length())
            val dest = File(root(ctx), id)
            File(old, ".installed").delete()
            if (read(dest, id) != null) old.deleteRecursively()                  // the same driver was imported by hand
            else { dest.deleteRecursively(); if (!old.renameTo(dest)) return }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_OLD, id).commit()
        } catch (t: Throwable) { GLog.w("GuestHost", "could not keep the earlier driver: $t") }
    }

    // the driver used while none is chosen
    fun defaultId(ctx: Context): String {
        keepOldDefault(ctx)
        // the earlier driver is an Adreno one, so on Mali the default stays the phone's own
        if (isMali()) return SYSTEM_ID
        val id = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_OLD, "") ?: ""
        return if (id.isNotEmpty() && read(File(root(ctx), id), id) != null) id else SYSTEM_ID
    }

    fun list(ctx: Context): List<Info> {
        keepOldDefault(ctx)
        val out = ArrayList<Info>()
        out.add(system())
        root(ctx).listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.sortedBy { it.name }?.forEach { d -> read(d, d.name)?.let { out.add(it) } }
        return out
    }

    fun selectedId(ctx: Context): String = Prefs.get(ctx).getString(KEY, "") ?: ""
    fun select(ctx: Context, id: String) { Prefs.get(ctx).edit().putString(KEY, id).commit() }

    // The driver the game uses: the chosen one, or the default when none is chosen or the files are gone.
    fun active(ctx: Context): Info {
        keepOldDefault(ctx)
        val id = selectedId(ctx)
        var d: Info? = null
        if (id.isNotEmpty() && id != SYSTEM_ID) {
            d = read(File(root(ctx), id), id)
            if (d == null) GLog.w("GuestHost", "driver in use: chosen driver '$id' is missing, falling back to the default")
        }
        if (d == null && id != SYSTEM_ID) {
            val def = defaultId(ctx)
            if (def != SYSTEM_ID) d = read(File(root(ctx), def), def)
        }
        val use = d ?: system()
        GLog.i("GuestHost", "driver in use: ${use.label}")
        return use
    }

    // the entry of list() that stands for the current choice
    fun currentId(ctx: Context): String {
        val id = selectedId(ctx)
        return if (id == SYSTEM_ID || (id.isNotEmpty() && read(File(root(ctx), id), id) != null)) id else defaultId(ctx)
    }

    fun delete(ctx: Context, id: String): Boolean {
        if (id.isEmpty() || id == SYSTEM_ID || id.contains('/') || id.contains("..")) return false
        if (selectedId(ctx) == id) select(ctx, "")
        return File(root(ctx), id).deleteRecursively()
    }

    private fun isArm64Elf(h: ByteArray): Boolean =
        h.size >= 20 && h[0] == 0x7f.toByte() && h[1] == 'E'.code.toByte() && h[2] == 'L'.code.toByte() && h[3] == 'F'.code.toByte() &&
            h[4].toInt() == 2 && (h[18].toInt() and 0xff) == 0xB7 && h[19].toInt() == 0

    private fun safeName(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]"), "_").take(60).ifEmpty { "driver" }

    // Imports a driver zip (meta.json + library files) or a bare .so. Returns a message for the user.
    fun import(ctx: Context, uri: Uri, onImported: (Info) -> Unit = {}): String {
        var queried: String? = null
        try {
            ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) queried = c.getString(0)
            }
        } catch (t: Throwable) { }
        val name0: String = queried ?: (if (uri.scheme == "file") uri.lastPathSegment else null) ?: "driver"
        AppReport.step(ctx, "driver import: reading $name0")
        val tmp = File(root(ctx), ".incoming").apply { deleteRecursively(); mkdirs() }
        try {
            val head = ByteArray(4)
            val isZip = ctx.contentResolver.openInputStream(uri)?.use { it.read(head) == 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() } ?: return "Can't open that file."
            var meta: JSONObject? = null
            if (isZip) {
                var total = 0L
                ctx.contentResolver.openInputStream(uri)!!.use { raw ->
                    ZipInputStream(raw.buffered()).use { z ->
                        while (true) {
                            val e = z.nextEntry ?: break
                            if (e.isDirectory) continue
                            val base = e.name.substringAfterLast('/')
                            val isMeta = base == "meta.json"
                            if (!isMeta && !base.endsWith(".so")) continue
                            val f = File(tmp, if (isMeta) "meta.json" else safeName(base))
                            f.outputStream().use { o ->
                                val buf = ByteArray(1 shl 16)
                                while (true) {
                                    val n = z.read(buf); if (n < 0) break
                                    total += n
                                    if (total > MAX_BYTES) throw IllegalStateException("The package is too large to be a driver.")
                                    o.write(buf, 0, n)
                                }
                            }
                        }
                    }
                }
                val mf = File(tmp, "meta.json")
                if (!mf.exists()) return "This zip has no meta.json, so it isn't a driver package in the libadrenotools format."
                meta = JSONObject(mf.readText())
            } else {
                // a bare library: describe it ourselves
                val lib = safeName(if (name0.endsWith(".so")) name0 else "$name0.so")
                ctx.contentResolver.openInputStream(uri)!!.use { i -> File(tmp, lib).outputStream().use { o -> i.copyTo(o) } }
                meta = JSONObject().put("schemaVersion", 1).put("name", name0.removeSuffix(".so")).put("libraryName", lib).put("vendor", "")
                File(tmp, "meta.json").writeText(meta.toString())
            }
            val lib = meta!!.optString("libraryName")
            if (lib.isEmpty()) return "meta.json has no libraryName."
            val libFile = File(tmp, safeName(lib))
            if (!libFile.isFile) return "The library '$lib' named in meta.json is not in the package."
            val hdr = ByteArray(20)
            libFile.inputStream().use { it.read(hdr) }
            if (!isArm64Elf(hdr)) return "'$lib' is not a 64-bit ARM (arm64) library, so this phone can't load it."
            if (safeName(lib) != lib) { meta.put("libraryName", safeName(lib)); File(tmp, "meta.json").writeText(meta.toString()) }
            val minApi = meta.optInt("minApi", 0)
            val id = safeName(meta.optString("name", name0)) + "_" + java.lang.Long.toHexString(libFile.length())
            val dest = File(root(ctx), id)
            dest.deleteRecursively()
            if (!tmp.renameTo(dest)) return "Couldn't store the driver."
            val info = read(dest, id) ?: return "The driver was stored but can't be read back."
            onImported(info)
            val warn = if (minApi > Build.VERSION.SDK_INT) "\nWarning: it asks for Android API $minApi and this phone has ${Build.VERSION.SDK_INT}." else ""
            return "Imported: ${info.label}$warn\nPick it in the Drivers list and press Use. It applies the next time the game starts."
        } catch (t: Throwable) {
            return "Import failed: ${t.message ?: t}"
        } finally {
            tmp.deleteRecursively()
        }
    }
}
