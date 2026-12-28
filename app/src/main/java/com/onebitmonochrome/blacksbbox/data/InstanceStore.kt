package com.onebitmonochrome.blacksbbox.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import top.niunaijun.blackbox.BlackBoxCore
import com.onebitmonochrome.blacksbbox.app.AppManager

/**
 * Nhan Ban Ao 1.3: persistent per-instance UI metadata.
 *
 * Two kinds of records, both kept in the same SharedPreferences file the app
 * already uses for space remarks and app order:
 *
 * 1. Linked icons — key "InstanceLinks<displayUserId>", a comma-joined list
 *    of "packageName:targetUserId" entries. When the user clones an app from
 *    space N's screen, the new instance still lives in (and runs as) its own
 *    virtual user, but a link is recorded so its icon ALSO appears in space
 *    N's grid (Dual Space style) and launches that exact instance.
 *    Nhan Ban Ao 1.7: grid display no longer depends on these records —
 *    every space's grid derives icons for ALL instances in other spaces
 *    (see AppsRepository.appendLinkedInstances). Links are still recorded
 *    on clone and pruned when their target dies, purely as bookkeeping.
 *
 * 2. Custom instance names — key "InstanceName_<packageName>_<userId>".
 *    Names are keyed by (package, userId), never by the display number, so
 *    deleting an instance can never shift a name onto a different instance
 *    when the remaining ones are renumbered.
 *
 * 3. Per-instance notification switch (1.4) — key
 *    "InstanceNotify_<packageName>_<userId>". Only the ON state is stored;
 *    an absent key means OFF (the default for every instance). The same key
 *    convention is read directly by the engine side (AppFreezeManager in
 *    the virtual processes and BNotificationManagerService in the server
 *    process), which cannot depend on this app-module class.
 *
 * 4. Full grid order (1.4) — key "GridOrder<displayUserId>", a comma-joined
 *    list of entry keys covering BOTH native icons (plain package name) and
 *    linked icons ("packageName@targetUserId"), so drag-reorder persists
 *    for every icon in a space's grid. The older "AppList<userId>" order
 *    (native packages only) is still maintained alongside it.
 *
 * 5. Merged grid order (1.5) — key "GridOrderMerged", a comma-joined list
 *    of "packageName@userId" entry keys covering EVERY instance shown in
 *    the merged "all instances" home grid, so drag-reorder persists there
 *    too. Entries whose instance no longer exists are ignored on load.
 *
 * 6. Single main grid (1.9) — the UI shows only the main space's grid
 *    and hides the secondary spaces; their instances appear there as
 *    derived entries (AppsRepository.getVmInstallList). Hiding is a
 *    DISPLAY decision only: nothing in this store is keyed by "visible
 *    space", custom names stay keyed by (package, userId) of the space
 *    the instance actually lives in, and no record is touched when a
 *    space is hidden. In particular [onSpaceDeleted] must NEVER be
 *    called for a merely-hidden space — it is only for a space the
 *    user explicitly deletes, and it is the one path that clears name
 *    mappings. The duplicate merge of the main grid likewise only
 *    filters the displayed list; a hidden duplicate keeps its name
 *    mapping here untouched.
 *
 * 7. Session verdict evidence (1.14) — kept in its OWN multi-process
 *    prefs file ("instance_verdict"), because it is written from inside
 *    each guest process (BlackBoxLoader.onActivityResumed) and read by
 *    the grid in the main process; the UserRemark file above is opened
 *    MODE_PRIVATE only and would serve stale cached values across
 *    processes. Keys: "InstanceVerdict_<package>_<userId>" =
 *    "verdict|timestampMs|activityClass" (only ever written for an
 *    activity PROVEN on a real device to mean LIVE / DEAD / LOGIN),
 *    plus the raw last-seen record "InstanceLastActivity_<package>_
 *    <userId>" and "InstanceLastResumedAt_<package>_<userId>" (epoch
 *    ms), written for every resumed activity. See the verdict section
 *    below: in 1.14 the proven-activity sets are deliberately EMPTY,
 *    so every dot stays grey "chưa kiểm tra" while the raw activity
 *    names are collected for real-device verification.
 */
object InstanceStore {

