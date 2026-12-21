package top.niunaijun.blackbox.fake;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import android.util.Log;
import android.net.Uri;
import android.provider.MediaStore;
import android.content.ContentValues;
import android.database.Cursor;
import java.io.OutputStream;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;

/**
 * Nhan Ban Ao 1.17: single gate for every guest photo-pick launch.
 *
 * 1.16 only rerouted implicit picker intents at Instrumentation time.
 * Facebook Lite's selfie button still did nothing, which means it
 * either (a) checks for a picker handler first
 * (resolveActivity/queryIntentActivities) and gives up when the box
 * answers empty/host, or (b) opens its own internal picker screen by
 * explicit component, which 1.16 explicitly skipped. This router is
 * consulted by the PackageManager proxy (the check), the
 * ActivityManager proxy and the Instrumentation delegate (the launch),
 * so all three see the in-box gallery stub.
 */
public final class PickerIntentRouter {
    public static final String STUB_PKG = "com.onebitmonochrome.blackboxgallery";
    public static final String STUB_ACT = STUB_PKG + ".MainActivity";
    public static final ComponentName STUB_COMPONENT = new ComponentName(STUB_PKG, STUB_ACT);

    private PickerIntentRouter() {
    }

    /**
     * Nhan Ban Ao 1.18 diagnosis (on-device evidence, 15/12): 1.17
     * installed and the Facebook Lite selfie button still did
     * nothing, with NO "Chọn ảnh" toast at all — so either the click
     * never reaches a picker launch, or the toast itself threw
     * before reroute() ran (toast was first, inside the same try).
     * The same day, Ting Ting Ting's photo button showed Facebook's
     * own "allow storage" rationale and then an EMPTY internal
     * gallery, and its camera button was dead too. So 1.18 shows a
     * short diagnostic toast for every Facebook Lite activity
     * launch, picker-handler check, media/camera permission
     * decision and media collection query (row count), throttled
     * per message, posted on the main thread with the HOST context
     * so a guest-context toast failure can neither hide the
     * evidence nor block the reroute. Remove once the root cause
     * is fixed and verified on the real phone.
     */
    private static final Map<String, Long> DIAG_LAST = new ConcurrentHashMap<>();
    private static final Handler DIAG_HANDLER = new Handler(Looper.getMainLooper());
    // 1.29: one priority diag (the media grid summary) owns the
    // toast queue: it cancels whatever is showing, re-shows itself
    // for ~12s, and every ordinary diag is dropped meanwhile.
    private static volatile long DIAG_PRIORITY_UNTIL = 0L;
    private static volatile Toast DIAG_CURRENT = null;

    /**
     * 1.30: append-only diag log file in the HOST app-specific
     * external dir (Android/data/<host>/files/bbx-diag.log), readable
     * over adb/bg_shell without root. Toasts proved unreliable for
     * the grid query (1.29: priority toast never appeared -- the
     * provider process gate/context differs from the guest), so
     * every media query now also lands here, unsampled, capped by
     * rotation at ~512KB. Diag only; remove with the toasts.
     */
    private static final Object DIAG_FILE_LOCK = new Object();

    // 1.36: on-device evidence 21/12: bbx-diag.log in
    // Android/data/<host>/files stayed at the 1.30 stamp (32 lines,
    // 17:17) through 1.31-1.35 -- grid diag lines never landed in
    // the file Termux/SAF reads, so every candidate-dir append in
    // the host/grid process is either redirected by the box IO
    // rules to a virtual path or failing silently. diagFile now
    // ALSO (a) mirrors every line to logcat tag bbx-diag, and
    // (b) appends via MediaStore Downloads, which the system
    // media provider writes to the REAL Download/bbx-diag.log
    // regardless of in-process IO redirection -- readable from
    // Termux storage/downloads and any file manager. Candidate
    // dirs stay as before. Write outcomes are counted and the
    // last error kept, so a grid summary toast can prove which
    // channel worked.
    private static volatile int DIAG_WRITE_OK = 0;
    private static volatile int DIAG_WRITE_FAIL = 0;
    private static volatile String DIAG_LAST_ERROR = "-";

    public static String diagFileStatus() {
        return "ok=" + DIAG_WRITE_OK + " fail=" + DIAG_WRITE_FAIL
                + " err=" + DIAG_LAST_ERROR;
    }

