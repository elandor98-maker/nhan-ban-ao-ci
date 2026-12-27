package top.niunaijun.blackbox.fake;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ResolveInfo;
import android.util.Log;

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
    // 1.39 (anh chot 27/12): NO diagnostic toast on UI ever again.
    // Diag goes only to logcat + ONE internal file per process with a
    // unique name (filesDir/diag/bbx-diag-<stamp>-<pid>.log), written
    // async on a single background thread so grid/launch/media paths
    // never block on IO. No MediaStore, no external dirs: the old
    // multi-dir + MediaStore Downloads appends collided on the shared
    // bbx-diag.log name and surfaced "mediastore ..." errors in the
    // long grid toast.
    private static final java.util.concurrent.ExecutorService DIAG_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "bbx-diag");
                t.setDaemon(true);
                return t;
            });
    private static volatile File DIAG_FILE = null;
    private static volatile int DIAG_WRITE_OK = 0;
    private static volatile int DIAG_WRITE_FAIL = 0;
    private static volatile String DIAG_LAST_ERROR = "-";

    public static String diagFileStatus() {
        return "ok=" + DIAG_WRITE_OK + " fail=" + DIAG_WRITE_FAIL
                + " err=" + DIAG_LAST_ERROR
                + " file=" + (DIAG_FILE == null ? "-" : DIAG_FILE.getName());
    }

    private static File diagFileInternal() {
        File f = DIAG_FILE;
        if (f != null) return f;
        synchronized (PickerIntentRouter.class) {
            if (DIAG_FILE != null) return DIAG_FILE;
            try {
                Context ctx = BlackBoxCore.getContext();
                if (ctx == null) return null;
                File dir = new File(ctx.getFilesDir(), "diag");
                if (!dir.isDirectory() && !dir.mkdirs()) return null;
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                        .format(new Date());
                DIAG_FILE = new File(dir, "bbx-diag-" + stamp + "-"
                        + android.os.Process.myPid() + ".log");
                return DIAG_FILE;
            } catch (Throwable t) {
                DIAG_LAST_ERROR = t.getClass().getSimpleName() + " " + t.getMessage();
                return null;
            }
        }
    }

    public static void diagFile(String line) {
        if (line == null) return;
        final String full = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date()) + " " + line;
        try {
            Log.i("bbx-diag", full);
        } catch (Throwable ignored) {
        }
        try {
            DIAG_EXEC.execute(() -> {
                try {
                    File file = diagFileInternal();
                    if (file == null) {
                        DIAG_WRITE_FAIL++;
                        return;
                    }
                    if (file.length() > 512 * 1024) {
                        File old = new File(file.getParentFile(),
                                file.getName() + ".old");
                        //noinspection ResultOfMethodCallIgnored
                        old.delete();
                        //noinspection ResultOfMethodCallIgnored
                        file.renameTo(old);
                    }
                    try (FileWriter writer = new FileWriter(file, true)) {
                        writer.write(full + "\n");
                    }
                    DIAG_WRITE_OK++;
                } catch (Throwable t) {
                    DIAG_WRITE_FAIL++;
                    DIAG_LAST_ERROR = t.getClass().getSimpleName()
                            + " " + t.getMessage();
                }
            });
        } catch (Throwable ignored) {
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

    private static final Map<String, Long> DIAG_LAST = new ConcurrentHashMap<>();

    public static void diag(String message) {
        // 1.39: never toast. Throttled file/logcat only.
        if (message == null) return;
        try {
            long now = System.currentTimeMillis();
            Long last = DIAG_LAST.get(message);
            if (last != null && now - last < 4000L) return;
            DIAG_LAST.put(message, now);
            diagFile(message);
        } catch (Throwable ignored) {
        }
    }

    /** 1.39: formerly the long grid-summary toast; now file only. */
    public static void diagPriority(String message) {
        diagFile(message);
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
