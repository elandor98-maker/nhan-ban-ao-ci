package com.onebitmonochrome.blacksbbox.app

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import top.niunaijun.blackbox.fake.PickerIntentRouter

/**
 * Nhan Ban Ao 1.51: evidence for "clone hay out" (frequent exits).
 *
 * Until now an exit left no trace: no crash handler, and nobody read
 * ApplicationExitInfo, so a HyperOS kill, a native crash, an ANR and
 * our own auto-freeze all looked identical ("out"). This object, in
 * every host process (main, server, each guest :pN):
 *
 * - logs one process-start line to the diag file, so a restart after
 *   an exit is visible with pid/process name;
 * - on API 30+ dumps ActivityManager.getHistoricalProcessExitReasons
 *   for the host package (all its processes, guests included) into
 *   the same diag file, only entries newer than the last dump
 *   (shared prefs watermark), with reason/status/importance/
 *   description. REASON_LOW_MEMORY / SIGNALED / FREEZER = system
 *   killed it, CRASH / CRASH_NATIVE / ANR = it died itself,
 *   USER_REQUESTED / EXIT_SELF = deliberate stop (our freeze);
 * - installs an uncaught-exception handler that writes the stack
 *   SYNCHRONOUSLY to filesDir/diag/bbx-crash-<pid>.log before
 *   chaining to the previous handler (the async diag executor would
 *   lose the line when the process dies). The handler never swallows
 *   the crash: previous handler runs exactly as before.
 *
 * Everything is guarded: diagnostics must never break startup.
 */
object ExitDiag {
    private const val TAG = "ExitDiag"
    private const val PREFS_NAME = "ExitDiag"
    private const val KEY_LAST_EXIT_TS = "last_exit_ts_ms"
    private val installed = AtomicBoolean(false)

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        try {
            installCrashHandler(context.applicationContext)
        } catch (e: Throwable) {
            Log.e(TAG, "crash handler install failed: ${e.message}")
        }
        // Exit-reason dump is binder IPC + prefs IO: keep it off the
        // startup path of whatever process this is.
        Thread({
            try {
                diag(
                    "exitdiag process-start pid=${Process.myPid()} " +
                            "proc=${processName()} sdk=${Build.VERSION.SDK_INT}"
                )
                dumpExitReasons(context.applicationContext)
            } catch (e: Throwable) {
                Log.e(TAG, "exit reason dump failed: ${e.message}")
            }
        }, "exit-diag").apply { isDaemon = true }.start()
    }

    fun processName(): String {
        return try {
            if (Build.VERSION.SDK_INT >= 28) {
                Application.getProcessName() ?: "?"
            } else {
                val at = Class.forName("android.app.ActivityThread")
                at.getMethod("currentProcessName").invoke(null) as? String ?: "?"
            }
        } catch (e: Throwable) {
            "?"
        }
    }

    private fun diag(line: String) {
        try {
            PickerIntentRouter.diagFile(line)
        } catch (e: Throwable) {
            Log.i(TAG, line)
        }
    }

    private fun dumpExitReasons(context: Context) {
        if (Build.VERSION.SDK_INT < 30) {
            diag("exitdiag exit-reasons unavailable sdk=${Build.VERSION.SDK_INT}")
            return
        }
        val am = context.getSystemService(ActivityManager::class.java) ?: return
        val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
            ?: return
        @Suppress("DEPRECATION")
        val prefs = context.getSharedPreferences(
            PREFS_NAME, Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS
        )
        val lastTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
        var maxTs = lastTs
        var logged = 0
        for (info in reasons.sortedBy { it.timestamp }) {
            if (info.timestamp > maxTs) maxTs = info.timestamp
            if (info.timestamp <= lastTs) continue
            logged++
            diag(
                "exitdiag exit ts=${info.timestamp} proc=${info.processName} " +
                        "pid=${info.pid} reason=${reasonName(info.reason)}(${info.reason}) " +
                        "status=${info.status} importance=${info.importance} " +
                        "desc=${info.description?.take(200)}"
            )
        }
        if (maxTs > lastTs) {
            prefs.edit().putLong(KEY_LAST_EXIT_TS, maxTs).commit()
        }
        diag(
            "exitdiag exit-reasons checked=${reasons.size} new=$logged " +
                    "proc=${processName()} pid=${Process.myPid()}"
        )
    }

    private fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
        else -> "REASON_$reason"
    }

    private fun installCrashHandler(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                writeCrashSync(context, thread, error)
            } catch (e: Throwable) {
                Log.e(TAG, "crash write failed: ${e.message}")
            }
            // Never swallow: hand over to whoever was there before
            // (normally the runtime's kill-the-process handler).
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                Process.killProcess(Process.myPid())
                System.exit(10)
            }
        }
    }

    private fun writeCrashSync(context: Context, thread: Thread, error: Throwable) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "$stamp exitdiag CRASH proc=${processName()} pid=${Process.myPid()} " +
                "thread=${thread.name}\n${Log.getStackTraceString(error)}\n"
        Log.e(TAG, line)
        val dir = File(context.filesDir, "diag")
        if (!dir.isDirectory && !dir.mkdirs()) return
        val file = File(dir, "bbx-crash-${Process.myPid()}.log")
        if (file.length() > 256 * 1024) {
            val old = File(dir, file.name + ".old")
            old.delete()
            file.renameTo(old)
        }
        FileWriter(file, true).use { it.write(line) }
    }
}
