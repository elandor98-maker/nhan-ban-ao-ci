package com.onebitmonochrome.blacksbbox.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.env.ExternalActivityGuard

/**
 * Nhan Ban Ao 1.9: automatic battery saving, always on, no switch.
 *
 * The rule (owner's order, 2026-12-12): while a clone is in use it keeps
 * running; once the user leaves the clone (back to the grid or out of the
 * app entirely) every clone process inside the box is stopped
 * [FREEZE_DELAY_MS] (10 minutes) later, with nothing to press and no
 * setting to turn it off. Coming back into ANY clone during the countdown
 * cancels it; leaving again restarts the full 10 minutes.
 *
 * Why this class exists on top of the 1.8 AppFreezeManager timer: the 1.8
 * countdown lived inside each guest process, was keyed per instance and
 * stopped only that one package. Opening a DIFFERENT clone therefore did
 * not cancel the first clone's countdown, and clones that were merely
 * running in the background (never opened this session, or opened and
 * left earlier) were never stopped at all.
 *
 * Coordination is through a small shared state file, the same
 * MODE_MULTI_PROCESS + commit() pattern AppFreezeManager and
 * ExternalActivityGuard already use, because each clone runs in its own
 * process and there is no single process that sees every clone's
 * lifecycle:
 *
 * - Entering a clone (activity started/resumed) records that clone as
 *   the foreground owner, clears the freeze deadline and starts a
 *   once-a-minute heartbeat that keeps the owner record fresh (and
 *   re-clears any deadline another clone's exit may have armed while
 *   this one was still on screen, e.g. switching straight from one
 *   clone to another, where the new clone starts before the old one
 *   stops).
 * - Leaving a clone (its last started activity stopped) stops the
 *   heartbeat and, unless a different clone is freshly in the
 *   foreground, arms the shared deadline at now + 10 minutes. The
 *   leaving clone's process also schedules a local check 10 minutes
 *   out; every clone that leaves leaves such a check behind, so the
 *   freeze still happens even if one of those processes is reclaimed
 *   by the system in the meantime, as long as another clone process
 *   survives.
 * - When a check fires it re-reads the shared state instead of trusting
 *   its own schedule: a fresh foreground owner means the user is back
 *   inside a clone, so the check aborts (that clone's exit will arm a
 *   new deadline); a deadline still in the future means a later exit
 *   pushed the freeze out, so the check reschedules itself for the
 *   remaining time; only with no fresh owner and the deadline reached
 *   does it freeze.
 * - Before freezing, the 1.8 ExternalActivityGuard is consulted for
 *   EVERY installed clone, not just the one whose timer fired: a
 *   clone mid external flow (photo picker, camera, Gmail OTP, ...)
 *   is postponed and re-checked at guard expiry (5-minute cap),
 *   while every other clone still freezes. Each instance is frozen
 *   (stopped + backed up) once per deadline, and owner/guard are
 *   re-read immediately before every stop, so coming back or
 *   starting an external flow mid-freeze is never killed by it.
 *   Returning to a clone in the meantime clears the deadline, so the
 *   postponed check then aborts instead of freezing.
 * - Freezing stops every installed virtual package of every virtual
 *   user via BlackBoxCore.stopPackage (the same mechanism 1.8 used),
 *   never the host package, and stops the caller's own package last
 *   because that stop kills the process running this code.
 *
 * Known limits, same as the 1.8 timer: the countdown runs on a Handler
 * inside a guest process, so if the system freezes/kills every guest
 * process during the 10 minutes there is nothing left to fire the
 * freeze (the clones are then already dead or frozen by the system
 * itself). SharedPreferences multi-process writes are last-writer-wins;
 * the heartbeat + fire-time re-checks make the outcome converge even if
 * individual writes race.
 */
object AutoFreezeScheduler {
    private const val TAG = "AutoFreezeScheduler"
    // Shared with CloneKeepAliveService's self-stop poll (1.51).
    const val PREFS_NAME = "AutoFreezeScheduler"
    const val KEY_FOREGROUND_OWNER = "foreground_owner"
    const val KEY_FOREGROUND_HEARTBEAT_MS = "foreground_heartbeat_ms"
    private const val KEY_FREEZE_DEADLINE_MS = "freeze_deadline_ms"

