package com.onebitmonochrome.blacksbbox.app

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.MutableLiveData
import com.onebitmonochrome.blacksbbox.app.rocker.BaseActivityLifecycleCallback
import com.onebitmonochrome.blacksbbox.data.AppsRepository
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import top.niunaijun.blackbox.BlackBoxCore

/**
 * Nhan Ban Ao 1.9: "mo app la dung" automation, hooked from [App] so no
 * screen has to remember to call it.
 *
 * Two jobs, both triggered the first time MainActivity resumes:
 *
 * 1. Permissions. Asks the system once for whatever of photo/video (or
 *    legacy storage below Android 13) + camera is still missing, in ONE
 *    system dialog sequence. A denial is remembered and never re-asked
 *    on later opens; the way back in stays the existing menu entry /
 *    the in-box guest flow, or [requestMissingPermissions] with
 *    force=true from a feature that needs the permission. This
 *    complements MainActivity's 1.8 startup flow instead of duplicating
 *    it: it waits until MainActivity's own prompt has settled (activity
 *    resumed again), shares MainActivity's "permission_prefs" file and
 *    its media-denied flag, and in practice ends up asking mainly for
 *    CAMERA, which 1.8 never requested. CAMERA is declared in the app
 *    manifest since 1.9 (and was already merged in from the Bcore
 *    library manifest before that, verified in the 1.9 integration
 *    pass), so it is really requested. Permissions not declared in the
 *    manifest are skipped silently (requesting an undeclared permission
 *    is an instant silent denial) and are NOT marked as asked, so they
 *    start being requested automatically once the manifest declares
 *    them.
 *
 * 2. In-box update suggestion. On a background thread, compares the
 *    host copy of Facebook with the copy inside the box in every space
 *    (same versionCode comparison as the 1.8 long-press menu). When the
 *    host is newer it shows one dialog, "Facebook co ban moi, cap nhat
 *    trong hop?"; accepting runs the exact 1.8 update path
 *    (AppsRepository.installApk with the package name, i.e.
 *    install-by-system, which keeps every instance's data and login)
 *    for each space that is behind. Dismissing snoozes the suggestion
 *    for the rest of the day (a still-newer host version may prompt
 *    again).
 *
 * No new screen, no new setting. Everything is guarded: a failure here
 * must never take the home screen down with it.
 */
object AutoSetup {

    private const val TAG = "AutoSetup"

    // Identified by name so this file does not import the view layer
    // (and guest/stub activities in other processes never match).
    private const val MAIN_ACTIVITY_NAME =
            "com.onebitmonochrome.blacksbbox.view.main.MainActivity"

    // Distinct from MainActivity's 1001/1002/1003; its
    // onRequestPermissionsResult ignores unknown codes, and the outcome
    // is detected on the next resume instead (see evaluateAskOutcome).
    private const val PERMISSION_REQUEST_CODE = 1901

    // Same prefs file MainActivity 1.8 uses, so the remembered choices
    // stay consistent between the two flows.
    private const val PERMISSION_PREFS = "permission_prefs"
    private const val KEY_ALL_FILES_POSTPONED = "all_files_postponed"
    private const val KEY_MEDIA_DENIED = "media_permission_denied"
    private const val KEY_ASKED_PREFIX = "auto_asked_"
    private const val KEY_UPDATE_SNOOZE_DAY = "auto_update_snooze_day"
    private const val KEY_UPDATE_SNOOZE_VERSION = "auto_update_snooze_version"

    // Let MainActivity's own startup prompts (all-files dialog, media
    // request) go first; ours runs once things have settled.
    private const val PERMISSION_DELAY_MS = 900L
    private const val UPDATE_DIALOG_DELAY_MS = 2500L

    /**
     * Packages watched for a newer host copy. Facebook only, per the
     * 1.9 brief; add a package here to watch it too.
     */
    private val WATCHED_PACKAGES = listOf("com.facebook.katana")