    private const val TAG = "InstanceStore"
    private const val LINKS_PREFIX = "InstanceLinks"
    private const val NAME_PREFIX = "InstanceName_"
    private const val NOTIFY_PREFIX = "InstanceNotify_"
    private const val GRID_ORDER_PREFIX = "GridOrder"
    // 1.38: durable instance registry, key
    // "InstanceRegistry_<package>_<userId>" = "label|createdMs".
    // Written with commit() (synchronous) the moment a clone/install
    // succeeds, and backfilled for every instance the grid can see.
    // On device 21/12 the old spaces vanished from core.users AND
    // every apply()-written evidence record (names/links/order) was
    // gone too, so 1.37 restore had nothing to restore from. This
    // registry is the record that must survive that: one synchronous
    // commit carrying registry + custom name + link + grid-order
    // keys together, before the success toast is even posted.
    private const val REGISTRY_PREFIX = "InstanceRegistry_"
    private const val DELETED_PREFIX = "InstanceDeleted_"

    private val prefs get() = AppManager.mRemarkSharedPreferences

    // ---------------- linked icons ----------------

    fun getLinks(displayUserId: Int): List<Pair<String, Int>> {
        return try {
            val raw = prefs.getString("$LINKS_PREFIX$displayUserId", null)
            if (raw.isNullOrBlank()) {
                emptyList()
            } else {
                raw.split(",").mapNotNull { entry ->
                    val parts = entry.trim().split(":")
                    if (parts.size != 2) {
                        null
                    } else {
                        val uid = parts[1].toIntOrNull()
                        if (uid == null || parts[0].isBlank()) null else parts[0] to uid
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "getLinks($displayUserId) failed: ${e.message}")
            emptyList()
        }
    }

    private fun saveLinks(displayUserId: Int, links: List<Pair<String, Int>>) {
        try {
            prefs.edit {
                if (links.isEmpty()) {
                    remove("$LINKS_PREFIX$displayUserId")
                } else {
                    putString(
                            "$LINKS_PREFIX$displayUserId",
                            links.joinToString(",") { "${it.first}:${it.second}" }
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "saveLinks($displayUserId) failed: ${e.message}")
        }
    }

    fun addLink(displayUserId: Int, packageName: String, targetUserId: Int) {
        if (displayUserId == targetUserId) return
        try {
            val links = getLinks(displayUserId).toMutableList()
            if (links.any { it.first == packageName && it.second == targetUserId }) return
            links.add(packageName to targetUserId)
            saveLinks(displayUserId, links)
        } catch (e: Exception) {
            Log.e(TAG, "addLink failed: ${e.message}")
        }
    }

    fun removeLink(displayUserId: Int, packageName: String, targetUserId: Int) {
        try {
            val links = getLinks(displayUserId)
            val kept = links.filterNot { it.first == packageName && it.second == targetUserId }
            if (kept.size != links.size) {
                saveLinks(displayUserId, kept)
            }
        } catch (e: Exception) {
            Log.e(TAG, "removeLink failed: ${e.message}")
        }
    }

    /** Removes every link, in any space's grid, that points at one instance. */
    fun removeLinksTargeting(packageName: String, targetUserId: Int) {
        try {
            val userIds = BlackBoxCore.get().users.map { it.id }
            for (uid in userIds) {
                val links = getLinks(uid)
                val kept =
                        links.filterNot { it.first == packageName && it.second == targetUserId }
                if (kept.size != links.size) {
                    saveLinks(uid, kept)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "removeLinksTargeting failed: ${e.message}")
        }
    }

    // ---------------- custom instance names ----------------

    fun getCustomName(packageName: String, userId: Int): String? {
        return try {
            prefs.getString("$NAME_PREFIX${packageName}_$userId", null)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            Log.e(TAG, "getCustomName failed: ${e.message}")
            null
        }
    }

    /** A null/blank [name] clears the custom name (back to the default label). */
    fun setCustomName(packageName: String, userId: Int, name: String?) {
        try {
            prefs.edit {
                val key = "$NAME_PREFIX${packageName}_$userId"
                val trimmed = name?.trim()
                if (trimmed.isNullOrEmpty()) {
                    remove(key)
                } else {
                    putString(key, trimmed)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "setCustomName failed: ${e.message}")
        }
    }

    fun clearName(packageName: String, userId: Int) {
        setCustomName(packageName, userId, null)
    }

    /**
     * Nhan Ban Ao 1.9: every custom-name mapping currently stored, as
     * (packageName to userId) -> name, across ALL spaces — including
     * the secondary spaces the single main grid hides. Read-only
     * snapshot for the UI/diagnostics to confirm that hiding a space
     * (or merging a duplicate-looking entry off the grid) lost no
     * label mapping; it never creates, moves or deletes a record.
     * Keys are "InstanceName_<package>_<userId>"; the userId is split
     * off at the LAST underscore so package names containing
     * underscores survive intact.
     */
    fun getAllCustomNames(): Map<Pair<String, Int>, String> {
        return try {
            val result = LinkedHashMap<Pair<String, Int>, String>()
            for ((key, value) in prefs.all) {
                if (!key.startsWith(NAME_PREFIX)) continue
                val name = (value as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val rest = key.removePrefix(NAME_PREFIX)
                val splitAt = rest.lastIndexOf('_')
                if (splitAt <= 0) continue
                val userId = rest.substring(splitAt + 1).toIntOrNull() ?: continue
                result[rest.substring(0, splitAt) to userId] = name
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "getAllCustomNames failed: ${e.message}")
            emptyMap()
        }
    }

    /**
     * Nhan Ban Ao 1.37: every recorded link of EVERY space, keyed by
     * the display space that recorded it. Space-restore evidence must
     * not depend on core.users (that is exactly what went missing on
     * device: users=[0], 6 nick clones invisible), so this scans the
     * prefs keys directly instead of iterating known spaces.
     */
    fun getAllLinks(): Map<Int, List<Pair<String, Int>>> {
        return try {
            val result = LinkedHashMap<Int, List<Pair<String, Int>>>()
            for (key in prefs.all.keys) {
                if (!key.startsWith(LINKS_PREFIX)) continue
                val displayUid = key.removePrefix(LINKS_PREFIX).toIntOrNull() ?: continue
                val links = getLinks(displayUid)
                if (links.isNotEmpty()) result[displayUid] = links
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "getAllLinks failed: ${e.message}")
            emptyMap()
        }
    }

    /**
     * Nhan Ban Ao 1.37: every saved grid-order entry key of every
     * space (GridOrder<uid> + GridOrderMerged), for space-restore
     * evidence. "pkg@uid" keys name instances in spaces core may no
     * longer list.
     */
    fun getAllGridOrderKeys(): List<String> {
        return try {
            val result = mutableListOf<String>()
            for (key in prefs.all.keys) {
                if (!key.startsWith(GRID_ORDER_PREFIX)) continue
                val raw = prefs.getString(key, null) ?: continue
                result.addAll(raw.split(",").map { it.trim() }.filter { it.isNotEmpty() })
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "getAllGridOrderKeys failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * Nhan Ban Ao 1.37: every (package, userId) with recorded session
     * evidence (verdict / last-activity keys in the verdict prefs).
     * A clone that was opened leaves one of these even when it has
     * no custom name and no grid-order entry — space-restore
     * evidence independent of core.users.
     */
    fun getAllVerdictInstances(): Set<Pair<String, Int>> {
        return try {
            val prefs = verdictPrefs() ?: return emptySet()
            val result = LinkedHashSet<Pair<String, Int>>()
            for (key in prefs.all.keys) {
                val rest = when {
                    key.startsWith(VERDICT_PREFIX) -> key.removePrefix(VERDICT_PREFIX)
                    key.startsWith(LAST_ACTIVITY_PREFIX) ->
                        key.removePrefix(LAST_ACTIVITY_PREFIX)
                    key.startsWith(LAST_RESUMED_PREFIX) ->
                        key.removePrefix(LAST_RESUMED_PREFIX)
                    else -> continue
                }
                val splitAt = rest.lastIndexOf('_')
                if (splitAt <= 0) continue
                val userId = rest.substring(splitAt + 1).toIntOrNull() ?: continue
                result.add(rest.substring(0, splitAt) to userId)
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "getAllVerdictInstances failed: ${e.message}")
            emptySet()
        }
    }

    // ---------------- durable instance registry (1.38) ----------------

    /**
     * 1.38: record EVERY durable evidence of one instance in ONE
     * synchronous commit: registry entry, custom name (only when
     * [setCustomName] and none exists yet), link from the display
     * space, and grid-order keys (display + merged). Called on
     * clone/install success, before the result is posted, so a
     * process death / app update right after creating a clone can
     * never leave the new space with no evidence to restore from
     * (the 21/12 loss: users=[0], names/links/order all empty).
     * Returns true when the commit landed.
     */
    fun recordCloneEvidence(
            displayUserId: Int,
            packageName: String,
            targetUserId: Int,
            label: String,
            setCustomName: Boolean
    ): Boolean {
        return try {
            val editor = prefs.edit()
            editor.remove("$DELETED_PREFIX${packageName}_$targetUserId")
            val cleanLabel = label.trim().ifEmpty { packageName }
            editor.putString(
                    "$REGISTRY_PREFIX${packageName}_$targetUserId",
                    "$cleanLabel|${System.currentTimeMillis()}"
            )
            if (setCustomName && getCustomName(packageName, targetUserId) == null) {
                editor.putString("$NAME_PREFIX${packageName}_$targetUserId", cleanLabel)
            }
            if (displayUserId != targetUserId) {
                val links = getLinks(displayUserId).toMutableList()
                if (links.none { it.first == packageName && it.second == targetUserId }) {
                    links.add(packageName to targetUserId)
                    editor.putString(
                            "$LINKS_PREFIX$displayUserId",
                            links.joinToString(",") { "${it.first}:${it.second}" }
                    )
                }
            }
            val orderKey =
                    if (targetUserId == displayUserId) packageName
                    else "$packageName@$targetUserId"
            val order = getGridOrder(displayUserId).toMutableList()
            if (orderKey !in order) {
                order.add(orderKey)
                editor.putString("$GRID_ORDER_PREFIX$displayUserId", order.joinToString(","))
            }
            val mergedKey = "$packageName@$targetUserId"
            val merged = getMergedGridOrder().toMutableList()
            if (mergedKey !in merged) {
                merged.add(mergedKey)
                editor.putString(MERGED_GRID_ORDER_KEY, merged.joinToString(","))
            }
            val committed = editor.commit()
            Log.i(TAG, "recordCloneEvidence $packageName@$targetUserId " +
                    "label=$cleanLabel committed=$committed")
            committed
        } catch (e: Exception) {
            Log.e(TAG, "recordCloneEvidence failed: ${e.message}")
            false
        }
    }

    /**
     * 1.38: backfill registry entries for instances the grid can
     * already see (existing clones created before 1.38, or whose
     * evidence was lost). Only missing keys are written, in one
     * commit, so steady-state grid loads write nothing.
     */
    fun recordRegistryBatch(instances: Map<Pair<String, Int>, String>) {
        try {
            val editor = prefs.edit()
            var added = 0
            for ((key, label) in instances) {
                val regKey = "$REGISTRY_PREFIX${key.first}_${key.second}"
                if (!prefs.contains(regKey) && !isDeleted(key.first, key.second)) {
                    editor.putString(
                            regKey,
                            "${label.trim().ifEmpty { key.first }}|" +
                                    System.currentTimeMillis()
                    )
                    added++
                }
            }
            if (added > 0) {
                val committed = editor.commit()
                Log.i(TAG, "recordRegistryBatch added=$added committed=$committed")
            }
        } catch (e: Exception) {
            Log.e(TAG, "recordRegistryBatch failed: ${e.message}")
        }
    }

    /** Every registry entry as (package, userId) -> label. */
    fun getAllRegistryInstances(): Map<Pair<String, Int>, String> {
        return try {
            val result = LinkedHashMap<Pair<String, Int>, String>()
            for ((key, value) in prefs.all) {
                if (!key.startsWith(REGISTRY_PREFIX)) continue
                val rest = key.removePrefix(REGISTRY_PREFIX)
                val splitAt = rest.lastIndexOf('_')
                if (splitAt <= 0) continue
                val userId = rest.substring(splitAt + 1).toIntOrNull() ?: continue
                val label = (value as? String)?.substringBefore('|')?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: rest.substring(0, splitAt)
                result[rest.substring(0, splitAt) to userId] = label
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "getAllRegistryInstances failed: ${e.message}")
            emptyMap()
        }
    }

    fun clearRegistry(packageName: String, userId: Int) {
        try {
            prefs.edit().remove("$REGISTRY_PREFIX${packageName}_$userId").commit()
        } catch (e: Exception) {
            Log.e(TAG, "clearRegistry failed: ${e.message}")
        }
    }

    fun isDeleted(packageName: String, userId: Int): Boolean =
        try { prefs.contains("$DELETED_PREFIX${packageName}_$userId") } catch (e: Exception) { false }

    /** Tombstone: restore must never resurrect an explicitly deleted clone
     * from leftover grid-order / base.apk / data-dir evidence. Clears every
     * grid evidence for this instance in one synchronous commit. */
    fun markDeleted(packageName: String, userId: Int) {
        try {
            val editor = prefs.edit()
            editor.putLong("$DELETED_PREFIX${packageName}_$userId", System.currentTimeMillis())
            editor.remove("$REGISTRY_PREFIX${packageName}_$userId")
            editor.remove("$NAME_PREFIX${packageName}_$userId")
            val mergedKey = "$packageName@$userId"
            for ((key, value) in prefs.all) {
                val raw = value as? String ?: continue
                if (key.startsWith(GRID_ORDER_PREFIX)) {
                    val kept = raw.split(",").map { it.trim() }
                        .filter { it.isNotEmpty() && it != mergedKey && it != packageName }
                    if (kept.isEmpty()) editor.remove(key)
                    else editor.putString(key, kept.joinToString(","))
                } else if (key.startsWith(LINKS_PREFIX)) {
                    val kept = raw.split(",").map { it.trim() }
                        .filter { it.isNotEmpty() && it != "$packageName:$userId" }
                    if (kept.isEmpty()) editor.remove(key)
                    else editor.putString(key, kept.joinToString(","))
                }
            }
            editor.commit()
        } catch (e: Exception) {
            Log.e(TAG, "markDeleted failed: ${e.message}")
        }
    }

    // ---------------- per-instance notification switch (1.4) ----------------

    /** Default is OFF: an instance only counts as ON when its key is stored. */
    fun isNotificationsEnabled(packageName: String, userId: Int): Boolean {
        return try {
            prefs.getBoolean("$NOTIFY_PREFIX${packageName}_$userId", false)
        } catch (e: Exception) {
            Log.e(TAG, "isNotificationsEnabled failed: ${e.message}")
            false
        }
    }

    fun setNotificationsEnabled(packageName: String, userId: Int, enabled: Boolean) {
        try {
            prefs.edit {
                val key = "$NOTIFY_PREFIX${packageName}_$userId"
                if (enabled) {
                    putBoolean(key, true)
                } else {
                    remove(key)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "setNotificationsEnabled failed: ${e.message}")
        }
    }

    fun clearNotificationsEnabled(packageName: String, userId: Int) {
        setNotificationsEnabled(packageName, userId, false)
    }

    // ---------------- full grid order, incl. linked icons (1.4) ----------------

    fun getGridOrder(displayUserId: Int): List<String> {
        return try {
            val raw = prefs.getString("$GRID_ORDER_PREFIX$displayUserId", null)
            if (raw.isNullOrBlank()) {
                emptyList()
            } else {
                raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "getGridOrder($displayUserId) failed: ${e.message}")
            emptyList()
        }
    }

    fun saveGridOrder(displayUserId: Int, entryKeys: List<String>) {
        try {
            prefs.edit {
                if (entryKeys.isEmpty()) {
                    remove("$GRID_ORDER_PREFIX$displayUserId")
                } else {
                    putString("$GRID_ORDER_PREFIX$displayUserId", entryKeys.joinToString(","))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "saveGridOrder($displayUserId) failed: ${e.message}")
        }
    }

    // ---------------- merged grid order (1.5) ----------------

    private const val MERGED_GRID_ORDER_KEY = "GridOrderMerged"

    /** Entry key of one instance in the merged grid's saved order. */
    fun mergedGridOrderKey(packageName: String, userId: Int): String = "$packageName@$userId"

    fun getMergedGridOrder(): List<String> {
        return try {
            val raw = prefs.getString(MERGED_GRID_ORDER_KEY, null)
            if (raw.isNullOrBlank()) {
                emptyList()
            } else {
                raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "getMergedGridOrder failed: ${e.message}")
            emptyList()
        }
    }

    fun saveMergedGridOrder(entryKeys: List<String>) {
        try {
            prefs.edit {
                if (entryKeys.isEmpty()) {
                    remove(MERGED_GRID_ORDER_KEY)
                } else {
                    putString(MERGED_GRID_ORDER_KEY, entryKeys.joinToString(","))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "saveMergedGridOrder failed: ${e.message}")
        }
    }

    // ---------------- session verdict evidence (1.14) ----------------

    private const val VERDICT_PREFS_NAME = "instance_verdict"
    private const val VERDICT_PREFIX = "InstanceVerdict_"
    private const val LAST_ACTIVITY_PREFIX = "InstanceLastActivity_"
    private const val LAST_RESUMED_PREFIX = "InstanceLastResumedAt_"

    const val VERDICT_LIVE = "LIVE"
    const val VERDICT_DEAD = "DEAD"
    const val VERDICT_LOGIN = "LOGIN"

    // Dot states carried by AppInfo.sessionStatus. -1 (the AppInfo
    // default, add-app picker entries) hides the dot entirely.
    const val DOT_UNKNOWN = 0 // grey: not checked / verdict too old
    const val DOT_DEAD = 1 // red: fresh proven DEAD verdict
    const val DOT_LIVE = 2 // green: fresh proven LIVE verdict
    const val DOT_LOGIN = 3 // red: fresh proven LOGIN verdict

    // A verdict older than this no longer describes the session: the
    // dot falls back to grey "chưa kiểm tra" instead of showing a
    // week-old green/red as if it were current.
    private const val VERDICT_FRESH_MS = 7L * 24 * 60 * 60 * 1000

    // Recording throttle: the same activity resuming again within this
    // window writes nothing (no prefs commit on every resume).
    private const val RECORD_THROTTLE_MS = 60_000L

    /**
     * Activities PROVEN on a real device to mean "session alive /
     * session dead / login required", per guest package.
     *
     * DELIBERATELY EMPTY in 1.14. The 1.13 dot guessed from data size
     * + backup age and showed permanently-locked accounts as green;
     * the fix is to only ever show a state that was actually
     * observed. This repo contains NO verified Facebook activity
     * names, and guessing them (from memory, decompiled names, or
     * what "should" be the feed/login screen) would just rebuild the
     * same fake dot with a new coat of paint. So 1.14 records the
     * raw resumed activity name of every instance (see
     * [recordActivityResumed]) and logs it, every dot stays grey
     * "chưa kiểm tra", and these sets are filled ONLY after the raw
     * names have been matched against real live/dead/login screens
     * on the user's phone. An activity in none of the sets is
     * "unknown": it updates the raw record but never creates, lowers
     * or refreshes a verdict.
     */
    private val LIVE_ACTIVITIES_BY_PACKAGE: Map<String, Set<String>> = emptyMap()
    private val DEAD_ACTIVITIES_BY_PACKAGE: Map<String, Set<String>> = emptyMap()
    private val LOGIN_ACTIVITIES_BY_PACKAGE: Map<String, Set<String>> = emptyMap()

    // Serializes read-throttle-write within this process (same idea
    // as ExternalActivityGuard's LOCK). Across processes each
    // instance's keys are written by its own guest process only.
    private val verdictLock = Any()

    /** Everything recorded about one instance's session, raw. */
    data class SessionEvidence(
            val verdict: String?,
            val verdictAtMs: Long,
            val verdictActivity: String?,
            val lastActivity: String?,
            val lastResumedAtMs: Long
    )

    /** What the grid dot may show for one instance. */
    data class SessionDot(
            val status: Int,
            val verdictAtMs: Long,
            val lastResumedAtMs: Long
    )

    @Suppress("DEPRECATION")
    private fun verdictPrefs(): SharedPreferences? {
        return try {
            // Written from the guest process, read from the main
            // process: MODE_MULTI_PROCESS makes reads reload the file
            // when another process changed it, and writes below use
            // commit() so the record is on disk before the guest
            // activity stops (same pattern as ExternalActivityGuard
            // in Bcore and AutoFreezeScheduler).
            BlackBoxCore.getContext()?.getSharedPreferences(
                    VERDICT_PREFS_NAME,
                    Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS
            )
        } catch (e: Exception) {
            Log.e(TAG, "verdictPrefs failed: ${e.message}")
            null
        }
    }

    /**
     * Records that [activityClass] of instance ([packageName],
     * [userId]) just resumed — the only session evidence 1.14
     * collects, taken from BlackBoxLoader.onActivityResumed inside
     * the guest process. Throttled: writes only when the activity
     * name changed or the last write is over [RECORD_THROTTLE_MS]
     * old. The raw lastActivity/lastResumedAt always move on a
     * write; the verdict key moves ONLY when the activity is in one
     * of the proven sets above (empty in 1.14, so no verdict is
     * ever written yet and every dot stays grey).
     */
    fun recordActivityResumed(packageName: String?, userId: Int, activityClass: String?) {
        if (packageName.isNullOrBlank() || activityClass.isNullOrBlank() || userId < 0) return
        try {
            // The host app itself is not an instance; never record it.
            if (packageName == BlackBoxCore.getContext()?.packageName) return
            val prefs = verdictPrefs() ?: return
            val now = System.currentTimeMillis()
            synchronized(verdictLock) {
                val lastActivity =
                        prefs.getString("$LAST_ACTIVITY_PREFIX${packageName}_$userId", null)
                val lastResumedAt =
                        prefs.getLong("$LAST_RESUMED_PREFIX${packageName}_$userId", 0L)
                val sinceLastWrite = now - lastResumedAt
                if (activityClass == lastActivity &&
                                sinceLastWrite in 0 until RECORD_THROTTLE_MS
                ) {
                    return
                }
                val verdict =
                        when {
                            LIVE_ACTIVITIES_BY_PACKAGE[packageName]
                                            ?.contains(activityClass) == true ->
                                    VERDICT_LIVE
                            DEAD_ACTIVITIES_BY_PACKAGE[packageName]
                                            ?.contains(activityClass) == true ->
                                    VERDICT_DEAD
                            LOGIN_ACTIVITIES_BY_PACKAGE[packageName]
                                            ?.contains(activityClass) == true ->
                                    VERDICT_LOGIN
                            else -> null
                        }
                val editor =
                        prefs.edit()
                                .putString(
                                        "$LAST_ACTIVITY_PREFIX${packageName}_$userId",
                                        activityClass
                                )
                                .putLong("$LAST_RESUMED_PREFIX${packageName}_$userId", now)
                if (verdict != null) {
                    editor.putString(
                            "$VERDICT_PREFIX${packageName}_$userId",
                            "$verdict|$now|$activityClass"
                    )
                }
                val committed = editor.commit()
                // Diagnostic line for real-device verification: this
                // is how the raw activity names of a known-live vs
                // known-dead vs login screen get matched before the
                // proven sets above are ever filled. Throttled with
                // the write, so it cannot flood logcat.
                Log.i(
                        TAG,
                        "activityResumed pkg=$packageName userId=$userId " +
                                "activity=$activityClass " +
                                "verdict=${verdict ?: "unknown"} committed=$committed"
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "recordActivityResumed failed: ${e.message}")
        }
    }

    /** Raw recorded evidence for one instance; all-empty when none. */
    fun getSessionEvidence(packageName: String, userId: Int): SessionEvidence {
        return try {
            val prefs = verdictPrefs()
                    ?: return SessionEvidence(null, 0L, null, null, 0L)
            var verdict: String? = null
            var verdictAtMs = 0L
            var verdictActivity: String? = null
            val rawVerdict = prefs.getString("$VERDICT_PREFIX${packageName}_$userId", null)
            if (!rawVerdict.isNullOrBlank()) {
                val parts = rawVerdict.split("|", limit = 3)
                val parsedAt = if (parts.size == 3) parts[1].toLongOrNull() else null
                if (parts.size == 3 &&
                                parts[0] in setOf(VERDICT_LIVE, VERDICT_DEAD, VERDICT_LOGIN) &&
                                parsedAt != null && parsedAt > 0L &&
                                parts[2].isNotBlank()
                ) {
                    verdict = parts[0]
                    verdictAtMs = parsedAt
                    verdictActivity = parts[2]
                }
            }
            SessionEvidence(
                    verdict,
                    verdictAtMs,
                    verdictActivity,
                    prefs.getString("$LAST_ACTIVITY_PREFIX${packageName}_$userId", null),
                    prefs.getLong("$LAST_RESUMED_PREFIX${packageName}_$userId", 0L)
            )
        } catch (e: Exception) {
            Log.e(TAG, "getSessionEvidence failed: ${e.message}")
            SessionEvidence(null, 0L, null, null, 0L)
        }
    }

    /**
     * The dot for one instance: green ONLY for a fresh proven LIVE
     * verdict, red ONLY for a fresh proven DEAD/LOGIN verdict,
     * grey "chưa kiểm tra" for everything else (no verdict, unknown
     * activities only, or a verdict older than [VERDICT_FRESH_MS]).
     * Data size and backup age play no part — that was the 1.13
     * guess that showed locked accounts as green. In 1.14 the
     * proven sets are empty, so this always returns grey plus the
     * last-opened time when one was recorded.
     */
    fun sessionDot(packageName: String, userId: Int): SessionDot {
        val evidence = getSessionEvidence(packageName, userId)
        val verdictAgeMs = System.currentTimeMillis() - evidence.verdictAtMs
        val fresh = evidence.verdict != null && verdictAgeMs in 0..VERDICT_FRESH_MS
        val status =
                if (!fresh) {
                    DOT_UNKNOWN
                } else {
                    when (evidence.verdict) {
                        VERDICT_LIVE -> DOT_LIVE
                        VERDICT_DEAD -> DOT_DEAD
                        VERDICT_LOGIN -> DOT_LOGIN
                        else -> DOT_UNKNOWN
                    }
                }
        return SessionDot(
                status,
                if (evidence.verdict != null) evidence.verdictAtMs else 0L,
                evidence.lastResumedAtMs
        )
    }

    /** Drops every verdict/raw record of one instance (uninstall, space deleted). */
    fun clearVerdict(packageName: String, userId: Int) {
        try {
            verdictPrefs()
                    ?.edit()
                    ?.remove("$VERDICT_PREFIX${packageName}_$userId")
                    ?.remove("$LAST_ACTIVITY_PREFIX${packageName}_$userId")
                    ?.remove("$LAST_RESUMED_PREFIX${packageName}_$userId")
                    ?.commit()
        } catch (e: Exception) {
            Log.e(TAG, "clearVerdict failed: ${e.message}")
        }
    }

    // ---------------- cleanup ----------------

    /**
     * Must be called BEFORE the virtual user [userId] is deleted: the custom
     * names of its instances die with it, links in other grids that pointed
     * at its instances are dropped, and its own link list is removed.
     *
     * Nhan Ban Ao 1.9: ONLY for a space the user explicitly deletes.
     * Hiding a secondary space behind the single main grid must never
     * call this — hiding touches no record here, so every instance
     * label mapping of the hidden space survives intact.
     */
    fun onSpaceDeleted(userId: Int) {
        try {
            try {
                BlackBoxCore.get().getInstalledApplications(0, userId).forEach { app ->
                    clearName(app.packageName, userId)
                    clearNotificationsEnabled(app.packageName, userId)
                    clearVerdict(app.packageName, userId)
                }
            } catch (e: Exception) {
                Log.w(TAG, "onSpaceDeleted: could not enumerate apps of $userId: ${e.message}")
            }
            try {
                val userIds = BlackBoxCore.get().users.map { it.id }
                for (uid in userIds) {
                    if (uid == userId) continue
                    val links = getLinks(uid)
                    val kept = links.filterNot { it.second == userId }
                    if (kept.size != links.size) {
                        saveLinks(uid, kept)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "onSpaceDeleted: could not prune links to $userId: ${e.message}")
            }
            try {
                prefs.edit {
                    remove("$LINKS_PREFIX$userId")
                    remove("$GRID_ORDER_PREFIX$userId")
                }
            } catch (e: Exception) {
                Log.w(TAG, "onSpaceDeleted: could not remove own links: ${e.message}")
            }
            // Nhan Ban Ao 1.4 (stability sweep): belt-and-braces cleanup that
            // does NOT depend on enumerating the space's apps (which can
            // fail or return partial results while a space is being torn
            // down). Without it, a leftover name/notification key could be
            // inherited by a future instance that reuses this user id.
            // - every InstanceName_*/InstanceNotify_* key of this user
            // - grid-order entries in OTHER spaces pointing at this user
            // - 1.14: every InstanceVerdict_*/InstanceLastActivity_*/
            //   InstanceLastResumedAt_* key of this user, in the
            //   separate verdict prefs file — a leftover verdict must
            //   never be inherited by a future instance reusing this
            //   user id (it would paint a brand-new clone green/red).
            try {
                val suffix = "_$userId"
                val orphanKeys =
                        prefs.all.keys.filter { key ->
                            (key.startsWith(NAME_PREFIX) || key.startsWith(NOTIFY_PREFIX) ||
                                            key.startsWith(REGISTRY_PREFIX)) &&
                                    key.endsWith(suffix)
                        }
                if (orphanKeys.isNotEmpty()) {
                    prefs.edit { orphanKeys.forEach { remove(it) } }
                }
            } catch (e: Exception) {
                Log.w(TAG, "onSpaceDeleted: key sweep failed: ${e.message}")
            }
            try {
                val suffix = "_$userId"
                val verdictPrefs = verdictPrefs()
                if (verdictPrefs != null) {
                    val orphanKeys =
                            verdictPrefs.all.keys.filter { key ->
                                (key.startsWith(VERDICT_PREFIX) ||
                                                key.startsWith(LAST_ACTIVITY_PREFIX) ||
                                                key.startsWith(LAST_RESUMED_PREFIX)) &&
                                        key.endsWith(suffix)
                            }
                    if (orphanKeys.isNotEmpty()) {
                        val editor = verdictPrefs.edit()
                        orphanKeys.forEach { editor.remove(it) }
                        editor.commit()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "onSpaceDeleted: verdict key sweep failed: ${e.message}")
            }
            try {
                val userIds = BlackBoxCore.get().users.map { it.id }
                for (uid in userIds) {
                    if (uid == userId) continue
                    val order = getGridOrder(uid)
                    val kept = order.filterNot { it.endsWith("@$userId") }
                    if (kept.size != order.size) {
                        saveGridOrder(uid, kept)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "onSpaceDeleted: grid order sweep failed: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "onSpaceDeleted failed: ${e.message}")
        }
    }
}