    // 1.13 cross-review: instances already frozen for one deadline.
    // While a guarded clone holds the freeze back, the re-check used
    // to re-freeze (stop + session-backup) every unguarded clone
    // every 30s for up to ~50 minutes. The frozen set is keyed by
    // the deadline it belongs to; a new deadline (or re-entering a
    // clone) resets it, so each instance is frozen once per cycle.
    private const val KEY_FROZEN_FOR_DEADLINE_MS = "frozen_for_deadline_ms"
    private const val KEY_FROZEN_INSTANCES = "frozen_instances"

    /** 10 minutes after leaving a clone, everything in the box stops. */
    const val FREEZE_DELAY_MS = 600_000L

    // 1.51 (hay out): 30s beat on a background thread. The old 60s
    // beat ran on the guest MAIN thread and commit()ed prefs there,
    // so a heavy clone (TikTok/Facebook scrolling) could delay it
    // past the stale limit and look dead while the user was inside.
    private const val HEARTBEAT_INTERVAL_MS = 30_000L

    // A foreground owner whose heartbeat is older than this is treated as
    // gone (its process was killed while on screen, so no exit event ever
    // armed a deadline). Six missed 30s beats of slack.
    private const val FOREGROUND_STALE_MS = 180_000L

    // While an external-flow guard holds one clone back, re-check
    // when the guard expires, at most this often. 1.13 cross-review:
    // was 30s, which re-ran the whole freeze+backup of every
    // unguarded clone ~100 times over a 50-minute guard; the frozen
    // set now makes re-checks cheap, and 5 minutes bounds wakeups
    // while still freezing the guarded clone promptly at expiry.
    private const val GUARD_RECHECK_MAX_MS = 300_000L

