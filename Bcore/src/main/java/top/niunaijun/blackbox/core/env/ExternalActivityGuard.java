package top.niunaijun.blackbox.core.env;

import android.content.Context;
import android.content.SharedPreferences;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.utils.Slog;

public final class ExternalActivityGuard {
    private static final String TAG = "ExternalActivityGuard";
    private static final String PREFS_NAME = "blackbox_external_activity_guard";
    // Nhan Ban Ao 1.13: 60 minutes (was 10, exactly the freeze delay,
    // so the postponement was ~0 and a clone waiting in the picker /
    // camera / Gmail for an OTP or selfie was frozen at minute 11,
    // mid-verification). Only the guarded clone is postponed; other
    // clones still freeze at 10 minutes (AutoFreezeScheduler).
    private static final long OPEN_HOST_ACTIVITY_GRACE_MS = 60 * 60 * 1000L;
    // A resume sooner than this after marking is a bounce (external
    // activity opening, transient resume), not a real return with a
    // result; it must not clear the guard immediately.
    private static final long CLEAR_MIN_AGE_MS = 2_000L;
    // 1.13 cross-review: an early resume WITHOUT an intervening exit is
    // ambiguous -- bounce while the external activity opens, or the
    // launch failed and the user never left. The caller schedules a
    // delayed re-check this long after the mark; by then a successful
    // external launch has stopped the guest (so the re-check sees it
    // not entered and keeps the guard), while a failed launch leaves
    // the guest entered and the guard is cleared instead of hanging
    // for the full 60 minutes.
    private static final long EARLY_RESUME_RECHECK_AGE_MS = 10_000L;

    // Serializes read-compare-delete within this process. Across
    // processes SharedPreferences offers no atomic compare-and-delete,
    // so every clear below re-reads markedAt/until immediately before
    // committing and aborts if a newer mark replaced the snapshot;
    // the residual cross-process race is the gap between that re-read
    // and commit() (milliseconds), not the whole read-then-delete
    // window the old code had.
    private static final Object LOCK = new Object();

    private ExternalActivityGuard() {
    }

    private static String key(String packageName, int userId) {
        return "guard_until_" + userId + "_" + packageName;
    }

    private static String markedKey(String packageName, int userId) {
        return "guard_marked_" + userId + "_" + packageName;
    }

    // markedAt value of the guard that was active when the instance
    // last fully exited (last started activity stopped). A resume
    // only counts as a return from the external flow when this
    // matches the current markedAt.
    private static String exitedKey(String packageName, int userId) {
        return "guard_exited_for_" + userId + "_" + packageName;
    }

    private static Context context() {
        return BlackBoxCore.getContext();
    }

