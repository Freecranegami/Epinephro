package com.freecrane.adrenotest

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import java.io.File

// Games that float a window above other apps (a chat head, a floating button, a tool bar) need Android's "Display over other
// apps" permission. A game runs inside this app, so the permission that counts is this app's own: the game's own package is not
// installed, and Android's settings page knows nothing about it.
object DrawOver {
    fun allowed(ctx: Context): Boolean = try { Settings.canDrawOverlays(ctx) } catch (_: Throwable) { false }

    // does the game's manifest ask for it?
    fun wanted(ctx: Context, pkg: String): Boolean = try {
        val apk = File(ctx.filesDir, "guests/$pkg/base.apk")
        apk.exists() && ctx.packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_PERMISSIONS)
            ?.requestedPermissions?.contains("android.permission.SYSTEM_ALERT_WINDOW") == true
    } catch (_: Throwable) { false }

    // the settings page for this app (the host)
    fun settings(ctx: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // A game that sends the user to that page names its own package, which Android does not know. Point it at this app instead.
    fun fix(ctx: Context, i: Intent): Intent {
        if (i.action != Settings.ACTION_MANAGE_OVERLAY_PERMISSION) return i
        return Intent(i).setData(Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