    public static void diagFile(String line) {
        String stamp = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date());
        String full = stamp + " " + line;
        try {
            Log.i("bbx-diag", full);
        } catch (Throwable ignored) {
        }
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        java.util.List<File> candidates = new java.util.ArrayList<>();
        try {
            candidates.add(new File(android.os.Environment
                    .getExternalStorageDirectory(),
                    "Android/data/" + BlackBoxCore.getHostPkg() + "/files"));
        } catch (Throwable ignored) {
        }
        try {
            candidates.add(android.os.Environment
                    .getExternalStoragePublicDirectory(
                            android.os.Environment.DIRECTORY_DOWNLOADS));
        } catch (Throwable ignored) {
        }
        try {
            Context ctx = BlackBoxCore.getContext();
            if (ctx != null) {
                File[] exts = ctx.getExternalFilesDirs(null);
                if (exts != null) {
                    for (File ext : exts) if (ext != null) candidates.add(ext);
                }
                File internal = ctx.getFilesDir();
                if (internal != null) candidates.add(internal);
            }
        } catch (Throwable ignored) {
        }
        synchronized (DIAG_FILE_LOCK) {
            for (File dir : candidates) {
                try {
                    if (dir == null) continue;
                    String key = dir.getCanonicalPath();
                    if (!seen.add(key)) continue;
                    if (!dir.isDirectory() && !dir.mkdirs()) {
                        DIAG_WRITE_FAIL++;
                        DIAG_LAST_ERROR = "mkdirs " + key;
                        continue;
                    }
                    File file = new File(dir, "bbx-diag.log");
                    if (file.length() > 512 * 1024) {
                        File old = new File(dir, "bbx-diag.log.old");
                        //noinspection ResultOfMethodCallIgnored
                        old.delete();
                        //noinspection ResultOfMethodCallIgnored
                        file.renameTo(old);
                    }
                    try (FileWriter writer = new FileWriter(file, true)) {
                        writer.write(full + "\n");
                        writer.flush();
                    }
                    DIAG_WRITE_OK++;
                } catch (Throwable t) {
                    DIAG_WRITE_FAIL++;
                    DIAG_LAST_ERROR = t.getClass().getSimpleName()
                            + " " + dir + " " + t.getMessage();
                }
            }
            // MediaStore Downloads channel (API 29+): system writes
            // the real file, bypassing in-process IO redirection.
            try {
                Context ctx = BlackBoxCore.getContext();
                if (ctx != null
                        && android.os.Build.VERSION.SDK_INT >= 29) {
                    Uri collection = MediaStore.Downloads
                            .getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                    Uri uri = null;
                    try (Cursor c = ctx.getContentResolver().query(
                            collection, new String[]{MediaStore.MediaColumns._ID},
                            MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                            new String[]{"bbx-diag.log"}, null)) {
                        if (c != null && c.moveToFirst()) {
                            uri = android.content.ContentUris
                                    .withAppendedId(collection, c.getLong(0));
                        }
                    }
                    if (uri == null) {
                        ContentValues values = new ContentValues();
                        values.put(MediaStore.MediaColumns.DISPLAY_NAME,
                                "bbx-diag.log");
                        values.put(MediaStore.MediaColumns.MIME_TYPE,
                                "text/plain");
                        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                                android.os.Environment.DIRECTORY_DOWNLOADS);
                        uri = ctx.getContentResolver().insert(collection, values);
                    }
                    if (uri != null) {
                        try (OutputStream out = ctx.getContentResolver()
                                .openOutputStream(uri, "wa")) {
                            if (out != null) {
                                out.write((full + "\n")
                                        .getBytes("UTF-8"));
                                out.flush();
                                DIAG_WRITE_OK++;
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                DIAG_WRITE_FAIL++;
                DIAG_LAST_ERROR = "mediastore "
                        + t.getClass().getSimpleName() + " " + t.getMessage();
            }
        }
    }

    public static boolean isDiagGuest() {
        try {
            String pkg = BActivityThread.getAppPackageName();
            return "com.facebook.lite".equals(pkg) || "com.facebook.katana".equals(pkg);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void diag(String message) {
        // 1.26: diag toasts back ON for FB guests only (isDiagGuest
        // gates callers): 1.25 on-device Photo -> Allow -> album list
        // with real thumbnails but a completely white/empty grid, and
        // the rationale dialog returns on the next Photo tap. Logcat
        // is flooded (last-2000-lines window), so the toast row-count
        // / selection evidence is the only readable channel. Remove
        // once the grid shows selectable photos on the real phone.
        // 1.29: permission/open-file/filter chatter flooded the
        // toast queue in 1.27/1.28 and buried the grid summary --
        // grant already proven granted [0,0,0], drop these for good.
        if (message == null
                || message.contains("Xin quyền")
                || message.contains("REQUEST_PERMISSIONS")
                || message.contains("permissioncontroller")
                || message.startsWith("Mở file ảnh")
                || message.startsWith("Ảnh lọc bị chặn")
                || message.startsWith("AM mở")) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            if (now < DIAG_PRIORITY_UNTIL) return;
            Long last = DIAG_LAST.get(message);
            if (last != null && now - last < 4000L) return;
            DIAG_LAST.put(message, now);
            DIAG_HANDLER.post(() -> {
                // 1.27: toast with the GUEST activity context so it
                // renders on the virtual display where the test
                // screenshot can read it; host-context toasts land on
                // the main display and were invisible in 1.26 evidence
                // (grid still white, no diag readable).
                Context ctx = guestActivityContext();
                if (ctx == null) {
                    try {
                        ctx = BActivityThread.getApplication();
                    } catch (Throwable ignored) {
                    }
                }
                if (ctx == null) {
                    ctx = BlackBoxCore.getContext();
                }
                try {
                    if (ctx != null) {
                        DIAG_CURRENT = Toast.makeText(ctx, message, Toast.LENGTH_LONG);
                        DIAG_CURRENT.show();
                    }
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /**
     * 1.29: grid summary toast. Cancels the toast currently on
     * screen, blocks ordinary diag for 12s, and re-shows at
     * 0/4/8s so one screenshot in that window always reads it.
     */
    public static void diagPriority(String message) {
        try {
            long now = System.currentTimeMillis();
            Long last = DIAG_LAST.get(message);
            if (last != null && now - last < 4000L) return;
            DIAG_LAST.put(message, now);
            DIAG_PRIORITY_UNTIL = now + 12000L;
            for (long delay : new long[]{0L, 4000L, 8000L}) {
                DIAG_HANDLER.postDelayed(() -> {
                    Context ctx = guestActivityContext();
                    if (ctx == null) {
                        try {
                            ctx = BActivityThread.getApplication();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (ctx == null) {
                        ctx = BlackBoxCore.getContext();
                    }
                    try {
                        if (DIAG_CURRENT != null) DIAG_CURRENT.cancel();
                        if (ctx != null) {
                            DIAG_CURRENT = Toast.makeText(ctx, message, Toast.LENGTH_LONG);
                            DIAG_CURRENT.show();
                        }
                    } catch (Throwable ignored) {
                    }
                }, delay);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Current guest activity via ActivityThread.mActivities reflection. */
    private static Context guestActivityContext() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object at = atClass.getMethod("currentActivityThread").invoke(null);
            java.lang.reflect.Field field = atClass.getDeclaredField("mActivities");
            field.setAccessible(true);
            Object map = field.get(at);
            if (map instanceof Map) {
                for (Object record : ((Map<?, ?>) map).values()) {
                    if (record == null) {
                        continue;
                    }
                    java.lang.reflect.Field actField =
                            record.getClass().getDeclaredField("activity");
                    actField.setAccessible(true);
                    Object activity = actField.get(record);
                    if (activity instanceof Context) {
                        return (Context) activity;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static String shortIntent(Intent intent) {
        if (intent == null) return "null";
        String action = intent.getAction();
        if (action != null) {
            int dot = action.lastIndexOf('.');
            if (dot >= 0) action = action.substring(dot + 1);
        }
        ComponentName comp = intent.getComponent();
        String compText = comp == null ? "-"
                : comp.getPackageName() + "/" + comp.getClassName().substring(
                        comp.getClassName().lastIndexOf('.') + 1);
        return action + " comp=" + compText + " type=" + intent.getType()
                + " pkg=" + intent.getPackage();
    }

    public static boolean isPickerAction(String action) {
        return Intent.ACTION_GET_CONTENT.equals(action)
                || Intent.ACTION_OPEN_DOCUMENT.equals(action)
                || Intent.ACTION_PICK.equals(action)
                || "android.provider.action.PICK_IMAGES".equals(action)
                || "android.intent.action.PICK_IMAGES".equals(action)
                || "android.media.action.IMAGE_CAPTURE".equals(action)
                || "android.media.action.VIDEO_CAPTURE".equals(action)
                || "android.media.action.STILL_IMAGE_CAMERA".equals(action);
    }

    /** Unwrap chooser / selector to the intent that really picks. */
    public static Intent effectiveIntent(Intent intent) {
        if (intent == null) return null;
        if (Intent.ACTION_CHOOSER.equals(intent.getAction())) {
            Intent inner = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (inner != null) return inner;
        }
        if (intent.getSelector() != null) return intent.getSelector();
        return intent;
    }

    private static boolean looksLikePickerComponent(ComponentName comp) {
        if (comp == null) return false;
        String pkg = comp.getPackageName().toLowerCase(Locale.US);
        if (pkg.contains("documentsui") || pkg.contains("mediaprovider")
                || pkg.endsWith(".gallery") || pkg.contains("photopicker")
                || pkg.equals("com.google.android.apps.photos")
                || pkg.equals("com.android.camera") || pkg.contains(".camera2")) {
            return true;
        }
        String cls = comp.getClassName().toLowerCase(Locale.US);
        return cls.contains("mediapicker") || cls.contains("photopicker")
                || cls.contains("imagepicker") || cls.contains("gallerypicker")
                || cls.contains("pickphoto") || cls.contains("pickmedia")
                || cls.contains("pickimage") || cls.contains("photomedia")
                || cls.contains("selfie") || cls.contains("cameracapture");
    }

    public static boolean isPickerIntent(Intent intent) {
        Intent eff = effectiveIntent(intent);
        if (eff == null) return false;
        if (STUB_PKG.equals(eff.getPackage())
                || (eff.getComponent() != null && STUB_PKG.equals(eff.getComponent().getPackageName()))) {
            return false; // already the stub; never reroute it onto itself
        }
        ComponentName comp = eff.getComponent();
        if (comp != null) {
            try {
                if (comp.getPackageName().equals(BActivityThread.getAppPackageName())) {
                    return false; // guest's own screen (FB selfie/camera): never hijack
                }
            } catch (Throwable ignored) {
            }
        }
        if (isPickerAction(eff.getAction())) return true;
        // Explicit internal picker screen (no picker action): only when
        // the target class/package is unmistakably a picker, so normal
        // in-app navigation is never hijacked.
        return looksLikePickerComponent(eff.getComponent());
    }

    /**
     * Rewrite a picker launch onto the stub, keeping type/extras so the
     * stub knows what to return. Returns true when rewritten.
     */
    public static boolean reroute(Intent intent) {
        if (!isPickerIntent(intent)) return false;
        Intent eff = effectiveIntent(intent);
        String type = eff.getType();
        if (eff != intent) {
            intent.setAction(eff.getAction());
            if (eff.getExtras() != null) intent.putExtras(eff.getExtras());
            intent.setSelector(null);
        }
        // Normalize for the stub: an explicit internal picker screen
        // often carries no action (or MAIN), and the stub decides
        // picker-vs-preview from the action — without this it would
        // open a preview and never return the picked image.
        if (!isPickerAction(intent.getAction())) {
            intent.setAction(Intent.ACTION_GET_CONTENT);
        }
        intent.setType(type != null ? type : "image/*");
        intent.setPackage(null);
        intent.setComponent(STUB_COMPONENT);
        // 1.23: flags that break result delivery through the box
        intent.removeFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                | Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return true;
    }

    /**
     * ResolveInfo a guest sees when it checks for a picker handler.
     * Uses the real stub ActivityInfo when installed in that space;
     * synthesizes one otherwise so the check still passes and the
     * launch gate (which reroutes to the same component) can run.
     */
    public static ResolveInfo stubResolveInfo(int userId) {
        ResolveInfo ri = new ResolveInfo();
        ri.priority = 100;
        ri.preferredOrder = 0;
        ri.isDefault = true;
        ActivityInfo ai = null;
        try {
            ai = BlackBoxCore.getBPackageManager()
                    .getActivityInfo(STUB_COMPONENT, 0, userId);
        } catch (Throwable ignored) {
        }
        if (ai == null) {
            ai = new ActivityInfo();
            ai.packageName = STUB_PKG;
            ai.name = STUB_ACT;
            ai.exported = true;
            ai.enabled = true;
            ApplicationInfo app = new ApplicationInfo();
            app.packageName = STUB_PKG;
            app.enabled = true;
            ai.applicationInfo = app;
        }
        ri.activityInfo = ai;
        return ri;
    }
}
