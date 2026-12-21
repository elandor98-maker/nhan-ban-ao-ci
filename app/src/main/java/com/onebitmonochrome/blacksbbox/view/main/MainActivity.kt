package com.onebitmonochrome.blacksbbox.view.main

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.afollestad.materialdialogs.MaterialDialog
import top.niunaijun.blackbox.BlackBoxCore
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.app.App
import com.onebitmonochrome.blacksbbox.app.AppManager
import com.onebitmonochrome.blacksbbox.app.BundledAppsInstaller
import com.onebitmonochrome.blacksbbox.databinding.ActivityMainBinding
import com.onebitmonochrome.blacksbbox.data.AppsRepository
import com.onebitmonochrome.blacksbbox.data.CloneNotifyPrompt
import com.onebitmonochrome.blacksbbox.data.InstanceStore
import com.onebitmonochrome.blacksbbox.util.Resolution
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.util.toast
import com.onebitmonochrome.blacksbbox.view.apps.AppsFragment
import com.onebitmonochrome.blacksbbox.view.base.LoadingActivity
import com.onebitmonochrome.blacksbbox.view.list.ListActivity

class MainActivity : LoadingActivity() {

    private val viewBinding: ActivityMainBinding by inflate()

    // Nhan Ban Ao 1.9: exactly ONE grid on the home screen. The
    // per-space ViewPager (and the "Không gian 0/1/2" switching) is
    // gone: every space's grid already derived icons for the instances
    // living in the other spaces, so each page showed nearly the same
    // set of clones. The single grid below is hosted for the main space
    // and still shows/launches every instance; other spaces and their
    // data are untouched, just no longer switchable from here.
    private var appsFragment: AppsFragment? = null

    /**
     * The main space hosting the single grid: the smallest existing
     * virtual user id (normally 0 — the space bundled apps install
     * into and the page the old pager landed on, so the saved grid
     * order under that id is preserved). 0 when no space exists yet.
     */
    private var mainUserId = 0

    /** Virtual user ids seen at startup; [scanUser] watches for changes. */
    private var knownUserIds: List<Int> = emptyList()

