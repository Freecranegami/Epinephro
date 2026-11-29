package com.freecrane.adrenotest

import java.io.File

// Names the engine a game was built with, from the native libraries it ships, and says which graphics API it usually draws with.
// Only used to tell the user what to expect (and in the log): the launcher choice is made elsewhere.
object Engines {
    class Info(val name: String, val api: String)

    // library file name (or prefix) -> engine, the first match wins; the order puts specific engines before generic ones
    private val LIBS = listOf(
        "libunity.so" to "Unity",
        "libUE4.so" to "Unreal Engine 4",
        "libUnreal.so" to "Unreal Engine",
        "libUE5.so" to "Unreal Engine 5",
        "libgodot_android.so" to "Godot",
        "libcocos2dcpp.so" to "Cocos2d-x",
        "libcocos2djs.so" to "Cocos2d-x",
        "libcocos2dlua.so" to "Cocos2d-x",
        "libcocos2d.so" to "Cocos2d-x",
        "libcocos.so" to "Cocos Creator",
        "libgdx.so" to "libGDX",
        "libdmengine.so" to "Defold",
        "libcorona.so" to "Solar2D (Corona)",
        "libyoyo.so" to "GameMaker",
        "libflutter.so" to "Flutter",
        "libSDL3.so" to "SDL",
        "libSDL2.so" to "SDL",
        "libmonosgen-2.0.so" to "Mono / MonoGame",
        "libhl.so" to "HashLink (Haxe)")

    // engines that draw with OpenGL ES unless the build says otherwise
    private val GLES_ONLY = setOf("Cocos2d-x", "libGDX", "Solar2D (Corona)", "GameMaker", "Mono / MonoGame", "HashLink (Haxe)")

    // vulkan: true when a library of the game refers to libvulkan.so, false when none does, null when not known
    fun detect(libDir: File, vulkan: Boolean?): Info {
        val names = libDir.list()?.toSet() ?: emptySet()
        var engine: String? = null
        for ((lib, name) in LIBS) if (lib in names) { engine = name; break }
        val e = engine ?: "Custom or unknown engine"
        val api = when {
            vulkan == true -> if (e == "Unity" || e.startsWith("Unreal") || e == "Godot" || e == "Defold") "Vulkan (with OpenGL ES as a fallback)" else "Vulkan"
            vulkan == false -> "OpenGL ES"
            e in GLES_ONLY -> "OpenGL ES"
            else -> "Vulkan or OpenGL ES"
        }
        return Info(e, api)
    }

    fun write(dir: File, i: Info) { try { File(dir, "engine.txt").writeText(i.name + "\n" + i.api + "\n") } catch (t: Throwable) { } }

    fun read(dir: File): Info? = try {
        val l = File(dir, "engine.txt").readLines()
        if (l.size >= 2) Info(l[0], l[1]) else null
    } catch (t: Throwable) { null }

    // one or two sentences for the game's page
    fun hint(i: Info): String {
        val gl = i.api == "OpenGL ES"
        return "Engine: ${i.name}, draws with ${i.api}." + when {
            gl -> " It uses OpenGL ES, which the system draws itself, so the upscalers and EpiShaders only apply when \"OpenGL ES via ANGLE\" is switched on in this game's graphics settings."
            i.name.startsWith("Unreal") -> " Unreal games are heavy; if one stutters, lower the game's own quality first."
            i.name == "Godot" -> " Godot's Compatibility renderer uses OpenGL ES; its Mobile renderer uses Vulkan."
            else -> ""
        }
    }

    // a bundle without 64-bit libraries can't load in this 64-bit app
    fun is32BitOnly(dir: File): Boolean {
        val abis = try { File(dir, "abis.txt").readText().trim() } catch (t: Throwable) { return false }
        return abis.isNotEmpty() && !abis.split(',').map { it.trim() }.contains("arm64-v8a")
    }
}
