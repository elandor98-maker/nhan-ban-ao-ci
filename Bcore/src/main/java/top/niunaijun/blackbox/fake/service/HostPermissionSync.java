package top.niunaijun.blackbox.fake.service;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.StartActivityCompat;

/**
 * Nhan Ban Ao 1.8: single source of truth for guest permission state.
 *
 * A guest app runs inside the host process/uid, so every real data access
 * (MediaStore, camera, mic, ...) is performed with the HOST's permissions.
 * The guest must therefore see exactly the host's permission state: granted
 * iff the host is granted, never blanket-granted and never denied just
 * because the guest package name / virtual uid is unknown to the system.
 *
 * Root cause this fixes (diagnosed on device, Android 16): the media/storage
 * fake-grants lived in IPackageManagerProxy.checkPermission and
 * IActivityManagerProxy.checkPermission, but on Android 11+ the checks a
 * guest actually makes (PackageManager.checkPermission,
 * Context.checkSelfPermission via PermissionManager) go through the
 * "permissionmgr" service (IPermissionManager), which had NO checkPermission
 * / checkUidPermission hook at all. The raw call reached the system with the
 * guest package name (com.facebook.katana) / virtual uid, which the system
 * does not know, so it answered DENIED even though the host already held
 * READ_MEDIA_IMAGES / READ_MEDIA_VIDEO / CAMERA /
 * READ_MEDIA_VISUAL_USER_SELECTED. Facebook then showed its own
 * "allow photo access" screen, and tapping it did nothing visible
 * (denied + shouldShowRequestPermissionRationale=false reads as
 * "permanently denied" to the guest).
 */
final class HostPermissionSync {
    static final String TAG = "HostPermissionSync";

    // Permissions whose guest-visible state is resolved from the host state
    // here (with legacy<->granular media mapping below). Every other
    // permission is synced by rewriting the guest package/uid to the host
    // package/uid and forwarding to the real service, so SMS/contacts/
    // location/etc. are also host-real, never blanket-granted.
    private static final String[] SYNCED_PERMISSIONS = {
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_AUDIO",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
            "android.permission.READ_MEDIA_IMAGES_USER_SELECTED",
            "android.permission.READ_MEDIA_VIDEO_USER_SELECTED",
            "android.permission.READ_MEDIA_AUDIO_USER_SELECTED",
            "android.permission.READ_MEDIA_AURAL_USER_SELECTED",
            "android.permission.READ_MEDIA_VISUAL",
            "android.permission.READ_MEDIA_AURAL",
            "android.permission.ACCESS_MEDIA_LOCATION",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.CAMERA",
            "android.permission.RECORD_AUDIO",
    };

    private HostPermissionSync() {
    }

    static boolean isSyncedPermission(String permission) {
        if (permission == null) {
            return false;
        }
        for (String p : SYNCED_PERMISSIONS) {
            if (p.equals(permission)) {
                return true;
            }
        }
        return false;
    }

    static boolean isMediaOrCameraPermission(String permission) {
        return permission != null
                && (permission.contains("READ_MEDIA")
                || permission.contains("EXTERNAL_STORAGE")
                || permission.equals("android.permission.CAMERA")
                || permission.equals("android.permission.ACCESS_MEDIA_LOCATION"));
    }

    // ------------------------------------------------------------------
    // Host state query (bypasses our own hooks via a re-entrancy guard)
    // ------------------------------------------------------------------

    private static final ThreadLocal<Boolean> sQueryingHost = new ThreadLocal<>();

    /** True while this thread is querying the real host state; hooks must forward raw. */
    static boolean isQueryingHost() {
        return Boolean.TRUE.equals(sQueryingHost.get());
    }

    private static final long CACHE_TTL_MS = 1000L;
    private static final Map<String, long[]> sHostCache = new HashMap<>();