    /** A host copy that is newer than the in-box copy in [userIds]. */
    data class HostUpdate(
            val packageName: String,
            val appLabel: String,
            val hostVersionCode: Int,
            val boxVersionCode: Int,
            val userIds: List<Int>
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var initialized = false
    @Volatile private var resumedMainRef: WeakReference<Activity>? = null
    @Volatile private var permissionAskInFlight = false
    @Volatile private var galleryStubEnsureDoneThisProcess = false
    @Volatile private var updateCheckDoneThisProcess = false
    @Volatile private var updateDialogShownThisProcess = false
    @Volatile private var updateInProgress = false
    @Volatile private var pendingUpdate: HostUpdate? = null

    /** Called once from [App.onCreate]. Safe to call more than once. */
    fun init(application: Application) {
        try {
            synchronized(this) {
                if (initialized) return
                initialized = true
            }
            // MainActivity only ever runs in the main process, and the
            // class-name check below keeps guest processes out anyway;
            // still, do not register at all outside the main process.
            val mainProcess =
                    try {
                        BlackBoxCore.get().isMainProcess
                    } catch (e: Exception) {
                        Log.w(TAG, "isMainProcess check failed, registering anyway: ${e.message}")
                        true
                    }
            if (!mainProcess) {
                Log.d(TAG, "Not the main process; AutoSetup stays off")
                return
            }
            application.registerActivityLifecycleCallbacks(
                    object : BaseActivityLifecycleCallback {
                        override fun onActivityResumed(activity: Activity) {
                            if (activity.javaClass.name != MAIN_ACTIVITY_NAME) return
                            resumedMainRef = WeakReference(activity)
                            onMainResumed(activity)
                        }

                        override fun onActivityPaused(activity: Activity) {
                            if (resumedMainRef?.get() === activity) {
                                resumedMainRef = null
                            }
                        }

                        override fun onActivityDestroyed(activity: Activity) {
                            if (resumedMainRef?.get() === activity) {
                                resumedMainRef = null
                            }
                        }
                    }
            )
            Log.d(TAG, "AutoSetup registered")
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing AutoSetup: ${e.message}")
        }
    }

    private fun onMainResumed(activity: Activity) {
        try {
            evaluateAskOutcome(activity)
            mainHandler.postDelayed(
                    { maybeAskPermissions(activity) },
                    PERMISSION_DELAY_MS
            )
            maybeEnsureGalleryStub(activity)
            maybeCheckForHostUpdate(activity)
            // A candidate found earlier (or just now) is offered once
            // the permission flow has settled; re-checked on every
            // resume until shown or snoozed.
            mainHandler.postDelayed(
                    { maybeShowUpdateDialog(activity) },
                    UPDATE_DIALOG_DELAY_MS
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error on MainActivity resumed: ${e.message}")
        }
    }

    /**
     * Nhan Ban Ao 1.15: install/update the in-box photo-picker stub
     * in every space once per process, on a background thread. Before
     * this the stub was only installed when an image was shared into
     * the box, so guest pick-image intents (Facebook Lite selfie
     * upload) found no handler and the button silently did nothing.
     */
    private fun maybeEnsureGalleryStub(activity: Activity) {
        if (galleryStubEnsureDoneThisProcess) return
        galleryStubEnsureDoneThisProcess = true
        val appContext = activity.applicationContext
        Thread {
            try {
                val ok = com.onebitmonochrome.blacksbbox.view.gallery
                    .BlackBoxGuestGalleryInstaller
                    .ensureInstalledAllUsers(appContext)
                Log.d(TAG, "Gallery picker stub ensured in $ok space(s)")
            } catch (e: Exception) {
                // Allow a retry on the next resume.
                galleryStubEnsureDoneThisProcess = false
                Log.e(TAG, "Gallery picker stub ensure failed: ${e.message}")
            }
        }.start()
    }

    private fun isResumed(activity: Activity): Boolean =
            resumedMainRef?.get() === activity && !activity.isFinishing && !activity.isDestroyed

    private fun prefs(context: Context) =
            context.getSharedPreferences(PERMISSION_PREFS, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------
    // 1. Permissions
    // ------------------------------------------------------------------

    /** Permission groups asked together; the group is the unit of
     *  "asked once, denial remembered". */
    private enum class PermGroup(val key: String, val permissions: () -> List<String>) {
        MEDIA("media", {
            when {
                // 1.24: Android 14+ partial access must be requested
                // together with the full media permissions, otherwise
                // a "selected photos only" choice cannot be granted
                // to the host at all. See missingInGroup for why this
                // permission is never treated as plain "missing".
                Build.VERSION.SDK_INT >= 34 -> listOf(
                        Manifest.permission.READ_MEDIA_IMAGES,
                        Manifest.permission.READ_MEDIA_VIDEO,
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                )
                Build.VERSION.SDK_INT >= 33 -> listOf(
                        Manifest.permission.READ_MEDIA_IMAGES,
                        Manifest.permission.READ_MEDIA_VIDEO
                )
                else -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }),
        CAMERA("camera", { listOf(Manifest.permission.CAMERA) }),
        // 1.13: mic asked once automatically too (declared in the
        // merged Bcore manifest); denial remembered like the rest.
        MIC("mic", { listOf(Manifest.permission.RECORD_AUDIO) })
    }

    private fun isGranted(context: Context, permission: String): Boolean =
            ContextCompat.checkSelfPermission(context, permission) ==
                    PackageManager.PERMISSION_GRANTED

    /**
     * Permissions the manifest actually declares. Requesting an
     * undeclared one is silently auto-denied and would poison the
     * remembered-denial logic, so undeclared permissions are skipped
     * (and not marked asked) until the manifest declares them.
     */
    private fun declaredPermissions(context: Context): Set<String> {
        return try {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_PERMISSIONS
            )
            info.requestedPermissions?.toSet() ?: emptySet()
        } catch (e: Exception) {
            Log.e(TAG, "Error reading declared permissions: ${e.message}")
            emptySet()
        }
    }

    /**
     * Missing permissions of one group, limited to declared ones.
     *
     * 1.24 media special case (Android 14+): READ_MEDIA_VISUAL_USER_SELECTED
     * and full READ_MEDIA_IMAGES/VIDEO access are alternatives, never
     * granted together -- with full access the partial permission stays
     * denied, and with partial access the full ones stay denied. Plain
     * "not granted = missing" would therefore re-ask forever and record
     * a false denial. Rules: full access -> nothing missing; partial
     * access -> nothing missing at startup (the user already answered;
     * selected photos are usable), but a forced ask (menu/feature)
     * re-requests the full set so the user can widen the selection;
     * neither -> ask for the whole set in one dialog.
     */
    private fun missingInGroup(
            context: Context,
            group: PermGroup,
            declared: Set<String>,
            force: Boolean = false
    ): List<String> {
        if (group == PermGroup.MEDIA && Build.VERSION.SDK_INT >= 34) {
            val full = isGranted(context, Manifest.permission.READ_MEDIA_IMAGES) &&
                    isGranted(context, Manifest.permission.READ_MEDIA_VIDEO)
            if (full) return emptyList()
            val partial = isGranted(
                    context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            if (partial && !force) return emptyList()
            return group.permissions().filter { it in declared }
        }
        return group.permissions().filter { it in declared && !isGranted(context, it) }
    }

    private fun groupFullyGranted(context: Context, group: PermGroup, declared: Set<String>): Boolean {
        if (group == PermGroup.MEDIA && Build.VERSION.SDK_INT >= 34) {
            // Full OR partial both mean the user granted media access;
            // partial must not be remembered as a denial.
            return (isGranted(context, Manifest.permission.READ_MEDIA_IMAGES) &&
                    isGranted(context, Manifest.permission.READ_MEDIA_VIDEO)) ||
                    isGranted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        }
        return group.permissions().filter { it in declared }.all { isGranted(context, it) }
    }

    /**
     * True while MainActivity's 1.8 all-files dialog is presumably on
     * screen (access missing and not yet postponed). Our prompt waits
     * for that flow to finish instead of stacking on top of it; the
     * resume after the user answers re-runs this.
     */
    private fun allFilesPromptPending(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    !Environment.isExternalStorageManager() &&
                    !prefs(context).getBoolean(KEY_ALL_FILES_POSTPONED, false)

    /**
     * We cannot receive onRequestPermissionsResult (that callback
     * belongs to MainActivity), so the outcome of our ask is read on
     * the next resume: granted clears the asked flag (a later revoke
     * in system settings may then be asked about once more), still
     * missing means denied and stays remembered.
     */
    private fun evaluateAskOutcome(activity: Activity) {
        try {
            if (!permissionAskInFlight) return
            permissionAskInFlight = false
            val declared = declaredPermissions(activity)
            val editor = prefs(activity).edit()
            var changed = false
            for (group in PermGroup.values()) {
                val askedKey = KEY_ASKED_PREFIX + group.key
                if (!prefs(activity).getBoolean(askedKey, false)) continue
                if (groupFullyGranted(activity, group, declared)) {
                    editor.putBoolean(askedKey, false)
                    changed = true
                    if (group == PermGroup.MEDIA) {
                        editor.putBoolean(KEY_MEDIA_DENIED, false)
                    }
                    Log.d(TAG, "Auto permission granted: ${group.key}")
                } else {
                    // Denied: keep the asked flag so later opens stay
                    // quiet, and mirror media denial into MainActivity's
                    // flag so its startup prompt stays quiet too.
                    if (group == PermGroup.MEDIA) {
                        editor.putBoolean(KEY_MEDIA_DENIED, true)
                        changed = true
                    }
                    Log.d(TAG, "Auto permission denied, remembered: ${group.key}")
                }
            }
            if (changed) editor.apply()
        } catch (e: Exception) {
            Log.e(TAG, "Error evaluating permission outcome: ${e.message}")
        }
    }

    private fun maybeAskPermissions(activity: Activity) {
        try {
            if (!isResumed(activity) || permissionAskInFlight) return
            if (allFilesPromptPending(activity)) {
                Log.d(TAG, "All-files prompt pending; deferring auto permission ask")
                return
            }
            requestMissingPermissions(activity, force = false)
        } catch (e: Exception) {
            Log.e(TAG, "Error in auto permission ask: ${e.message}")
        }
    }

    /**
     * Asks for every missing media/camera permission in one system
     * dialog sequence. With [force] = false (startup) groups already
     * asked about -- and media denied through MainActivity's flow --
     * are skipped. With [force] = true (a feature that needs the
     * permission was tapped) it asks again, falling back to the system
     * app-settings page when a permission is permanently denied.
     *
     * Integration point for other workers: call this from any feature
     * entry that needs photo/video/camera access.
     */
    fun requestMissingPermissions(activity: Activity, force: Boolean = false) {
        try {
            if (permissionAskInFlight) return
            val declared = declaredPermissions(activity)
            val toAsk = mutableListOf<String>()
            val groupsToAsk = mutableListOf<PermGroup>()
            for (group in PermGroup.values()) {
                val missing = missingInGroup(activity, group, declared, force)
                if (missing.isEmpty()) continue
                if (!force) {
                    val askedBefore =
                            prefs(activity).getBoolean(KEY_ASKED_PREFIX + group.key, false)
                    val mediaDeniedBefore =
                            group == PermGroup.MEDIA &&
                                    prefs(activity).getBoolean(KEY_MEDIA_DENIED, false)
                    if (askedBefore || mediaDeniedBefore) continue
                }
                toAsk += missing
                groupsToAsk += group
            }
            if (toAsk.isEmpty()) return

            // 1.13: a group can still be asked when it was never asked
            // before (rationale is also false before the FIRST ask) or
            // when the system would still show rationale. Only groups
            // already asked AND out of rationale are permanently
            // denied. Previously ANY asked group + no rationale jumped
            // straight to settings, so a never-asked camera/mic group
            // was never requested at all when media was permanently
            // denied. Now the askable remainder is always asked first;
            // settings is only for when NOTHING askable is left.
            val askableGroups = groupsToAsk.filter { group ->
                !prefs(activity).getBoolean(KEY_ASKED_PREFIX + group.key, false) ||
                        group.permissions().any {
                            ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
                        }
            }
            if (force && askableGroups.isEmpty()) {
                // Every missing group already asked and permanently
                // denied: the system dialog would not show.
                openAppPermissionSettings(activity)
                return
            }
            val effectiveGroups = if (force) askableGroups else groupsToAsk
            val effectiveToAsk = effectiveGroups.flatMap {
                missingInGroup(activity, it, declared, force)
            }
            if (effectiveToAsk.isEmpty()) return

            // Mark asked BEFORE requesting: if the process dies with
            // the dialog up, the next open still does not nag.
            prefs(activity).edit {
                for (group in effectiveGroups) {
                    putBoolean(KEY_ASKED_PREFIX + group.key, true)
                }
            }
            permissionAskInFlight = true
            Log.d(TAG, "Auto-asking permissions: $effectiveToAsk")
            ActivityCompat.requestPermissions(
                    activity,
                    effectiveToAsk.toTypedArray(),
                    PERMISSION_REQUEST_CODE
            )
        } catch (e: Exception) {
            permissionAskInFlight = false
            Log.e(TAG, "Error requesting permissions: ${e.message}")
        }
    }

    private fun openAppPermissionSettings(activity: Activity) {
        try {
            val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Error opening app settings: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    // 2. In-box update suggestion
    // ------------------------------------------------------------------

    private fun maybeCheckForHostUpdate(activity: Activity) {
        try {
            if (updateCheckDoneThisProcess || updateInProgress) return
            updateCheckDoneThisProcess = true
            val appContext = activity.applicationContext
            Thread {
                val update = try {
                    findHostUpdate(appContext)
                } catch (e: Exception) {
                    Log.e(TAG, "Error checking for host update: ${e.message}")
                    null
                }
                if (update != null) {
                    Log.d(
                            TAG,
                            "Host update available: ${update.packageName} " +
                                    "box=${update.boxVersionCode} host=${update.hostVersionCode} " +
                                    "users=${update.userIds}"
                    )
                    pendingUpdate = update
                    mainHandler.postDelayed(
                            {
                                val current = resumedMainRef?.get()
                                if (current != null) maybeShowUpdateDialog(current)
                            },
                            UPDATE_DIALOG_DELAY_MS
                    )
                }
            }.start()
        } catch (e: Exception) {
            Log.e(TAG, "Error starting host update check: ${e.message}")
        }
    }

    /**
     * Same comparison as the 1.8 long-press menu (AppsFragment
     * isHostUpdateAvailable), widened to every space: a package counts
     * when the host versionCode is strictly newer than the in-box
     * versionCode in at least one space. Runs on a background thread;
     * getInstalledPackages is IPC into the server process.
     */
    private fun findHostUpdate(context: Context): HostUpdate? {
        val core = BlackBoxCore.get()
        val userIds = core.users.map { it.id }.sorted()
        if (userIds.isEmpty()) return null
        for (packageName in WATCHED_PACKAGES) {
            val hostVersion = hostVersionCode(context, packageName) ?: continue
            val behindUsers = mutableListOf<Int>()
            var lowestBoxVersion = Int.MAX_VALUE
            for (userId in userIds) {
                val boxVersion = boxVersionCode(userId, packageName) ?: continue
                if (hostVersion > boxVersion) {
                    behindUsers += userId
                    if (boxVersion < lowestBoxVersion) lowestBoxVersion = boxVersion
                }
            }
            if (behindUsers.isNotEmpty()) {
                return HostUpdate(
                        packageName = packageName,
                        appLabel = hostAppLabel(context, packageName),
                        hostVersionCode = hostVersion,
                        boxVersionCode = lowestBoxVersion,
                        userIds = behindUsers
                )
            }
        }
        return null
    }

    private fun hostVersionCode(context: Context, packageName: String): Int? {
        return try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, 0).versionCode
        } catch (e: Exception) {
            null
        }
    }

    private fun boxVersionCode(userId: Int, packageName: String): Int? {
        return try {
            BlackBoxCore.get().getInstalledPackages(0, userId)
                    .firstOrNull { it.packageName == packageName }
                    ?.versionCode
        } catch (e: Exception) {
            Log.e(TAG, "Error reading box versionCode: ${e.message}")
            null
        }
    }

    private fun hostAppLabel(context: Context, packageName: String): String {
        return try {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        } catch (e: Exception) {
            "Facebook"
        }
    }

    private fun todayKey(): String =
            SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())

    private fun isSnoozedToday(context: Context, update: HostUpdate): Boolean {
        val p = prefs(context)
        return p.getString(KEY_UPDATE_SNOOZE_DAY, null) == todayKey() &&
                p.getInt(KEY_UPDATE_SNOOZE_VERSION, -1) >= update.hostVersionCode
    }

    private fun snoozeToday(context: Context, update: HostUpdate) {
        try {
            // commit(), not apply(): the snooze must survive an
            // immediate process death or the dialog nags again.
            val committed = prefs(context).edit()
                    .putString(KEY_UPDATE_SNOOZE_DAY, todayKey())
                    .putInt(KEY_UPDATE_SNOOZE_VERSION, update.hostVersionCode)
                    .commit()
            if (!committed) {
                Log.w(TAG, "Could not persist update snooze")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error snoozing update suggestion: ${e.message}")
        }
    }

    private fun maybeShowUpdateDialog(activity: Activity) {
        try {
            val update = pendingUpdate ?: return
            if (updateDialogShownThisProcess || updateInProgress) return
            // Wait for the permission flow / all-files dialog to settle;
            // the next resume retries.
            if (!isResumed(activity) || permissionAskInFlight) return
            if (allFilesPromptPending(activity)) return
            if (isSnoozedToday(activity, update)) {
                pendingUpdate = null
                return
            }
            updateDialogShownThisProcess = true
            pendingUpdate = null
            AlertDialog.Builder(activity)
                    .setTitle("${update.appLabel} có bản mới")
                    .setMessage(
                            "${update.appLabel} ngoài máy đã có bản mới hơn bản trong hộp. " +
                                    "Cập nhật trong hộp ngay?\n\n" +
                                    "Mọi bản nhân của ${update.appLabel} sẽ khởi động lại " +
                                    "(bản đang chạy sẽ bị đóng). Dữ liệu và đăng nhập " +
                                    "trong hộp được giữ nguyên."
                    )
                    .setPositiveButton("Cập nhật") { _, _ ->
                        // 1.13: snooze only on "Để sau"/cancel or a
                        // confirmed successful update -- accepting but
                        // failing must prompt again, not stay silent.
                        runHostUpdate(activity, update)
                    }
                    .setNegativeButton("Để sau") { _, _ ->
                        snoozeToday(activity, update)
                    }
                    .setOnCancelListener {
                        snoozeToday(activity, update)
                    }
                    .show()
        } catch (e: Exception) {
            // The dialog never appeared: give the slot back so the
            // next resume can offer it again.
            updateDialogShownThisProcess = false
            Log.e(TAG, "Error showing update suggestion: ${e.message}")
        }
    }

    /**
     * Runs the exact 1.8 update-from-host path (AppsRepository
     * .installApk with the package name = install-by-system, keeping
     * data and logins). 1.13 order of operations, deliberately NOT a
     * per-user loop:
     *
     * 1. Re-check which users are still behind.
     * 2. Back up the session of EVERY behind user first. Any backup
     *    returning false (or throwing) aborts the whole update --
     *    nothing is installed on top of an un-backed-up session.
     * 3. Install ONCE (one install updates the shared in-box package;
     *    the old per-user loop re-ran kill-all + backup for every
     *    user). Success is verified by re-reading every behind
     *    user's in-box version afterwards.
     *
     * On any failure the once-per-process check/dialog flags are
     * reset, so the next resume re-checks and offers the update
     * again instead of staying silent until process death.
     * Blocking work, so it runs on its own thread.
     */
    private fun runHostUpdate(activity: Activity, update: HostUpdate) {
        if (updateInProgress) return
        updateInProgress = true
        val appContext = activity.applicationContext
        toast(appContext, "Đang cập nhật ${update.appLabel} trong hộp…")
        Thread {
            var allOk = true
            var backupFailed = false
            try {
                val behindUsers = update.userIds.filter { userId ->
                    val beforeVersion = boxVersionCode(userId, update.packageName)
                    beforeVersion == null || beforeVersion < update.hostVersionCode
                }
                // Mandatory session backup of every behind user BEFORE
                // anything is installed.
                for (userId in behindUsers) {
                    val backedUp = try {
                        com.onebitmonochrome.blacksbbox.data.SessionBackup.backup(
                                appContext, update.packageName, userId,
                                force = true)
                    } catch (e: Exception) {
                        Log.e(TAG, "Pre-update backup threw for user " +
                                "$userId: ${e.message}")
                        false
                    }
                    if (!backedUp) {
                        backupFailed = true
                        allOk = false
                        Log.w(TAG, "Pre-update backup failed for user " +
                                "$userId; aborting in-box update")
                        break
                    }
                }
                if (!backupFailed && behindUsers.isNotEmpty()) {
                    // Result string is posted to this throwaway LiveData;
                    // the version re-read below is the real verdict.
                    AppsRepository().installApk(
                            update.packageName,
                            behindUsers.first(),
                            MutableLiveData<String>()
                    )
                    for (userId in behindUsers) {
                        val nowVersion = boxVersionCode(userId, update.packageName)
                        if (nowVersion == null ||
                                        nowVersion < update.hostVersionCode) {
                            allOk = false
                            Log.w(
                                    TAG,
                                    "Update not confirmed for user $userId: " +
                                            "box=$nowVersion host=${update.hostVersionCode}"
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                allOk = false
                Log.e(TAG, "Error updating from host: ${e.message}")
            } finally {
                updateInProgress = false
                if (allOk) {
                    snoozeToday(appContext, update)
                } else {
                    // Failed (incl. backup abort): allow a fresh check
                    // + dialog on the next resume in this process.
                    updateCheckDoneThisProcess = false
                    updateDialogShownThisProcess = false
                }
            }
            toast(
                    appContext,
                    when {
                        backupFailed ->
                            "Sao lưu phiên chưa xong nên chưa cập nhật " +
                                    "${update.appLabel}, thử lại sau nhé"
                        allOk -> "Đã cập nhật ${update.appLabel} trong hộp"
                        else ->
                            "Cập nhật ${update.appLabel} chưa xong, thử lại sau nhé"
                    }
            )
        }.start()
    }

    private fun toast(context: Context, message: String) {
        mainHandler.post {
            try {
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Log.e(TAG, "Error showing toast: ${e.message}")
            }
        }
    }
}
