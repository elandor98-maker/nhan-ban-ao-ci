package com.onebitmonochrome.blacksbbox.app

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import top.niunaijun.blackbox.core.env.ExternalActivityGuard

/**
 * Lifecycle entry points for the automatic battery saving, called from
 * BlackBoxLoader's AppLifecycleCallback inside each guest process.
 *
 * Nhan Ban Ao 1.9: the countdown itself lives in [AutoFreezeScheduler].
 * Leaving a clone arms a shared 10-minute deadline after which EVERY
 * clone process in the box is stopped; entering any clone cancels it.
 * There is no switch, no per-app exclusion and no freeze button any
 * more (the old fixed-answer rule accessors were deleted in the 1.9
 * integration pass once their last callers went), so a stored
 * OFF/exclusion from an older version has no effect.
 *
 * The per-instance "Thông báo" switch is separate from process
 * lifetime: it is stored by InstanceStore and enforced directly by
 * BNotificationManagerService; nothing here reads it.
 *
 * 1.13 cross-review (guard return detection): a resume alone no
 * longer clears the external-flow guard. This tracker records when
 * an instance fully exited (last started activity stopped, not a
 * configuration change) and when it re-enters after such an exit;
 * only that exit-then-return sequence (or a delivered result, whose
 * hook lives outside these files) clears the guard. An early resume
 * (<2s after the external launch was marked: fast return, bounce,
 * or failed launch) schedules a delayed re-check instead of either
 * clearing immediately or hanging the guard for 60 minutes.
 */
object AppFreezeManager {
    private const val TAG = "AppFreezeManager"

    private val startedActivityCounts = ConcurrentHashMap<String, Int>()

    // Instances whose last started activity stopped (real exit).
    private val exitedInstances = ConcurrentHashMap.newKeySet<String>()

    // Instances that started again after an exit; consumed by the
    // next resume, which is the return the guard waits for.
    private val reenteredInstances = ConcurrentHashMap.newKeySet<String>()

    private val handler = Handler(Looper.getMainLooper())

    // One pending delayed guard re-check per instance+mark.
    private val pendingGuardRechecks = ConcurrentHashMap<String, Runnable>()

    fun onActivityStarted(packageName: String?, userId: Int) {
        val key = activityKey(packageName, userId) ?: return
        // Entering any clone cancels the shared freeze countdown.
        // 1.13: start does NOT clear the external-flow guard (bounce
        // resumes were killing it); only a real resume does.
        AutoFreezeScheduler.onCloneEntered(packageName, userId)
        val previousCount = startedActivityCounts[key] ?: 0
        val updatedCount = previousCount + 1
        startedActivityCounts[key] = updatedCount
        if (previousCount == 0 && exitedInstances.remove(key)) {
            reenteredInstances.add(key)
        }
        Log.d(TAG, "onActivityStarted: $key count=$updatedCount")
    }

    fun onActivityResumed(packageName: String?, userId: Int) {
        val key = activityKey(packageName, userId) ?: return
        AutoFreezeScheduler.onCloneEntered(packageName, userId)
        val reenteredAfterExit = reenteredInstances.remove(key)
        val markedAt = ExternalActivityGuard.getMarkedAt(packageName, userId)
        val recheckDelayMs =
                ExternalActivityGuard.clearIfReturned(
                        packageName, userId, reenteredAfterExit
                )
        if (recheckDelayMs > 0L && markedAt > 0L) {
            scheduleGuardRecheck(key, packageName, userId, markedAt, reenteredAfterExit, recheckDelayMs)
        }
    }

    private fun scheduleGuardRecheck(
            key: String,
            packageName: String?,
            userId: Int,
            markedAt: Long,
            wasReentryAfterExit: Boolean,
            delayMs: Long
    ) {
        val recheckKey = "$key@$markedAt"
        if (pendingGuardRechecks.containsKey(recheckKey)) {
            return
        }
        val runnable = Runnable {
            pendingGuardRechecks.remove(recheckKey)
            // Still entered = the launch failed / user never left, or
            // returned and stayed. Stopped without returning = the
            // external flow is open; clearAfterEarlyResume keeps the
            // guard then (unless this was a captured re-entry, where
            // the return already happened even if the user has since
            // left to the grid).
            val stillEntered = (startedActivityCounts[key] ?: 0) > 0
            ExternalActivityGuard.clearAfterEarlyResume(
                    packageName, userId, markedAt, wasReentryAfterExit, stillEntered
            )
        }
        pendingGuardRechecks[recheckKey] = runnable
        handler.postDelayed(runnable, delayMs)
        Log.d(TAG, "Guard early-resume re-check in ${delayMs}ms: $key")
    }

    fun onActivityStopped(packageName: String?, userId: Int, isChangingConfigurations: Boolean) {
        val key = activityKey(packageName, userId) ?: return
        val currentCount = startedActivityCounts[key] ?: 0
        val updatedCount = (currentCount - 1).coerceAtLeast(0)
        if (updatedCount == 0) {
            startedActivityCounts.remove(key)
        } else {
            startedActivityCounts[key] = updatedCount
        }
        Log.d(
                TAG,
                "onActivityStopped: $key count=$updatedCount changingConfigurations=$isChangingConfigurations"
        )

        // Nhan Ban Ao 1.9: even a configuration-change stop arms the
        // countdown when no started activity remains. The recreated
        // activity's onActivityStarted cancels it again right away, so
        // rotation is unaffected; but if recreation never happens (the
        // clone was finishing), the heartbeat must not keep the freeze
        // cancelled forever.
        if (updatedCount == 0) {
            if (!isChangingConfigurations) {
                // Real exit: remember it (in-process and in the guard
                // prefs, so it survives this process dying) so the
                // next entry+resume counts as a return from whatever
                // external flow was open. A configuration-change
                // stop/start pair is not an exit and must not let the
                // recreation resume clear the guard.
                exitedInstances.add(key)
                reenteredInstances.remove(key)
                ExternalActivityGuard.noteInstanceExited(packageName, userId)
            }
            // Last started activity gone: the user left this clone (grid,
            // another app, or an external flow such as the photo picker
            // or Gmail, which the guard in AutoFreezeScheduler holds
            // the freeze back for). Arm the shared 10-minute deadline.
            AutoFreezeScheduler.onCloneExited(packageName, userId)
        }
    }

    private fun activityKey(packageName: String?, userId: Int): String? {
        if (packageName.isNullOrBlank()) {
            return null
        }
        return "$userId:$packageName"
    }
}
