package com.onebitmonochrome.blacksbbox.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.io.File
import top.niunaijun.blackbox.BlackBoxCore

/**
 * Nhan Ban Ao 1.2: apps bundled inside our own APK (assets/bundled/) that are
 * auto-installed into Space 0 on first run, so the user finds them ready
 * inside the container without handling separate APK files.
 *
 * Currently bundled: Aurora Store 4.8.4 (F-Droid build, GPL, redistributable)
 * — a Play Store alternative that runs inside the container.
 *
 * Everything runs on a background thread inside try/catch: a failed bundled
 * install must NEVER block or crash the host app's normal flow. Installs only
 * happen when the package is not already installed in Space 0.
 */
object BundledAppsInstaller {

    private const val TAG = "BundledAppsInstaller"
    private const val AURORA_PACKAGE = "com.aurora.store"
    private const val AURORA_ASSET_PATH = "bundled/aurora-store.apk"
    private const val SPACE_ZERO = 0
    private const val KEY_AURORA_INSTALLED_ONCE = "aurora_installed_once"

    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    fun ensureBundledApps(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        Thread {
            try {
                ensureAurora(appContext)
            } catch (e: Exception) {
                Log.e(TAG, "Bundled install failed: ${e.message}")
            }
        }.start()
    }

    /**
     * 1.13: the "already installed once" flag is written with commit()
     * (not apply()) so a process death right after install cannot lose
     * it and resurrect an Aurora the user deliberately uninstalled.
     */
    private fun markInstalledOnce(prefs: SharedPreferences) {
        val committed = prefs.edit()
                .putBoolean(KEY_AURORA_INSTALLED_ONCE, true)
                .commit()
        if (!committed) {
            Log.w(TAG, "Could not persist Aurora installed-once flag")
        }
    }

    /** Deletes the staged copy + its .tmp sibling, checking each delete. */
    private fun deleteStaged(outFile: File, tmpFile: File) {
        for (file in listOf(outFile, tmpFile)) {
            try {
                if (file.exists() && !file.delete()) {
                    Log.w(TAG, "Could not delete staged Aurora file $file")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error deleting staged Aurora file $file: ${e.message}")
            }
        }
    }

    private fun ensureAurora(context: Context) {
        val core = BlackBoxCore.get()
        // 1.13: durable "already installed once" flag -- uninstalling
        // Aurora must stick, not resurrect on next open.
        val prefs = context.getSharedPreferences("bundled_apps", Context.MODE_PRIVATE)
        val outFile = File(context.filesDir, AURORA_ASSET_PATH)
        val tmpFile = File(outFile.parentFile, outFile.name + ".tmp")
        if (core.isInstalled(AURORA_PACKAGE, SPACE_ZERO)) {
            markInstalledOnce(prefs)
            // The staged copy is dead weight once installed -- also on
            // this branch (a previous run may have died before cleanup).
            deleteStaged(outFile, tmpFile)
            return
        }
        if (prefs.getBoolean(KEY_AURORA_INSTALLED_ONCE, false)) {
            deleteStaged(outFile, tmpFile)
            return
        }
        // Stage a FRESH copy on every attempt until installed: the
        // asset size is verified by counting bytes while copying (no
        // openFd dependency -- compressed assets have no fd length),
        // so a truncated leftover from an interrupted run can never
        // wedge installs or be installed as-is.
        val parent = outFile.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            Log.e(TAG, "Could not create Aurora staging dir $parent")
            return
        }
        deleteStaged(outFile, tmpFile)
        var copiedBytes = 0L
        try {
            context.assets.open(AURORA_ASSET_PATH).use { input ->
                tmpFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copiedBytes += read
                    }
                    output.flush()
                }
            }
        } catch (e: Exception) {
            // Broken copy: remove it so the next run copies again
            // instead of reusing a partial file.
            Log.e(TAG, "Aurora asset copy failed: ${e.message}")
            deleteStaged(outFile, tmpFile)
            return
        }
        if (copiedBytes == 0L || tmpFile.length() != copiedBytes) {
            Log.e(TAG, "Aurora copy size mismatch " +
                    "(counted=$copiedBytes onDisk=${tmpFile.length()}), aborting")
            deleteStaged(outFile, tmpFile)
            return
        }
        if (!tmpFile.renameTo(outFile)) {
            Log.e(TAG, "Could not rename staged Aurora copy into place")
            deleteStaged(outFile, tmpFile)
            return
        }
        val result = core.installPackageAsUser(outFile, SPACE_ZERO)
        Log.i(TAG, "Aurora auto-install into space 0: success=${result.success} msg=${result.msg}")
        if (result.success) {
            markInstalledOnce(prefs)
        }
        // Success or failure, the staged copy goes: on failure the
        // next run re-copies fresh rather than retrying a suspect file.
        deleteStaged(outFile, tmpFile)
    }
}
