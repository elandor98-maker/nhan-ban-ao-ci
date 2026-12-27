package com.onebitmonochrome.blacksbbox.view.gallery

import android.content.Context
import android.util.Log
import java.io.File
import top.niunaijun.blackbox.BlackBoxCore

object BlackBoxGuestGalleryInstaller {
    private const val TAG = "GuestGalleryInstaller"
    private const val PACKAGE_NAME = "com.onebitmonochrome.blackboxgallery"
    private const val ASSET_NAME = "blackbox-gallery-stub.apk"

    // Nhan Ban Ao 1.15: stub versionCode shipped in assets. Bump
    // together with blackbox-gallery-stub/build.gradle. Before 1.15
    // ensureInstalled returned true for ANY installed stub, so an old
    // stub (no picker intent filters) was never updated and guest
    // pick-image intents (Facebook Lite selfie upload) found no
    // handler inside the box — the upload button did nothing.
    private const val STUB_VERSION_CODE = 5

    // 1.39: spaces already verified current in this process skip the
    // getInstalledPackages IPC on every launch (Facebook2/Facebook/
    // Firefox open path). A space verified once stays verified until
    // process death; install/update still runs when not cached.
    private val verifiedUsers = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    fun ensureInstalled(context: Context, userId: Int): Boolean {
        if (verifiedUsers.contains(userId)) return true
        val blackBoxCore = BlackBoxCore.get()
        val installedVersion = try {
            blackBoxCore.getInstalledPackages(0, userId)
                .firstOrNull { it.packageName == PACKAGE_NAME }
                ?.versionCode
        } catch (e: Exception) {
            Log.w(TAG, "version check failed user=$userId: ${e.message}")
            null
        }
        if (installedVersion != null && installedVersion >= STUB_VERSION_CODE) {
            verifiedUsers.add(userId)
            return true
        }
        val tempApk = File(context.cacheDir, ASSET_NAME)
        return try {
            context.assets.open(ASSET_NAME).use { input ->
                tempApk.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            val result = blackBoxCore.installPackageAsUser(tempApk, userId)
            Log.d(
                TAG,
                "install stub user=$userId from=$installedVersion " +
                    "to=$STUB_VERSION_CODE success=${result.success}"
            )
            if (result.success) verifiedUsers.add(userId)
            result.success
        } catch (e: Exception) {
            Log.w(TAG, "install stub failed user=$userId: ${e.message}")
            false
        } finally {
            tempApk.delete()
        }
    }

    /**
     * 1.15: install/update the picker stub in EVERY space, so any
     * guest app can pick a photo without the user first sharing an
     * image into the box (the only path that installed it before).
     * Blocking IPC — call from a background thread. Returns how many
     * spaces now have a current stub.
     */
    fun ensureInstalledAllUsers(context: Context): Int {
        val userIds = try {
            BlackBoxCore.get().users.map { it.id }.sorted()
        } catch (e: Exception) {
            Log.w(TAG, "list users failed: ${e.message}")
            return 0
        }
        var ok = 0
        for (userId in userIds) {
            if (ensureInstalled(context, userId)) ok++
        }
        Log.d(TAG, "ensureInstalledAllUsers ok=$ok/${userIds.size}")
        return ok
    }

    fun launch(context: Context, userId: Int): Boolean {
        if (!ensureInstalled(context, userId)) {
            return false
        }
        return BlackBoxCore.get().launchApk(PACKAGE_NAME, userId)
    }
}
