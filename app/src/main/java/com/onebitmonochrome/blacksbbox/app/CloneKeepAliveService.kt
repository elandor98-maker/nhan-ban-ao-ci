package com.onebitmonochrome.blacksbbox.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import top.niunaijun.blackbox.fake.PickerIntentRouter

/**
 * Nhan Ban Ao 1.51: foreground service inside the GUEST process while
 * a clone is open, against "hay out" on HyperOS.
 *
 * Before this, only the BlackBox server process had a foreground
 * service (DaemonService); the guest process actually showing the
 * clone (:p0..:p9) was a plain cached process the system could kill
 * mid-scroll, which the user sees as the clone suddenly out.
 *
 * One subclass per guest process (manifest android:process=":pN"):
 * a service component lives in exactly one process, and the FGS must
 * run in the same process as the clone activity to raise ITS
 * importance. AutoFreezeScheduler starts the subclass matching the
 * current process name when a clone is entered.
 *
 * Self-stopping, because stopService from inside a guest is
 * intercepted by BlackBox's AMS proxy (different-package guard) and
 * may never arrive: every [POLL_MS] the service re-reads the shared
 * AutoFreezeScheduler state and stops itself when the foreground
 * owner is no longer this clone, or its heartbeat went stale
 * (clone left / switched / heartbeat dead). A short grace period
 * covers the enter/exit write races. START_NOT_STICKY: if the
 * process is killed anyway, the clone is gone with it; a restarted
 * empty FGS would only hold a notification.
 */
open class CloneKeepAliveService : Service() {
    class P0 : CloneKeepAliveService()
    class P1 : CloneKeepAliveService()
    class P2 : CloneKeepAliveService()
    class P3 : CloneKeepAliveService()
    class P4 : CloneKeepAliveService()
    class P5 : CloneKeepAliveService()
    class P6 : CloneKeepAliveService()
    class P7 : CloneKeepAliveService()
    class P8 : CloneKeepAliveService()
    class P9 : CloneKeepAliveService()

    private val handler = Handler(Looper.getMainLooper())
    private var instanceKey: String? = null
    private var startedAtMs = 0L
    private var poll: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instanceKey = intent?.getStringExtra(EXTRA_INSTANCE_KEY) ?: instanceKey
        if (startedAtMs == 0L) startedAtMs = System.currentTimeMillis()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFY_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFY_ID, buildNotification())
            }
            diag("keepalive fgs started proc=${ExitDiag.processName()} owner=$instanceKey")
        } catch (e: Throwable) {
            // FGS refused (background start race etc.): the clone
            // still works exactly as before 1.51, just unprotected.
            Log.e(TAG, "startForeground failed: ${e.message}")
            diag("keepalive fgs FAILED proc=${ExitDiag.processName()} err=${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        schedulePoll()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        poll?.let { handler.removeCallbacks(it) }
        poll = null
        diag("keepalive fgs stopped proc=${ExitDiag.processName()} owner=$instanceKey")
        super.onDestroy()
    }

    private fun schedulePoll() {
        if (poll != null) return
        lateinit var runnable: Runnable
        runnable = Runnable {
            if (shouldStop()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            } else {
                handler.postDelayed(runnable, POLL_MS)
            }
        }
        poll = runnable
        handler.postDelayed(runnable, POLL_MS)
    }

    private fun shouldStop(): Boolean {
        val now = System.currentTimeMillis()
        if (now - startedAtMs < GRACE_MS) return false
        return try {
            @Suppress("DEPRECATION")
            val prefs = getSharedPreferences(
                AutoFreezeScheduler.PREFS_NAME,
                Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS
            )
            val owner = prefs.getString(AutoFreezeScheduler.KEY_FOREGROUND_OWNER, null)
            val heartbeatMs =
                prefs.getLong(AutoFreezeScheduler.KEY_FOREGROUND_HEARTBEAT_MS, 0L)
            // Stay only while THIS clone is the fresh foreground
            // owner. Switched clone, left the box, or heartbeat dead
            // for over 90s (3 missed 30s beats): stop.
            owner.isNullOrEmpty() || owner != instanceKey ||
                    now - heartbeatMs > HEARTBEAT_STALE_MS
        } catch (e: Throwable) {
            Log.e(TAG, "keepalive poll failed: ${e.message}")
            false
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm != null &&
            nm.getNotificationChannel(CHANNEL_ID) == null
        ) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Nhân Bản Ảo", NotificationManager.IMPORTANCE_LOW
            )
            channel.setShowBadge(false)
            channel.setSound(null, null)
            channel.enableVibration(false)
            nm.createNotificationChannel(channel)
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Nhân Bản Ảo đang chạy")
            .setContentText("Giữ ứng dụng nhân bản không bị tắt khi đang dùng")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
    }

    private fun diag(line: String) {
        try {
            PickerIntentRouter.diagFile(line)
        } catch (e: Throwable) {
            Log.i(TAG, line)
        }
    }

    companion object {
        private const val TAG = "CloneKeepAlive"
        private const val CHANNEL_ID = "clone_keepalive"
        private const val NOTIFY_ID = 0x4E4241 // "NBA"
        private const val POLL_MS = 30_000L
        private const val GRACE_MS = 75_000L
        private const val HEARTBEAT_STALE_MS = 90_000L
        const val EXTRA_INSTANCE_KEY = "instance_key"

        private val CLASSES = listOf(
            P0::class.java, P1::class.java, P2::class.java, P3::class.java,
            P4::class.java, P5::class.java, P6::class.java, P7::class.java,
            P8::class.java, P9::class.java
        )

        /** Service class for guest process ":pN", or null elsewhere. */
        fun classForCurrentProcess(): Class<out CloneKeepAliveService>? {
            val suffix = ExitDiag.processName().substringAfterLast(':', "")
            if (!suffix.startsWith("p")) return null
            val index = suffix.drop(1).toIntOrNull() ?: return null
            return CLASSES.getOrNull(index)
        }
    }
}