    /**
     * Real host grant state for one permission, including the legacy
     * storage <-> granular media equivalence: the host (targetSdk 28) may
     * hold READ_EXTERNAL_STORAGE while a modern guest asks for
     * READ_MEDIA_IMAGES, or hold READ_MEDIA_IMAGES while a legacy guest
     * asks for READ_EXTERNAL_STORAGE / WRITE_EXTERNAL_STORAGE. The actual
     * MediaStore access runs as the host either way, so both directions
     * must read as granted. Partial-access (USER_SELECTED) is satisfied by
     * full access, mirroring the system.
     */
    static boolean hostHasPermission(String permission) {
        if (permission == null) {
            return false;
        }
        if (hostHasPermissionDirect(permission)) {
            return true;
        }
        switch (permission) {
            case "android.permission.READ_MEDIA_IMAGES":
                return hostHasPermissionDirect("android.permission.READ_EXTERNAL_STORAGE")
                        || hostHasPermissionDirect("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
                        || hostHasPermissionDirect("android.permission.READ_MEDIA_IMAGES_USER_SELECTED");
            case "android.permission.READ_MEDIA_VIDEO":
                return hostHasPermissionDirect("android.permission.READ_EXTERNAL_STORAGE")
                        || hostHasPermissionDirect("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
                        || hostHasPermissionDirect("android.permission.READ_MEDIA_VIDEO_USER_SELECTED");
            case "android.permission.READ_MEDIA_AUDIO":
            case "android.permission.READ_MEDIA_VISUAL":
            case "android.permission.READ_MEDIA_AURAL":
                return hostHasPermissionDirect("android.permission.READ_EXTERNAL_STORAGE");
            case "android.permission.READ_EXTERNAL_STORAGE":
            case "android.permission.WRITE_EXTERNAL_STORAGE":
                // Scoped storage: saving/reading media as the host needs no
                // legacy write grant on Android 10+; media read is enough.
                // 1.32: partial-access grants count too. On device the
                // host (targetSdk 28) holds READ_MEDIA_VISUAL_USER_SELECTED
                // (pm grant) but neither READ_MEDIA_IMAGES nor legacy
                // READ_EXTERNAL_STORAGE, so FB Lite's legacy storage check
                // answered DENIED: its "allow storage" rationale re-showed
                // every Photo tap and the grid stayed empty even though
                // the request callback delivered granted [0,0,0] and the
                // media query returned 31 rows. The provider serves the
                // real library as the host either way, so any media-read
                // grant the host holds satisfies the legacy check.
                return hostHasPermissionDirect("android.permission.READ_MEDIA_IMAGES")
                        || hostHasPermissionDirect("android.permission.READ_MEDIA_VIDEO")
                        || hostHasPermissionDirect("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
                        || hostHasPermissionDirect("android.permission.READ_MEDIA_IMAGES_USER_SELECTED")
                        || hostHasPermissionDirect("android.permission.READ_MEDIA_VIDEO_USER_SELECTED")
                        || hostHasPermissionDirect("android.permission.READ_EXTERNAL_STORAGE");
            case "android.permission.READ_MEDIA_VISUAL_USER_SELECTED":
                return hostHasPermissionDirect("android.permission.READ_MEDIA_IMAGES")
                        || hostHasPermissionDirect("android.permission.READ_MEDIA_VIDEO");
            case "android.permission.READ_MEDIA_IMAGES_USER_SELECTED":
                return hostHasPermissionDirect("android.permission.READ_MEDIA_IMAGES");
            case "android.permission.READ_MEDIA_VIDEO_USER_SELECTED":
                return hostHasPermissionDirect("android.permission.READ_MEDIA_VIDEO");
            case "android.permission.READ_MEDIA_AUDIO_USER_SELECTED":
            case "android.permission.READ_MEDIA_AURAL_USER_SELECTED":
                return hostHasPermissionDirect("android.permission.READ_MEDIA_AUDIO");
            case "android.permission.ACCESS_MEDIA_LOCATION":
                // Provider redacts location metadata anyway; core media
                // grant is enough, never block the photo flow on this.
                return hostHasPermissionDirect("android.permission.READ_MEDIA_IMAGES")
                        || hostHasPermissionDirect("android.permission.READ_MEDIA_VIDEO")
                        || hostHasPermissionDirect("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
                        || hostHasPermissionDirect("android.permission.READ_EXTERNAL_STORAGE");
            default:
                return false;
        }
    }

    private static boolean hostHasPermissionDirect(String permission) {
        long now = System.currentTimeMillis();
        synchronized (sHostCache) {
            long[] cached = sHostCache.get(permission);
            if (cached != null && now - cached[1] < CACHE_TTL_MS) {
                return cached[0] != 0;
            }
        }
        boolean granted = false;
        Boolean previous = sQueryingHost.get();
        sQueryingHost.set(Boolean.TRUE);
        try {
            Context context = BlackBoxCore.getContext();
            if (context != null) {
                // PackageManager.checkPermission(perm, hostPkg) reaches the
                // real permissionmgr service because our hooks forward raw
                // while isQueryingHost() is set on this thread.
                granted = context.getPackageManager()
                        .checkPermission(permission, BlackBoxCore.getHostPkg())
                        == PackageManager.PERMISSION_GRANTED;
            }
        } catch (Throwable t) {
            Slog.w(TAG, "host permission query failed for " + permission, t);
        } finally {
            if (previous == null) {
                sQueryingHost.remove();
            } else {
                sQueryingHost.set(previous);
            }
        }
        synchronized (sHostCache) {
            sHostCache.put(permission, new long[]{granted ? 1 : 0, now});
        }
        return granted;
    }

    // ------------------------------------------------------------------
    // Guest identity
    // ------------------------------------------------------------------

    private static final Map<String, long[]> sGuestCache = new HashMap<>();

    static boolean isGuestPackage(String packageName) {
        if (packageName == null || packageName.equals(BlackBoxCore.getHostPkg())) {
            return false;
        }
        try {
            if (packageName.equals(BActivityThread.getAppPackageName())) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        long now = System.currentTimeMillis();
        synchronized (sGuestCache) {
            long[] cached = sGuestCache.get(packageName);
            if (cached != null && now - cached[1] < 5000L) {
                return cached[0] != 0;
            }
        }
        boolean guest = false;
        try {
            guest = BlackBoxCore.get().isInstalled(packageName, BlackBoxCore.getUserId());
        } catch (Throwable ignored) {
        }
        synchronized (sGuestCache) {
            sGuestCache.put(packageName, new long[]{guest ? 1 : 0, now});
        }
        return guest;
    }

    static boolean isGuestOrHostUid(int uid) {
        if (uid == BlackBoxCore.getHostUid()) {
            return true;
        }
        try {
            return uid == BActivityThread.getBUid();
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Decision + logging
    // ------------------------------------------------------------------

    private static final Map<String, Long> sLastLogAt = new HashMap<>();

    /**
     * Resolve a synced permission for a guest caller.
     *
     * @return PERMISSION_GRANTED / PERMISSION_DENIED mirroring the host, or
     *         null when this permission is not synced here and the caller
     *         should forward (rewritten to the host identity).
     */
    static Integer resolveSyncedPermission(String permission, String source) {
        if (isGuestGrantedPermission(permission)) {
            // 1.23: same answer on every check path (packagemgr,
            // permissionmgr, activitymgr) as in the request callback,
            // else FB rechecks, sees DENIED, and loops/dead-ends.
            return PackageManager.PERMISSION_GRANTED;
        }
        if (!isSyncedPermission(permission)) {
            return null;
        }
        boolean granted = hostHasPermission(permission);
        if (isMediaOrCameraPermission(permission)) {
            // Slog.d is compiled off in release; Slog.w stays visible so the
            // decision is traceable in logcat on the real device. Throttled
            // per permission so a guest polling in a loop cannot flood logd.
            long now = System.currentTimeMillis();
            boolean log;
            synchronized (sLastLogAt) {
                Long last = sLastLogAt.get(permission);
                log = last == null || now - last >= 5000L;
                if (log) {
                    sLastLogAt.put(permission, now);
                }
            }
            if (log) {
                Slog.w(TAG, source + " " + permission + " -> "
                        + (granted ? "GRANTED" : "DENIED")
                        + " (host " + BlackBoxCore.getHostPkg() + " state)");
                // 1.31: file-log the decision (throttled like the
                // logcat line) -- FB re-shows its storage rationale
                // every Photo tap despite granted [0,0,0] callback,
                // so the next test must read which check path
                // answers what.
                top.niunaijun.blackbox.fake.PickerIntentRouter.diagFile(
                        "perm " + source + " " + permission + " -> "
                        + (granted ? "GRANTED" : "DENIED"));
                // 1.18 diagnosis: Facebook Lite showed its own
                // "allow storage" rationale and a dead camera button
                // on the real phone even though the host holds
                // CAMERA + READ_MEDIA_IMAGES, so show each decision.
            }
            // 1.19: diag outside the log throttle — 1.18 showed no
            // permission toast on the selfie tap, but the decision
            // may have been throttled from an earlier check.
            if (top.niunaijun.blackbox.fake.PickerIntentRouter.isDiagGuest()) {
                String shortPerm = permission.substring(
                        permission.lastIndexOf('.') + 1);
                top.niunaijun.blackbox.fake.PickerIntentRouter.diag(
                        "Quyền " + shortPerm + ": "
                                + (granted ? "CHO" : "TỪ CHỐI"));
            }
        }
        return granted ? PackageManager.PERMISSION_GRANTED
                : PackageManager.PERMISSION_DENIED;
    }

    // ------------------------------------------------------------------
    // requestPermissions flow
    // ------------------------------------------------------------------

    /**
     * Intercept a guest Activity.requestPermissions() launch
     * (ACTION_REQUEST_PERMISSIONS intent to the permission controller).
     *
     * If the host already holds every requested permission, the system
     * dialog would finish instantly and its result is easily lost on the
     * way back through the container (the diagnosed "tap does nothing"
     * symptom), so deliver onRequestPermissionsResult(granted) directly to
     * the requesting guest activity, asynchronously like the real flow.
     * If the host is missing any permission, return null so the caller
     * forwards the launch: the real system dialog then asks for the host
     * package (callingPackage is rewritten to the host by the startActivity
     * hook), which is the only identity that can actually be granted.
     *
     * @return START_SUCCESS (0) when handled, null to forward the launch.
     */
    static Integer tryHandleRequestPermissionsStart(Object[] args) {
        try {
            if (args == null) {
                return null;
            }
            Intent intent = StartActivityCompat.getIntent(args);
            if (intent == null) {
                for (Object arg : args) {
                    if (arg instanceof Intent) {
                        intent = (Intent) arg;
                        break;
                    }
                }
            }
            // Two permission-request shapes reach startActivity:
            // 1. Framework Activity.requestPermissions():
            //    PackageManager.ACTION_REQUEST_PERMISSIONS (@hide literal)
            //    + EXTRA_REQUEST_PERMISSIONS_NAMES, resultWho is
            //    "@android:requestPermissions:<code>".
            // 2. AndroidX ActivityResultContracts.RequestMultiplePermissions:
            //    "androidx.activity.result.contract.action.REQUEST_PERMISSIONS"
            //    + "androidx.activity.result.contract.extra.PERMISSIONS",
            //    result delivered via onActivityResult to the registry.
            // 1.18-1.21 only handled shape 1, so an AndroidX request fell
            // through to the system dialog and its result was lost.
            boolean frameworkRequest = intent != null
                    && "android.content.pm.action.REQUEST_PERMISSIONS"
                            .equals(intent.getAction());
            boolean androidxRequest = intent != null
                    && "androidx.activity.result.contract.action.REQUEST_PERMISSIONS"
                            .equals(intent.getAction());
            if (!frameworkRequest && !androidxRequest) {
                return null;
            }
            String[] permissions = intent.getStringArrayExtra(frameworkRequest
                    ? "android.content.pm.extra.REQUEST_PERMISSIONS_NAMES"
                    : "androidx.activity.result.contract.extra.PERMISSIONS");
            if (permissions == null || permissions.length == 0) {
                return null;
            }
            // Parse by the known startActivity signature indices.
            // The old type-scan required a non-null resultWho String
            // before it would accept the requestCode Integer, so a
            // null resultWho silently forwarded the launch.
            IBinder resultTo = StartActivityCompat.getResultTo(args);
            String resultWho = StartActivityCompat.getResultWho(args);
            int requestCode = StartActivityCompat.getRequestCode(args);
            if (resultTo == null || requestCode < 0) {
                Slog.w(TAG, "requestPermissions launch without result linkage, forwarding");
                diagTryHandle("thiếu resultTo/code", permissions);
                return null;
            }
            int[] grantResults = new int[permissions.length];
            for (int i = 0; i < permissions.length; i++) {
                // 1.20: POST_NOTIFICATIONS / MIUI / audio-setting
                // permissions read as GRANTED to the guest in
                // checkPermission (host targetSdk 28 cannot hold
                // them as runtime grants), so the request flow must
                // agree — 1.19 on-device: Facebook Lite requested
                // POST_NOTIFICATIONS, host "missing" forwarded the
                // launch to the system dialog and the result was
                // lost through the container.
                boolean granted = isSyncedPermission(permissions[i])
                        ? hostHasPermission(permissions[i])
                        : isGuestGrantedPermission(permissions[i])
                                || hostHasPermissionDirect(permissions[i]);
                grantResults[i] = granted ? PackageManager.PERMISSION_GRANTED
                        : PackageManager.PERMISSION_DENIED;
                if (!granted && isCorePermission(permissions[i])) {
                    Slog.w(TAG, "requestPermissions: host missing core " + permissions[i]
                            + ", forwarding to system dialog for host package");
                    diagTryHandle("host thiếu " + permissions[i], permissions);
                    return null;
                }
                // 1.23: a non-core denial (ACCESS_MEDIA_LOCATION,
                // USER_SELECTED variants, mic bundled with camera, ...)
                // must not forward the whole bundle to the system
                // dialog, whose result is lost through the box. Deliver
                // the mixed per-permission result directly instead.
            }
            Activity activity = null;
            try {
                activity = BActivityThread.getActivityByToken(resultTo);
            } catch (Throwable ignored) {
            }
            if (activity == null) {
                Slog.w(TAG, "requestPermissions: requesting activity not found, forwarding");
                diagTryHandle("không thấy activity xin quyền", permissions);
                return null;
            }
            final Activity target = activity;
            final int code = requestCode;
            final String who = resultWho;
            final boolean framework = frameworkRequest;
            final String[] names = permissions.clone();
            final int[] results = grantResults.clone();
            Slog.w(TAG, "requestPermissions: host already granted "
                    + java.util.Arrays.toString(names)
                    + ", delivering granted callback to guest activity");
            if (top.niunaijun.blackbox.fake.PickerIntentRouter.isDiagGuest()) {
                top.niunaijun.blackbox.fake.PickerIntentRouter.diag(
                        "Xin quyền giao kết quả: "
                                + java.util.Arrays.toString(names)
                                + " -> " + java.util.Arrays.toString(results));
            }
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    deliverPermissionResult(target, who, code, names, results,
                            framework);
                } catch (Throwable t) {
                    Slog.w(TAG, "delivering permission result failed", t);
                }
            });
            return 0; // ActivityManager.START_SUCCESS
        } catch (Throwable t) {
            Slog.w(TAG, "tryHandleRequestPermissionsStart failed, forwarding", t);
            diagTryHandle("lỗi " + t.getClass().getSimpleName(), null);
            return null;
        }
    }

    /**
     * Deliver a granted permission result exactly like the system does.
     *
     * ROOT CAUSE of the 1.18-1.21 dead photo button: the old code called
     * target.onRequestPermissionsResult(...) directly. Framework
     * Activity.requestPermissions() sets the private
     * mHasCurrentPermissionsRequest flag before launching, and only
     * Activity.dispatchRequestPermissionsResult() (reached via
     * dispatchActivityResult with the "@android:requestPermissions:"
     * who) clears it. Bypassing dispatch left the flag set forever, so
     * every LATER requestPermissions() call (storage/camera on the
     * selfie/photo button, after an earlier POST_NOTIFICATIONS request)
     * immediately returned empty permissions/grantResults — Facebook
     * read that as an interrupted request and the button did nothing.
     *
     * dispatchActivityResult also routes fragment whos and the AndroidX
     * ActivityResultRegistry who to onActivityResult, which is how the
     * AndroidX contract receives its result.
     */
    private static void deliverPermissionResult(Activity target, String who,
                                                int code, String[] names,
                                                int[] results,
                                                boolean frameworkRequest) {
        Intent data = new Intent();
        if (frameworkRequest) {
            data.putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES",
                    names);
            data.putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS",
                    results);
        } else {
            data.putExtra("androidx.activity.result.contract.extra.PERMISSIONS",
                    names);
            data.putExtra(
                    "androidx.activity.result.contract.extra.PERMISSION_GRANT_RESULTS",
                    results);
        }
        try {
            Method dispatch = Activity.class.getDeclaredMethod(
                    "dispatchActivityResult", String.class, int.class,
                    int.class, Intent.class);
            dispatch.setAccessible(true);
            dispatch.invoke(target, who, code, Activity.RESULT_OK, data);
            return;
        } catch (Throwable t) {
            Slog.w(TAG, "dispatchActivityResult unavailable, falling back", t);
        }
        // Fallback (dispatch hidden on some OEM build): clear the stuck
        // flag by hand, then call the public callback.
        try {
            java.lang.reflect.Field flag = Activity.class.getDeclaredField(
                    "mHasCurrentPermissionsRequest");
            flag.setAccessible(true);
            flag.setBoolean(target, false);
        } catch (Throwable ignored) {
        }
        if (frameworkRequest) {
            target.onRequestPermissionsResult(code, names, results);
        } else {
            try {
                Method onResult = Activity.class.getDeclaredMethod(
                        "onActivityResult", int.class, int.class, Intent.class);
                onResult.setAccessible(true);
                onResult.invoke(target, code, Activity.RESULT_OK, data);
            } catch (Throwable t) {
                Slog.w(TAG, "fallback onActivityResult failed", t);
            }
        }
    }

    /** Permissions worth a real system dialog when the host lacks them. */
    private static boolean isCorePermission(String permission) {
        return "android.permission.CAMERA".equals(permission)
                || "android.permission.READ_MEDIA_IMAGES".equals(permission)
                || "android.permission.READ_MEDIA_VIDEO".equals(permission)
                || "android.permission.READ_EXTERNAL_STORAGE".equals(permission);
    }

    /** Permissions checkPermission always reports granted to guests. */
    static boolean isGuestGrantedPermission(String permission) {
        return permission != null
                && (permission.equals("android.permission.POST_NOTIFICATIONS")
                || permission.startsWith("miui.permission.")
                || permission.equals("android.permission.MODIFY_AUDIO_SETTINGS")
                || permission.startsWith("android.permission.FOREGROUND_SERVICE"));
    }

    private static void diagTryHandle(String reason, String[] permissions) {
        if (top.niunaijun.blackbox.fake.PickerIntentRouter.isDiagGuest()) {
            top.niunaijun.blackbox.fake.PickerIntentRouter.diag(
                    "Xin quyền không chặn: " + reason + " | "
                            + java.util.Arrays.toString(permissions));
        }
    }
}
