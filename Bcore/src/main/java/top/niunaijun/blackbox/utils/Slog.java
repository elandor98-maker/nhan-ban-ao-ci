

package top.niunaijun.blackbox.utils;

import android.util.Log;


public final class Slog {
     public static final int LOG_ID_SYSTEM = 3;

    // Nhan Ban Ao 1.2 (performance): verbose/debug logging is OFF by default.
    // There are 700+ Slog.d call sites across the proxy/hook layer; every call
    // is an IPC write to logd in the server process AND in every guest process,
    // including release builds. Commercial containers strip this for the same
    // reason (cf. NewBlackbox commit 87b3846 removing debug logging from hot
    // file-access hooks). Flip to true only for local debugging builds.
    // i/w/e stay enabled so real problems remain diagnosable.
    public static final boolean DEBUG_ENABLED = false;

    private Slog() {
    }

    public static int v(String tag, String msg) {
        if (!DEBUG_ENABLED) return 0;
        return Log.println(Log.VERBOSE, tag, msg);
    }

    public static int v(String tag, String msg, Throwable tr) {
        if (!DEBUG_ENABLED) return 0;
        return Log.println(Log.VERBOSE, tag,
                msg + '\n' + Log.getStackTraceString(tr));
    }


    public static int d(String tag, String msg) {
        if (!DEBUG_ENABLED) return 0;
        return Log.println(Log.DEBUG, tag, msg);
    }


    public static int d(String tag, String msg, Throwable tr) {
        if (!DEBUG_ENABLED) return 0;
        return Log.println(Log.DEBUG, tag,
                msg + '\n' + Log.getStackTraceString(tr));
    }

    
    public static int i(String tag, String msg) {
        return Log.println(Log.INFO, tag, msg);
    }

    public static int i(String tag, String msg, Throwable tr) {
        return Log.println(Log.INFO, tag,
                msg + '\n' + Log.getStackTraceString(tr));
    }

    
    public static int w(String tag, String msg) {
        return Log.println(Log.WARN, tag, msg);
    }

    
    public static int w(String tag, String msg, Throwable tr) {
        return Log.println(Log.WARN, tag,
                msg + '\n' + Log.getStackTraceString(tr));
    }

    public static int w(String tag, Throwable tr) {
        return Log.println(Log.WARN, tag, Log.getStackTraceString(tr));
    }

    
    public static int e(String tag, String msg) {
        return Log.println(Log.ERROR, tag, msg);
    }

    
    public static int e(String tag, String msg, Throwable tr) {
        return Log.println(Log.ERROR, tag,
                msg + '\n' + Log.getStackTraceString(tr));
    }

    public static int println(int priority, String tag, String msg) {
        return Log.println(priority, tag, msg);
    }
}