    @SuppressWarnings("deprecation")
    private static SharedPreferences prefs() {
        // The mark is written from the guest process that launches the
        // external activity, while the pending-stop countdown that reads
        // it may live in another process. MODE_MULTI_PROCESS makes reads
        // reload the file when another process changed it (same pattern
        // AppFreezeManager uses for its rules); writes below use commit()
        // so the mark is on disk before the guest activity stops and the
        // countdown starts.
        return context().getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    public static void markOpenHostActivityLaunch(String packageName, int userId, String targetPackage) {
        if (packageName == null || packageName.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        long until = now + OPEN_HOST_ACTIVITY_GRACE_MS;
        synchronized (LOCK) {
            prefs()
                    .edit()
                    .putLong(key(packageName, userId), until)
                    .putLong(markedKey(packageName, userId), now)
                    // A new external flow supersedes any exit recorded
                    // for the previous one.
                    .remove(exitedKey(packageName, userId))
                    .commit();
        }
        Slog.d(TAG, "Marked external activity grace for " + packageName + " userId=" + userId
                + " target=" + targetPackage + " until=" + until);
    }

    /**
     * The instance fully exited (last started activity stopped, not a
     * configuration change). Records which guard was active so a
     * later resume can be told apart from a bounce/intermediate
     * resume that happens while the external flow is still open.
     */
    public static void noteInstanceExited(String packageName, int userId) {
        if (packageName == null || packageName.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            SharedPreferences prefs = prefs();
            long markedAt = prefs.getLong(markedKey(packageName, userId), 0L);
            long until = prefs.getLong(key(packageName, userId), 0L);
            if (markedAt > 0L && until > System.currentTimeMillis()) {
                prefs.edit().putLong(exitedKey(packageName, userId), markedAt).commit();
            } else if (prefs.contains(exitedKey(packageName, userId))) {
                prefs.edit().remove(exitedKey(packageName, userId)).commit();
            }
        }
    }

    /**
     * Conditional clear: removes the guard only if markedAt/until are
     * still exactly the snapshot the caller based its decision on. A
     * newer external launch (different markedAt) is never deleted by
     * a stale clear.
     */
    public static boolean clearIfUnchanged(String packageName, int userId,
                                           long expectedMarkedAt, long expectedUntil) {
        if (packageName == null || packageName.isEmpty()) {
            return false;
        }
        synchronized (LOCK) {
            SharedPreferences prefs = prefs();
            if (prefs.getLong(markedKey(packageName, userId), 0L) != expectedMarkedAt
                    || prefs.getLong(key(packageName, userId), 0L) != expectedUntil) {
                return false;
            }
            return prefs.edit()
                    .remove(key(packageName, userId))
                    .remove(markedKey(packageName, userId))
                    .remove(exitedKey(packageName, userId))
                    .commit();
        }
    }

    public static void clear(String packageName, int userId) {
        if (packageName == null || packageName.isEmpty()) {
            return;
        }
        SharedPreferences prefs = prefs();
        clearIfUnchanged(packageName, userId,
                prefs.getLong(markedKey(packageName, userId), 0L),
                prefs.getLong(key(packageName, userId), 0L));
    }

    /**
     * A result was delivered back to the guest: the external flow is
     * definitely over, clear (conditionally) regardless of exit
     * state. No caller yet -- the result-delivery hook lives outside
     * the freeze/guard files; wire it there when that lane opens.
     */
    public static void clearOnResultReceived(String packageName, int userId) {
        clear(packageName, userId);
    }

    public static long getMarkedAt(String packageName, int userId) {
        if (packageName == null || packageName.isEmpty()) {
            return 0L;
        }
        return prefs().getLong(markedKey(packageName, userId), 0L);
    }

    public static void clearIfReturned(String packageName, int userId) {
        clearIfReturned(packageName, userId, false);
    }

    /**
     * Clear only on a real return from the external flow.
     *
     * 1.13 cross-review: the old version cleared on ANY resume at
     * least 2s after marking (an intermediate resume while the
     * picker/camera/Gmail flow was still open dropped the guard),
     * and cleared blindly when markedAt was 0. Now:
     * - markedAt == 0 with a live until (legacy/partial state) keeps
     *   the guard until it expires; never a blind clear.
     * - The instance must have exited after the mark and come back
     *   ({@code reenteredAfterExit} from the lifecycle tracker, or
     *   the persisted exited-for record matching markedAt), or a
     *   result must have been delivered (clearOnResultReceived).
     * - A return sooner than CLEAR_MIN_AGE_MS after the mark does
     *   not clear immediately; the returned delay tells the caller
     *   when to run {@link #clearAfterEarlyResume} instead, so a
     *   fast return / failed launch does not hang the guard for
     *   60 minutes.
     *
     * @return milliseconds after which the caller should run the
     *         delayed re-check, or 0 when no re-check is needed
     *         (guard cleared, expired, or deliberately kept).
     */
    public static long clearIfReturned(String packageName, int userId,
                                       boolean reenteredAfterExit) {
        if (packageName == null || packageName.isEmpty()) {
            return 0L;
        }
        SharedPreferences prefs = prefs();
        long until = prefs.getLong(key(packageName, userId), 0L);
        if (until == 0L) {
            return 0L;
        }
        long markedAt = prefs.getLong(markedKey(packageName, userId), 0L);
        long now = System.currentTimeMillis();
        if (until <= now) {
            // Expired: conditional cleanup of exactly this snapshot.
            clearIfUnchanged(packageName, userId, markedAt, until);
            return 0L;
        }
        if (markedAt == 0L) {
            // Unknown mark time: treat the guard as live until its
            // expiry instead of deleting it blind.
            return 0L;
        }
        boolean exitedAfterMark = reenteredAfterExit
                || prefs.getLong(exitedKey(packageName, userId), 0L) == markedAt;
        long ageMs = now - markedAt;
        if (exitedAfterMark) {
            if (ageMs >= CLEAR_MIN_AGE_MS) {
                clearIfUnchanged(packageName, userId, markedAt, until);
                return 0L;
            }
            // Real return, just very fast: clear at the minimum age
            // via the caller's delayed re-check.
            return CLEAR_MIN_AGE_MS - ageMs + 50L;
        }
        if (ageMs < CLEAR_MIN_AGE_MS) {
            // Bounce or failed launch -- cannot tell yet. Re-check
            // once a successful launch would have stopped the guest.
            return EARLY_RESUME_RECHECK_AGE_MS - ageMs + 50L;
        }
        // Resume without an intervening exit while the guard is
        // live: the external flow may still be open. Keep it.
        return 0L;
    }

    /**
     * Delayed re-check scheduled by {@link #clearIfReturned} after
     * an early resume. Clears only if the guard is still the same
     * mark and the user is demonstrably back inside the guest:
     * either this resume was a re-entry after exit
     * ({@code wasReentryAfterExit}, captured by the caller), or the
     * guest is still entered now (failed launch / never left). If
     * the guest has since stopped without returning, the external
     * flow is presumably open and the guard stays.
     */
    public static void clearAfterEarlyResume(String packageName, int userId,
                                             long expectedMarkedAt,
                                             boolean wasReentryAfterExit,
                                             boolean stillEntered) {
        if (packageName == null || packageName.isEmpty() || expectedMarkedAt == 0L) {
            return;
        }
        if (!wasReentryAfterExit && !stillEntered) {
            return;
        }
        SharedPreferences prefs = prefs();
        long until = prefs.getLong(key(packageName, userId), 0L);
        long markedAt = prefs.getLong(markedKey(packageName, userId), 0L);
        if (markedAt != expectedMarkedAt || until <= System.currentTimeMillis()) {
            return;
        }
        if (System.currentTimeMillis() - markedAt < CLEAR_MIN_AGE_MS) {
            return;
        }
        clearIfUnchanged(packageName, userId, markedAt, until);
    }

    /**
     * Pure read: remaining guard time, 0 when none/expired. No
     * side-effect deletion (the old version cleared expired guards
     * here, racing a fresh mark written between its read and its
     * delete); expired state is cleaned up conditionally by
     * clearIfReturned, and a stale until in the past is harmless.
     */
    public static long getRemainingMs(String packageName, int userId) {
        if (packageName == null || packageName.isEmpty()) {
            return 0L;
        }
        long until = prefs().getLong(key(packageName, userId), 0L);
        long remaining = until - System.currentTimeMillis();
        return remaining > 0L ? remaining : 0L;
    }
}