    private val handler = Handler(Looper.getMainLooper())
    private val heartbeats = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val pendingChecks = ConcurrentHashMap<String, Runnable>()
    private val keepAliveStarted = ConcurrentHashMap.newKeySet<String>()
    private val heartbeatExecutor =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "clone-heartbeat").apply { isDaemon = true }
            }

    private data class Instance(val packageName: String, val userId: Int) {
        val key: String
            get() = "$userId:$packageName"
    }

    @Suppress("DEPRECATION")
    private fun prefs() =
            App.getContext()
                    .getSharedPreferences(
                            PREFS_NAME,
                            Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS
                    )

    /**
     * The user is inside this clone now (an activity started/resumed).
     * Cancels any pending freeze, whoever armed it.
     */
    fun onCloneEntered(packageName: String?, userId: Int) {
        val instance = instanceOf(packageName, userId) ?: return
        cancelPendingCheck(instance.key)
        recordForeground(instance)
        startHeartbeat(instance)
        startKeepAlive(instance)
        Log.d(TAG, "Clone entered, freeze countdown cancelled: ${instance.key}")
    }

    /**
     * The user left this clone (its last started activity stopped, not a
     * configuration change). Arms the shared 10-minute deadline unless a
     * different clone is in the foreground, and always leaves a local
     * check behind as a redundant timer.
     */
    fun onCloneExited(packageName: String?, userId: Int) {
        val instance = instanceOf(packageName, userId) ?: return
        stopHeartbeat(instance.key)
        stopKeepAlive(instance)
        val now = System.currentTimeMillis()
        val prefs = prefs()
        val owner = prefs.getString(KEY_FOREGROUND_OWNER, null)
        val heartbeatMs = prefs.getLong(KEY_FOREGROUND_HEARTBEAT_MS, 0L)
        val otherCloneInUse =
                !owner.isNullOrEmpty() &&
                        owner != instance.key &&
                        now - heartbeatMs <= FOREGROUND_STALE_MS
        if (otherCloneInUse) {
            // Switched straight into another clone: that clone's exit
            // will arm the deadline. Still schedule the local check so
            // this process can act as a backup timer.
            Log.d(
                    TAG,
                    "Clone exited but $owner is in use, deadline not armed: ${instance.key}"
            )
        } else {
            val deadlineMs = now + FREEZE_DELAY_MS
            prefs.edit()
                    .remove(KEY_FOREGROUND_OWNER)
                    .remove(KEY_FOREGROUND_HEARTBEAT_MS)
                    .putLong(KEY_FREEZE_DEADLINE_MS, deadlineMs)
                    .commit()
            Log.d(
                    TAG,
                    "Clone exited, all clones freeze at $deadlineMs unless re-entered: ${instance.key}"
            )
        }
        scheduleCheck(instance, FREEZE_DELAY_MS)
    }

    private fun recordForeground(instance: Instance) {
        // 1.13 throttle: heartbeat commits at most ~once a minute and
        // only when something actually changed (owner/deadline/age).
        val prefs = prefs()
        val now = System.currentTimeMillis()
        val owner = prefs.getString(KEY_FOREGROUND_OWNER, null)
        val heartbeatMs = prefs.getLong(KEY_FOREGROUND_HEARTBEAT_MS, 0L)
        val hasDeadline = prefs.contains(KEY_FREEZE_DEADLINE_MS)
        val hasFrozenMarks = prefs.contains(KEY_FROZEN_INSTANCES)
        if (owner == instance.key && !hasDeadline && !hasFrozenMarks &&
                now - heartbeatMs < 25_000L) {
            return
        }
        prefs.edit()
                .putString(KEY_FOREGROUND_OWNER, instance.key)
                .putLong(KEY_FOREGROUND_HEARTBEAT_MS, now)
                .remove(KEY_FREEZE_DEADLINE_MS)
                // Back inside a clone: the previous freeze cycle is
                // over, its frozen marks must not suppress the next.
                .remove(KEY_FROZEN_FOR_DEADLINE_MS)
                .remove(KEY_FROZEN_INSTANCES)
                .commit()
    }

    private fun startHeartbeat(instance: Instance) {
        if (heartbeats.containsKey(instance.key)) {
            return
        }
        // 1.51: background executor, never the guest main thread, so
        // a busy/heavy clone cannot starve its own heartbeat.
        val future = heartbeatExecutor.scheduleWithFixedDelay(
                {
                    try {
                        if (heartbeats.containsKey(instance.key)) {
                            recordForeground(instance)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Heartbeat failed for ${instance.key}: ${e.message}")
                    }
                },
                HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS
        )
        heartbeats[instance.key] = future
    }

    private fun stopHeartbeat(key: String) {
        heartbeats.remove(key)?.cancel(false)
    }

    /**
     * 1.51: foreground service in this guest process while the clone
     * is open (see CloneKeepAliveService). Started once per entry;
     * self-stops when the owner record moves on, because stopService
     * from a guest may be intercepted by BlackBox's AMS proxy.
     * Failure is non-fatal: the clone runs as before, unprotected.
     */
    private fun startKeepAlive(instance: Instance) {
        if (!keepAliveStarted.add(instance.key)) return
        try {
            val serviceClass = CloneKeepAliveService.classForCurrentProcess()
            if (serviceClass == null) {
                keepAliveStarted.remove(instance.key)
                return
            }
            val context = App.getContext()
            val intent = Intent(context, serviceClass)
                    .putExtra(CloneKeepAliveService.EXTRA_INSTANCE_KEY, instance.key)
            val started = if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            diag("keepalive start requested owner=${instance.key} result=$started")
        } catch (e: Exception) {
            keepAliveStarted.remove(instance.key)
            Log.e(TAG, "Keep-alive start failed for ${instance.key}: ${e.message}")
            diag("keepalive start FAILED owner=${instance.key} err=${e.message}")
        }
    }

    private fun stopKeepAlive(instance: Instance) {
        if (!keepAliveStarted.remove(instance.key)) return
        try {
            val serviceClass = CloneKeepAliveService.classForCurrentProcess() ?: return
            val context = App.getContext()
            context.stopService(Intent(context, serviceClass))
        } catch (e: Exception) {
            // Expected to sometimes be blocked by the AMS proxy; the
            // service's own poll stops it within ~30s of the exit.
            Log.d(TAG, "Keep-alive stop not delivered for ${instance.key}: ${e.message}")
        }
    }

    private fun diag(line: String) {
        try {
            top.niunaijun.blackbox.fake.PickerIntentRouter.diagFile(line)
        } catch (e: Exception) {
            Log.i(TAG, line)
        }
    }

    private fun scheduleCheck(instance: Instance, delayMs: Long) {
        cancelPendingCheck(instance.key)
        val runnable = Runnable {
            pendingChecks.remove(instance.key)
            // Enumeration and stopPackage are IPC to the BlackBox server
            // process; keep them off the guest's main thread.
            Thread({ runFreezeCheck(instance) }, "auto-freeze-check").start()
        }
        pendingChecks[instance.key] = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingCheck(key: String) {
        pendingChecks.remove(key)?.let { handler.removeCallbacks(it) }
    }

    private fun runFreezeCheck(instance: Instance) {
        try {
            val now = System.currentTimeMillis()
            val prefs = prefs()
            val owner = prefs.getString(KEY_FOREGROUND_OWNER, null)
            val heartbeatMs = prefs.getLong(KEY_FOREGROUND_HEARTBEAT_MS, 0L)
            if (!owner.isNullOrEmpty() && now - heartbeatMs <= FOREGROUND_STALE_MS) {
                // Back inside a clone (maybe a different one than the
                // clone whose timer this is): do not freeze anything.
                // That clone's exit arms a fresh deadline.
                Log.d(TAG, "Freeze check aborted, $owner is in use")
                return
            }
            val deadlineMs = prefs.getLong(KEY_FREEZE_DEADLINE_MS, 0L)
            if (deadlineMs > now) {
                // A later exit pushed the freeze out; wait for the
                // shared deadline instead of this timer's own schedule.
                Log.d(TAG, "Freeze postponed to shared deadline $deadlineMs")
                scheduleCheck(instance, deadlineMs - now)
                return
            }
            if (!owner.isNullOrEmpty() && deadlineMs <= heartbeatMs) {
                // 1.51 (hay out): an owner record exists and no exit
                // armed a deadline AFTER its last heartbeat. Either
                // the user is still inside that clone and its
                // heartbeat is merely delayed, or its process died
                // on screen (already dead, nothing to protect by
                // freezing). Freezing here is exactly how a clone in
                // use gets killed; never do it. Re-check in 5
                // minutes: a real exit removes the owner and arms a
                // deadline after the last heartbeat, which passes.
                diag(
                        "freeze check held: owner=$owner heartbeatAgeMs=${now - heartbeatMs} " +
                                "deadlineMs=$deadlineMs (no exit after last heartbeat)"
                )
                scheduleCheck(instance, GUARD_RECHECK_MAX_MS)
                return
            }
            // No clone in use and the deadline is reached, armed by a
            // real exit after the last heartbeat.
            val instances = listAllInstances(instance)
            // 1.13: only the guarded clone is postponed (60-minute
            // guard); every other clone still freezes at 10 minutes.
            val guarded = instances.filter {
                ExternalActivityGuard.getRemainingMs(it.packageName, it.userId) > 0L
            }
            // 1.13 cross-review: freeze each instance once per
            // deadline. Re-checks while a guard runs must not
            // re-stop + re-backup clones already frozen this cycle.
            val alreadyFrozen = frozenInstances(deadlineMs)
            val toFreeze = instances.filter {
                it !in guarded && it.key !in alreadyFrozen
            }
            if (guarded.isNotEmpty()) {
                val guardRemainingMs = guarded.maxOf {
                    ExternalActivityGuard.getRemainingMs(it.packageName, it.userId)
                }
                Log.d(
                        TAG,
                        "Freeze: ${guarded.size} clone(s) held by external guard " +
                                "(remainingMs=$guardRemainingMs), freezing ${toFreeze.size}, " +
                                "already frozen ${alreadyFrozen.size}"
                )
                // The guarded clone's own exit check also fires, but
                // keep a re-check alive from here when we survive
                // (our own clone is guarded or not being frozen).
                // Recheck at guard expiry, capped at 5 minutes.
                if (instance in guarded || instance !in toFreeze) {
                    scheduleCheck(instance, minOf(guardRemainingMs, GUARD_RECHECK_MAX_MS))
                }
            }
            if (toFreeze.isNotEmpty()) {
                val result = freezeAll(
                        toFreeze, instance, deadlineMs,
                        clearSharedState = guarded.isEmpty()
                )
                // A guard that appeared mid-freeze skipped its clone;
                // if this process survived (own clone not stopped),
                // keep a re-check alive for it. A fresh foreground
                // owner needs none: that clone's exit re-arms.
                if (!result.ownStopped && result.guardSkippedRemainingMs > 0L) {
                    scheduleCheck(
                            instance,
                            minOf(result.guardSkippedRemainingMs, GUARD_RECHECK_MAX_MS)
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Freeze check failed for ${instance.key}: ${e.message}")
        }
    }

    private data class FreezeResult(
            val ownStopped: Boolean,
            val guardSkippedRemainingMs: Long
    )

    /** Fresh foreground owner key, or null if none/stale. Re-read
     *  from shared prefs on every call: the whole point is catching
     *  the user coming back while a freeze is in progress. */
    private fun freshForegroundOwner(): String? {
        val prefs = prefs()
        val owner = prefs.getString(KEY_FOREGROUND_OWNER, null)
        if (owner.isNullOrEmpty()) {
            return null
        }
        val heartbeatMs = prefs.getLong(KEY_FOREGROUND_HEARTBEAT_MS, 0L)
        return if (System.currentTimeMillis() - heartbeatMs <= FOREGROUND_STALE_MS) {
            owner
        } else {
            null
        }
    }

    private fun frozenInstances(deadlineMs: Long): Set<String> {
        val prefs = prefs()
        if (prefs.getLong(KEY_FROZEN_FOR_DEADLINE_MS, Long.MIN_VALUE) != deadlineMs) {
            return emptySet()
        }
        return prefs.getStringSet(KEY_FROZEN_INSTANCES, emptySet()) ?: emptySet()
    }

    /**
     * Claim [target] as frozen for [deadlineMs] BEFORE stopping it:
     * the claim is also the once-per-cycle mark, and it stops a
     * concurrent freeze check in another process from stopping and
     * backing up the same clone again. Returns false when another
     * check already claimed it for this deadline.
     */
    private fun claimFrozen(target: Instance, deadlineMs: Long): Boolean {
        val prefs = prefs()
        val current = frozenInstances(deadlineMs)
        if (target.key in current) {
            return false
        }
        prefs.edit()
                .putLong(KEY_FROZEN_FOR_DEADLINE_MS, deadlineMs)
                .putStringSet(KEY_FROZEN_INSTANCES, current + target.key)
                .commit()
        return true
    }

    private fun unclaimFrozen(target: Instance, deadlineMs: Long) {
        val prefs = prefs()
        val current = frozenInstances(deadlineMs)
        if (target.key in current) {
            prefs.edit()
                    .putStringSet(KEY_FROZEN_INSTANCES, current - target.key)
                    .commit()
        }
    }

    private fun freezeAll(
            instances: List<Instance>,
            ownInstance: Instance,
            deadlineMs: Long,
            clearSharedState: Boolean = true
    ): FreezeResult {
        val ordered =
                instances.filter { it.key != ownInstance.key } +
                        instances.filter { it.key == ownInstance.key }
        Log.i(TAG, "Freezing ${ordered.size} clone(s) after 10 minutes out of the box")
        val stopped = mutableListOf<Instance>()
        var guardSkippedRemainingMs = 0L
        var abortedForOwner = false

        // 1.13 cross-review: re-read owner/heartbeat and the guard
        // immediately before EVERY stop. The old code checked once
        // up front, so a long enumeration/backup could kill a clone
        // the user had meanwhile re-entered or sent into an
        // external flow. A fresh owner aborts the rest of the
        // freeze; a guarded target is skipped for this cycle.
        fun stopOne(target: Instance): Boolean {
            // 1.51: an owner heartbeat NEWER than the deadline means
            // someone re-entered after this freeze was armed, even if
            // that heartbeat has since gone stale-looking.
            val ownerPrefs = prefs()
            val ownerNow = ownerPrefs.getString(KEY_FOREGROUND_OWNER, null)
            val heartbeatNow = ownerPrefs.getLong(KEY_FOREGROUND_HEARTBEAT_MS, 0L)
            if (!ownerNow.isNullOrEmpty() && heartbeatNow >= deadlineMs && deadlineMs > 0L) {
                diag("freeze aborted before ${target.key}: owner=$ownerNow beat after deadline")
                abortedForOwner = true
                return false
            }
            val freshOwner = freshForegroundOwner()
            if (freshOwner != null) {
                Log.d(
                        TAG,
                        "Freeze aborted before ${target.key}: $freshOwner is in use"
                )
                abortedForOwner = true
                return false
            }
            val guardRemainingMs =
                    ExternalActivityGuard.getRemainingMs(target.packageName, target.userId)
            if (guardRemainingMs > 0L) {
                Log.d(
                        TAG,
                        "Freeze skips guarded ${target.key} (remainingMs=$guardRemainingMs)"
                )
                guardSkippedRemainingMs =
                        maxOf(guardSkippedRemainingMs, guardRemainingMs)
                return false
            }
            if (!claimFrozen(target, deadlineMs)) {
                Log.d(TAG, "Freeze skips already-frozen ${target.key}")
                return false
            }
            return try {
                BlackBoxCore.get().stopPackage(target.packageName, target.userId)
                stopped += target
                Log.d(TAG, "Stopped clone ${target.key}")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Stopping clone ${target.key} failed: ${e.message}")
                unclaimFrozen(target, deadlineMs)
                false
            }
        }

        for (target in ordered) {
            if (target.key == ownInstance.key) continue
            if (abortedForOwner) break
            stopOne(target)
        }
        // 1.13 session backup: files of stopped clones are quiescent
        // now. Back up those due (>24h + changed) before stopping our
        // own clone last; our own instance is covered by another
        // clone's freeze check or the host-side trigger. Only clones
        // stopped in THIS pass are backed up, and not when the user
        // has come back meanwhile (their files are live again; the
        // next freeze cycle backs them up).
        if (stopped.isNotEmpty() && freshForegroundOwner() == null) {
            try {
                com.onebitmonochrome.blacksbbox.data.SessionBackup
                        .backupStoppedInstances(
                                App.getContext(),
                                stopped.map { it.packageName to it.userId }
                        )
            } catch (e: Exception) {
                Log.e(TAG, "Post-freeze session backup failed: ${e.message}")
            }
        }
        var ownStopped = false
        if (!abortedForOwner) {
            for (target in ordered) {
                if (target.key != ownInstance.key) continue
                // Clear the shared state just before stopping our own
                // package (that stop kills this process), but only
                // when nothing was held back: a guarded/skipped clone
                // keeps the deadline so its re-check still freezes it
                // once the guard expires, and a fresh owner keeps
                // everything. stopOne re-checks owner/guard again
                // after the long backup above.
                if (clearSharedState && guardSkippedRemainingMs == 0L &&
                        freshForegroundOwner() == null &&
                        ExternalActivityGuard.getRemainingMs(
                                target.packageName, target.userId) == 0L) {
                    prefs().edit()
                            .remove(KEY_FOREGROUND_OWNER)
                            .remove(KEY_FOREGROUND_HEARTBEAT_MS)
                            .remove(KEY_FREEZE_DEADLINE_MS)
                            .commit()
                }
                ownStopped = stopOne(target)
            }
        }
        if (!ownStopped && clearSharedState && guardSkippedRemainingMs == 0L &&
                !abortedForOwner && freshForegroundOwner() == null) {
            // Own clone was not in the freeze list (or its stop
            // failed) and this process survives: clear the cycle
            // state here instead of before the own stop.
            prefs().edit()
                    .remove(KEY_FOREGROUND_OWNER)
                    .remove(KEY_FOREGROUND_HEARTBEAT_MS)
                    .remove(KEY_FREEZE_DEADLINE_MS)
                    .commit()
        }
        return FreezeResult(ownStopped, guardSkippedRemainingMs)
    }

    /**
     * Every installed virtual package of every virtual user, host package
     * excluded. Falls back to just [fallback] if enumeration fails, so at
     * minimum the clone whose timer fired is still stopped.
     */
    private fun listAllInstances(fallback: Instance): List<Instance> {
        return try {
            val hostPackage = BlackBoxCore.getHostPkg()
            val result = LinkedHashSet<Instance>()
            for (user in BlackBoxCore.get().users ?: emptyList()) {
                val apps =
                        BlackBoxCore.get().getInstalledApplications(0, user.id)
                                ?: emptyList()
                for (app in apps) {
                    val packageName = app.packageName
                    if (!packageName.isNullOrBlank() && packageName != hostPackage) {
                        result.add(Instance(packageName, user.id))
                    }
                }
            }
            if (result.isEmpty()) listOf(fallback) else result.toList()
        } catch (e: Exception) {
            Log.e(TAG, "Listing clones failed, freezing only ${fallback.key}: ${e.message}")
            listOf(fallback)
        }
    }

    private fun instanceOf(packageName: String?, userId: Int): Instance? {
        if (packageName.isNullOrBlank()) {
            return null
        }
        return Instance(packageName, userId)
    }
}