    companion object {
        private const val TAG = "MainActivity"
        private const val STORAGE_PERMISSION_REQUEST_CODE = 1001
        private const val MEDIA_PERMISSION_REQUEST_CODE = 1003
        // Nhan Ban Ao 1.8: remembered permission choices, so a declined
        // all-files/media prompt does not block every app open. The
        // overflow menu keeps a "grant permissions" entry (visible only
        // while something is missing) as the way back in.
        private const val PERMISSION_PREFS = "permission_prefs"
        private const val KEY_ALL_FILES_POSTPONED = "all_files_postponed"
        private const val KEY_MEDIA_DENIED = "media_permission_denied"
        // Marks restarts caused by refreshUsers() (after a clone). The
        // marker is retained only as restart identification and gates
        // nothing.
        private const val EXTRA_INTERNAL_RESTART = "internalRestart"
        private const val APPS_FRAGMENT_TAG = "apps_grid"

        // 1.13: process-wide single-flights. These live in the
        // companion, NOT on the Activity instance: recreation (rotate,
        // refreshUsers restart) used to reset the flags while the old
        // background work was still running, allowing duplicates.
        private val cleanupRunning =
                java.util.concurrent.atomic.AtomicBoolean(false)
        private val backupSweepRunning =
                java.util.concurrent.atomic.AtomicBoolean(false)

        // Set when the grant-permissions menu entry had to go through
        // the all-files settings screen first; on return the missing
        // media/camera/mic permissions are still force-asked.
        // Companion so Activity recreation in settings keeps it.
        @Volatile private var pendingForcePermissionAsk = false

        fun start(context: Context) {
            val intent = Intent(context, MainActivity::class.java)
            context.startActivity(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        try {
            super.onCreate(savedInstanceState)

            try {
                BlackBoxCore.get().onBeforeMainActivityOnCreate(this)
            } catch (e: Exception) {
                Log.e(TAG, "Error in onBeforeMainActivityOnCreate: ${e.message}")
            }

            setContentView(viewBinding.root)
            initToolbar(viewBinding.toolbarLayout.toolbar, R.string.app_name)
            // 1.9: no toolbar subtitle — the "Không gian N" label and
            // its tap-to-rename-space dialog are gone with the pager.
            initAppsFragment()
            initFab()
            initCleanFab()

            
            checkStoragePermission()

            
            checkVpnPermission()

            try {
                BlackBoxCore.get().onAfterMainActivityOnCreate(this)
            } catch (e: Exception) {
                Log.e(TAG, "Error in onAfterMainActivityOnCreate: ${e.message}")
            }

            // Nhan Ban Ao 1.2: bundled apps (Aurora Store) auto-install into
            // Space 0 on first run. Background thread + fully guarded inside
            // BundledAppsInstaller — never blocks the main flow.
            try {
                BundledAppsInstaller.ensureBundledApps(this)
            } catch (e: Exception) {
                Log.e(TAG, "Error starting bundled apps installer: ${e.message}")
            }

            // Nhan Ban Ao 1.4: if a clone just finished, this fresh
            // MainActivity shows the one-tap notification prompt for the new
            // instance (the prompt cannot live in the pre-restart activity).
            try {
                showPendingCloneNotifyDialog()
            } catch (e: Exception) {
                Log.e(TAG, "Error showing clone notify dialog: ${e.message}")
            }

            // Nhan Ban Ao 1.9: this single grid is the app's ONLY home
            // screen. It derives icons for all instances in other
            // spaces, so every clone is visible and launchable here
            // without switching spaces.
        } catch (e: Exception) {
            Log.e(TAG, "Critical error in onCreate: ${e.message}")
            
            showErrorDialog("Failed to initialize app: ${e.message}")
        }
    }

    override fun onResume() {
        super.onResume()
        // Nhan Ban Ao 1.9: resuming always stays on the single grid;
        // auto-freeze is automatic, there is no freeze button to refresh.
        // 1.13: host-side session-backup sweep (covers the clone whose
        // own freeze check could not back itself up). Age check is a
        // cheap stat; the data walk only runs when a backup is due.
        // Single-flight: rapid resume cycles must not stack sweeps.
        if (!backupSweepRunning.compareAndSet(false, true)) return
        try {
        Thread {
            try {
                val core = BlackBoxCore.get()
                for (user in core.users) {
                    val apps = try {
                        core.getInstalledApplications(0, user.id)
                    } catch (e: Exception) {
                        emptyList()
                    }
                    for (app in apps) {
                        val pkg = app.packageName
                        if (!pkg.isNullOrBlank() && pkg != BlackBoxCore.getHostPkg()) {
                            com.onebitmonochrome.blacksbbox.data.SessionBackup
                                    .backupIfDue(applicationContext, pkg, user.id)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Session backup sweep failed: ${e.message}")
            } finally {
                backupSweepRunning.set(false)
            }
        }.start()
        } catch (e: Exception) {
            backupSweepRunning.set(false)
            Log.w(TAG, "Could not start session backup sweep: ${e.message}")
        }
    }

    private fun permissionPrefs() =
            getSharedPreferences(PERMISSION_PREFS, Context.MODE_PRIVATE)

    private fun isAllFilesAccessMissing(): Boolean =
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
                    !android.os.Environment.isExternalStorageManager()

    /**
     * READ_MEDIA_IMAGES/VIDEO not yet granted (Android 13+ only).
     * Kept as the full-access view: it also drives the grant-permissions
     * menu entry, which must stay visible under partial access so the
     * user can widen the selection. Startup asking is separate, see
     * [checkMediaPermission].
     */
    private fun missingMediaPermissions(): List<String> {
        if (android.os.Build.VERSION.SDK_INT < 33) return emptyList()
        return listOf(
                        android.Manifest.permission.READ_MEDIA_IMAGES,
                        android.Manifest.permission.READ_MEDIA_VIDEO
                )
                .filter {
                    ContextCompat.checkSelfPermission(this, it) !=
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                }
    }

    /**
     * Nhan Ban Ao 1.8: asks for photo/video access at startup alongside
     * all-files access. A previous denial is remembered and not
     * re-asked on every open; [force] (the overflow-menu entry) asks
     * again, falling back to the system app-settings page when the
     * permission is permanently denied.
     */
    private fun checkMediaPermission(force: Boolean = false) {
        try {
            val missing = missingMediaPermissions()
            if (missing.isEmpty()) return
            // 1.24: partial access (Android 14+ "selected photos only")
            // is an answer, not a denial -- do not re-ask at startup.
            // The menu entry stays as the way to widen it.
            if (!force &&
                            android.os.Build.VERSION.SDK_INT >= 34 &&
                            ContextCompat.checkSelfPermission(
                                    this,
                                    android.Manifest.permission
                                            .READ_MEDIA_VISUAL_USER_SELECTED
                            ) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.d(TAG, "Partial media access granted; not re-asking at startup")
                return
            }
            val deniedBefore = permissionPrefs().getBoolean(KEY_MEDIA_DENIED, false)
            if (!force && deniedBefore) {
                Log.d(TAG, "Media permission denied before; not re-asking")
                return
            }
            if (force &&
                            deniedBefore &&
                            missing.none {
                                ActivityCompat.shouldShowRequestPermissionRationale(this, it)
                            }) {
                // Permanently denied: the system dialog would not show.
                openAppPermissionSettings()
                return
            }
            // 1.24: on Android 14+ the partial-access permission must
            // ride along in the same request, or "selected photos
            // only" can never be granted to the host.
            val toAsk = if (android.os.Build.VERSION.SDK_INT >= 34) {
                missing + android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            } else {
                missing
            }
            ActivityCompat.requestPermissions(
                    this,
                    toAsk.toTypedArray(),
                    MEDIA_PERMISSION_REQUEST_CODE
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error checking media permission: ${e.message}")
        }
    }

    private fun openAppPermissionSettings() {
        try {
            val intent =
                    Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                    )
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Error opening app settings: ${e.message}")
        }
    }

    private fun checkStoragePermission() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                if (isAllFilesAccessMissing() &&
                                !permissionPrefs().getBoolean(KEY_ALL_FILES_POSTPONED, false)) {
                    Log.w(TAG, "MANAGE_EXTERNAL_STORAGE permission not granted")
                    // The dialog chains into the media request once the
                    // user chooses, so the two prompts never stack.
                    showStoragePermissionDialog()
                } else {
                    checkMediaPermission()
                }
            } else {
                
                if (androidx.core.content.ContextCompat.checkSelfPermission(
                                this,
                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                        ) != android.content.pm.PackageManager.PERMISSION_GRANTED ||
                                androidx.core.content.ContextCompat.checkSelfPermission(
                                        this,
                                        android.Manifest.permission.READ_EXTERNAL_STORAGE
                                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    Log.w(
                            TAG,
                            "Storage permissions not granted on Android ${android.os.Build.VERSION.SDK_INT}"
                    )
                    requestLegacyStoragePermission()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking storage permission: ${e.message}")
        }
    }

    private fun requestLegacyStoragePermission() {
        try {
            androidx.core.app.ActivityCompat.requestPermissions(
                    this,
                    arrayOf(
                            android.Manifest.permission.READ_EXTERNAL_STORAGE,
                            android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ),
                    STORAGE_PERMISSION_REQUEST_CODE
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error requesting storage permission: ${e.message}")
        }
    }

    override fun onRequestPermissionsResult(
            requestCode: Int,
            permissions: Array<out String>,
            grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == STORAGE_PERMISSION_REQUEST_CODE) {
            if (grantResults.isNotEmpty() &&
                            grantResults.all {
                                it == android.content.pm.PackageManager.PERMISSION_GRANTED
                            }
            ) {
                Log.d(TAG, "Storage permissions granted")
            } else {
                Log.w(TAG, "Storage permissions denied")
            }
        } else if (requestCode == MEDIA_PERMISSION_REQUEST_CODE) {
            // 1.24: full access (every result granted) OR partial
            // access (only READ_MEDIA_VISUAL_USER_SELECTED granted)
            // both count as granted. The old all-granted test recorded
            // a partial grant as a denial and silenced later asks.
            val grantedByName = permissions.zip(grantResults.toList()).toMap()
            val granted =
                    grantResults.isNotEmpty() &&
                            (grantResults.all {
                                it == android.content.pm.PackageManager.PERMISSION_GRANTED
                            } || grantedByName[
                                    android.Manifest.permission
                                            .READ_MEDIA_VISUAL_USER_SELECTED] ==
                                    android.content.pm.PackageManager.PERMISSION_GRANTED ||
                            // Full access may be completed by this
                            // request while VISUAL stays denied (the
                            // two are alternatives): check live state.
                            (ContextCompat.checkSelfPermission(
                                    this,
                                    android.Manifest.permission.READ_MEDIA_IMAGES
                            ) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                                    ContextCompat.checkSelfPermission(
                                            this,
                                            android.Manifest.permission.READ_MEDIA_VIDEO
                                    ) == android.content.pm.PackageManager
                                            .PERMISSION_GRANTED))
            // Remember the choice: granted clears the flag, denied
            // stops the startup prompt (menu entry remains as way back).
            // Empty grantResults means the request was interrupted, not
            // denied — do not record a permanent denial for it.
            if (grantResults.isNotEmpty()) {
                permissionPrefs().edit { putBoolean(KEY_MEDIA_DENIED, !granted) }
            }
            Log.d(TAG, "Media permissions granted=$granted")
            invalidateOptionsMenu()
        }
    }

    private fun showStoragePermissionDialog() {
        try {
            MaterialDialog(this).show {
                title(text = "Cần quyền truy cập bộ nhớ")
                message(
                        text =
                                "Ứng dụng cần quyền 'Truy cập tất cả tệp' để các ứng dụng trong môi trường ảo chạy đúng. Thiếu quyền này, một số ứng dụng có thể hoạt động không ổn định.\n\nHãy cấp quyền ở màn hình tiếp theo."
                )
                positiveButton(text = "Cấp quyền") { openAllFilesAccessSettings() }
                negativeButton(text = "Để sau") {
                    // Nhan Ban Ao 1.8: remember "Để sau" — this dialog no
                    // longer blocks every app open; the overflow menu
                    // keeps a grant-permissions entry instead.
                    Log.w(TAG, "User postponed storage permission")
                    permissionPrefs().edit { putBoolean(KEY_ALL_FILES_POSTPONED, true) }
                    invalidateOptionsMenu()
                    checkMediaPermission()
                }
                cancelable(false)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error showing storage permission dialog: ${e.message}")
        }
    }

    private fun openAllFilesAccessSettings() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val intent =
                        Intent(
                                android.provider.Settings
                                        .ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
                        )
                intent.data = Uri.parse("package:$packageName")
                storagePermissionResult.launch(intent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error opening storage settings: ${e.message}")

            try {
                val intent =
                        Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                storagePermissionResult.launch(intent)
            } catch (e2: Exception) {
                Log.e(TAG, "Error opening fallback storage settings: ${e2.message}")
            }
        }
    }

    private val storagePermissionResult =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                try {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        if (android.os.Environment.isExternalStorageManager()) {
                            Log.d(TAG, "Storage permission granted!")
                            permissionPrefs().edit {
                                putBoolean(KEY_ALL_FILES_POSTPONED, false)
                            }
                        } else {
                            // Declined in system settings too: remember it
                            // so startup does not re-block (menu entry
                            // remains as the way back in).
                            Log.w(TAG, "Storage permission still not granted")
                            permissionPrefs().edit {
                                putBoolean(KEY_ALL_FILES_POSTPONED, true)
                            }
                        }
                    }
                    invalidateOptionsMenu()
                    if (pendingForcePermissionAsk) {
                        // Menu flow: all-files branch is done, now
                        // still force-ask whatever media/camera/mic
                        // is missing (previously the menu stopped at
                        // all-files and camera/mic stayed unasked).
                        pendingForcePermissionAsk = false
                        com.onebitmonochrome.blacksbbox.app.AutoSetup
                                .requestMissingPermissions(this, force = true)
                    } else {
                        checkMediaPermission()
                    }
                } catch (e: Exception) {
                    pendingForcePermissionAsk = false
                    Log.e(TAG, "Error handling storage permission result: ${e.message}")
                }
            }

    
    /**
     * Nhan Ban Ao 1.9: the Settings screen (and its VPN toggle) is gone,
     * so a VPN flag stored by an older version must not stay on forever
     * with no switch to turn it off. Force it off at startup; App also
     * resets the stored value once. No VPN permission is ever requested.
     */
    private fun checkVpnPermission() {
        try {
            if (AppManager.mBlackBoxLoader.useVpnNetwork()) {
                Log.w(TAG, "Stored VPN setting on; forcing off (no VPN toggle in 1.9)")
                AppManager.mBlackBoxLoader.invalidUseVpnNetwork(false)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error forcing VPN setting off: ${e.message}")
        }
    }

    private fun showErrorDialog(message: String) {
        try {
            MaterialDialog(this).show {
                title(text = "Lỗi")
                message(text = message)
                positiveButton(text = "OK") { finish() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error showing error dialog: ${e.message}")
            finish()
        }
    }

    /**
     * Nhan Ban Ao 1.9: hosts the single clone grid. The grid is created
     * for the main space (smallest existing virtual user id, normally
     * 0 — the old pager's landing page, so its saved grid order is
     * kept); instances living in other spaces still appear in it as
     * derived icons and launch as themselves, so hiding the other
     * spaces' pages loses nothing and deletes nothing.
     */
    private fun initAppsFragment() {
        try {
            val userIds = BlackBoxCore.get().users.map { it.id }.sorted()
            knownUserIds = userIds
            mainUserId = userIds.firstOrNull() ?: 0

            // On recreation the FragmentManager restores the grid by
            // itself; reuse that instance instead of stacking a second.
            val restored =
                    supportFragmentManager.findFragmentByTag(APPS_FRAGMENT_TAG)
                            as? AppsFragment
            if (restored != null) {
                appsFragment = restored
                // Read the id from arguments, not the fragment field:
                // its onCreate may not have run yet at this point.
                mainUserId =
                        restored.arguments?.getInt("userID", mainUserId) ?: mainUserId
                return
            }
            val fragment = AppsFragment.newInstance(mainUserId)
            appsFragment = fragment
            supportFragmentManager
                    .beginTransaction()
                    .replace(R.id.apps_container, fragment, APPS_FRAGMENT_TAG)
                    .commitNow()
        } catch (e: Exception) {
            Log.e(TAG, "Error in initAppsFragment: ${e.message}")
        }
    }


    private fun initFab() {
        try {
            viewBinding.fab.setOnClickListener {
                try {
                    // 1.9: new clones always land in the main space.
                    val userId = mainUserId
                    val intent = Intent(this, ListActivity::class.java)
                    intent.putExtra("userID", userId)
                    apkPathResult.launch(intent)
                } catch (e: Exception) {
                    Log.e(TAG, "Error launching ListActivity: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in initFab: ${e.message}")
        }
    }

    /**
     * Nhan Ban Ao 1.6: the one-tap "Dọn dẹp" button in this screen's
     * bottom-end FAB cluster (next to the "+" button),
     * running the cache-only cleanup (MainActivity.clearAllInstancesCache).
     */
    private fun initCleanFab() {
        try {
            viewBinding.cleanFab.setOnClickListener {
                try {
                    clearAllInstancesCache()
                } catch (e: Exception) {
                    Log.e(TAG, "Error clearing caches from clean FAB: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in initCleanFab: ${e.message}")
        }
    }

    fun showFloatButton(show: Boolean) {
        try {
            val tranY: Float = Resolution.convertDpToPixel(120F, App.getContext())
            val time = 200L
            if (show) {
                viewBinding.fab.animate().translationY(0f).alpha(1f).setDuration(time).start()
                // Nhan Ban Ao 1.6: the clean FAB rides along with the
                // rest of the cluster's show/hide animation.
                viewBinding.cleanFab
                        .animate()
                        .translationY(0f)
                        .alpha(1f)
                        .setDuration(time)
                        .start()
            } else {
                viewBinding.fab.animate().translationY(tranY).alpha(0f).setDuration(time).start()
                viewBinding.cleanFab
                        .animate()
                        .translationY(tranY)
                        .alpha(0f)
                        .setDuration(time)
                        .start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in showFloatButton: ${e.message}")
        }
    }

    /**
     * Nhan Ban Ao 1.9: there is no pager to rebuild when the space list
     * changes — the single grid derives icons for every space, so a
     * plain grid reload is enough. Reloads only when the set of spaces
     * actually changed, so install/uninstall results (which already
     * reload the grid) do not trigger a second full scan.
     */
    fun scanUser() {
        try {
            val ids = BlackBoxCore.get().users.map { it.id }.sorted()
            if (ids != knownUserIds) {
                knownUserIds = ids
                appsFragment?.refreshApps()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in scanUser: ${e.message}")
        }
    }

    /**
     * Restarts MainActivity with a fresh single grid. Used after a
     * clone so the post-clone notification prompt can show from the new
     * activity (see showPendingCloneNotifyDialog).
     */
    fun refreshUsers() {
        try {
            val intent = Intent(this, MainActivity::class.java)
            intent.putExtra(EXTRA_INTERNAL_RESTART, true)
            startActivity(intent)
            finish()
        } catch (e: Exception) {
            Log.e(TAG, "Error refreshing users: ${e.message}")
        }
    }

    // Nhan Ban Ao 1.9: create-space / delete-space / rename-space are
    // gone from this screen — one space, one grid, nothing to switch
    // or delete. Existing extra spaces and their instance data are
    // left exactly as they are; their clones show in the single grid
    // as derived icons.

    private val apkPathResult =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                try {
                    if (it.resultCode == RESULT_OK) {
                        it.data?.let { data ->
                            val source = data.getStringExtra("source")
                            if (source != null) {
                                // 1.9: the single grid installs into the
                                // main space, whatever userID the picker
                                // echoed back.
                                // 1.10: but if the picked app already
                                // lives in the main space, "+" means
                                // "one more instance" — clone it into
                                // another space instead of updating the
                                // existing copy in place.
                                val fragment = appsFragment
                                if (fragment != null) {
                                    fragment.installApk(
                                            source,
                                            cloneIfAlreadyInstalled = true
                                    )
                                } else {
                                    Log.w(TAG, "No apps fragment; dropping install result")
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error handling APK path result: ${e.message}")
                }
            }

    /**
     * Nhan Ban Ao 1.4: the post-clone "Bật thông báo cho bản mới?" prompt.
     * The new instance defaults to notifications OFF; "Bật" is the only
     * action, "Để tắt" (or dismissing) leaves it off.
     */
    private fun showPendingCloneNotifyDialog(): Boolean {
        val pending = CloneNotifyPrompt.take() ?: return false
        val name = pending.sourceName ?: pending.packageName
        MaterialDialog(this).show {
            title(R.string.clone_notify_title)
            message(text = getString(R.string.clone_notify_message, name))
            positiveButton(R.string.enable) {
                InstanceStore.setNotificationsEnabled(
                        pending.packageName,
                        pending.userId,
                        true
                )
                toast(getString(R.string.notify_enabled_toast, name))
                // Refresh the current grid so the new icon loses its dimming.
                try {
                    appsFragment?.refreshApps()
                } catch (e: Exception) {
                    Log.e(TAG, "Error refreshing after notify enable: ${e.message}")
                }
            }
            negativeButton(R.string.keep_off)
        }
        return true
    }

    /**
     * Nhan Ban Ao 1.4: clears ONLY the cache of every instance in every
     * space (logins/data untouched) and reports the freed size in one
     * small toast. Runs on a background thread — it walks the whole
     * virtual storage tree.
     */
    private fun clearAllInstancesCache() {
        // 1.13 single-flight (companion AtomicBoolean): double-tapping
        // Dọn dẹp -- or tapping again after Activity recreation --
        // must not run two tree walks/deletes at once.
        if (!cleanupRunning.compareAndSet(false, true)) {
            toast("Đang dọn dẹp, chờ chút nhé")
            return
        }
        try {
            val available = android.os.StatFs(filesDir.absolutePath).availableBytes
            if (available < 1024L * 1024 * 1024) {
                toast("Bộ nhớ máy sắp đầy, nên dọn bớt trước nhé")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Disk check failed: ${e.message}")
        }
        try {
        Thread {
            val freed =
                    try {
                        AppsRepository().clearAllInstancesCache()
                    } catch (e: Exception) {
                        Log.e(TAG, "Error clearing all caches: ${e.message}")
                        0L
                    } finally {
                        cleanupRunning.set(false)
                    }
            runOnUiThread {
                try {
                    if (!isFinishing && !isDestroyed) {
                        if (freed < 0) {
                            // Repository-level single-flight refused:
                            // another cleanup is already running.
                            toast("Đang dọn dẹp, chờ chút nhé")
                        } else if (freed > 0) {
                            toast(
                                    getString(
                                            R.string.cache_cleared,
                                            android.text.format.Formatter
                                                    .formatShortFileSize(this, freed)
                                    )
                            )
                        } else {
                            toast(R.string.cache_clear_none)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error reporting cache clear result: ${e.message}")
                }
            }
        }.start()
        } catch (e: Exception) {
            // Thread never started: do not leave the single-flight set.
            cleanupRunning.set(false)
            Log.e(TAG, "Error starting cache cleanup: ${e.message}")
        }
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        try {
            menuInflater.inflate(R.menu.menu_main, menu)
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error creating options menu: ${e.message}")
            return false
        }
    }

    /** Camera/mic not yet granted (1.13 way back after denial). */
    private fun missingCameraMicPermissions(): List<String> {
        return listOf(
                        android.Manifest.permission.CAMERA,
                        android.Manifest.permission.RECORD_AUDIO
                )
                .filter {
                    ContextCompat.checkSelfPermission(this, it) !=
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                }
    }

    override fun onPrepareOptionsMenu(menu: Menu?): Boolean {
        // Nhan Ban Ao 1.8/1.13: the grant-permissions entry appears
        // while all-files, media, camera or mic access is missing —
        // the quiet way back in after a remembered denial.
        try {
            menu?.findItem(R.id.grant_permissions)?.isVisible =
                    isAllFilesAccessMissing() ||
                            missingMediaPermissions().isNotEmpty() ||
                            missingCameraMicPermissions().isNotEmpty()
        } catch (e: Exception) {
            Log.e(TAG, "Error preparing options menu: ${e.message}")
        }
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        try {
            // Nhan Ban Ao 1.9: the only overflow item left is the way
            // back to grant storage/media access after a denial. Sort,
            // create/delete space, Settings, fake location, device
            // spoofing and gallery entries (and their handlers) are gone:
            // one grid, everything automatic, nothing to adjust.
            if (item.itemId == R.id.grant_permissions) {
                if (isAllFilesAccessMissing()) {
                    // 1.13: after the all-files settings round-trip,
                    // still force-ask missing media/camera/mic (see
                    // storagePermissionResult).
                    pendingForcePermissionAsk = true
                    openAllFilesAccessSettings()
                } else {
                    // 1.13: force-ask media + camera + mic together.
                    com.onebitmonochrome.blacksbbox.app.AutoSetup
                            .requestMissingPermissions(this, force = true)
                }
            }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error handling menu item selection: ${e.message}")
            return false
        }
    }
}
