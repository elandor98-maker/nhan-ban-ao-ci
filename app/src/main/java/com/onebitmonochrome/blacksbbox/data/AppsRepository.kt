package com.onebitmonochrome.blacksbbox.data

import android.content.pm.ApplicationInfo
import android.content.ContentResolver
import android.net.Uri
import android.util.Log
import androidx.lifecycle.MutableLiveData
import java.io.File
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.env.BEnvironment
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager
import top.niunaijun.blackbox.utils.AbiUtils
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.app.AppManager
import com.onebitmonochrome.blacksbbox.bean.AppInfo
import com.onebitmonochrome.blacksbbox.bean.InstalledAppBean
import com.onebitmonochrome.blacksbbox.util.MemoryManager
import com.onebitmonochrome.blacksbbox.util.getString


class AppsRepository {
    val TAG: String = "AppsRepository"
    private var mInstalledList = mutableListOf<AppInfo>()

    // Nhan Ban Ao 1.34: true when the last grid load could not list
    // every space (a space's getInstalledApplications returned null /
    // threw after retries). The grid then shows only the main space's
    // native cards (observed 21/12: 2 cards, 6 nick clones missing)
    // and the ViewModel must retry instead of accepting it as final.
    @Volatile var lastGridLoadIncomplete: Boolean = false
        private set

    companion object {
        // Nhan Ban Ao 1.2 (performance): icon + label cache.
        // Before 1.2 every list load re-fetched each icon through the virtual
        // PackageManager (IPC into the server process) and re-scaled the bitmap,
        // for every app, on every screen (home pages, "all instances", add-app
        // list). Icons/labels do not vary per virtual user, so caching them by
        // packageName is safe and removes the repeated IPC + decode cost.
        private const val ICON_CACHE_SIZE = 96
        private const val ICON_SIZE_PX = 96
        private val iconCache =
                android.util.LruCache<String, android.graphics.Bitmap>(ICON_CACHE_SIZE)
        private val labelCache =
                java.util.concurrent.ConcurrentHashMap<String, String>()

        // Nhan Ban Ao 1.8 (performance): previewInstallList() zip-scans
        // every non-system APK on the real phone (AbiUtils.isSupport).
        // It used to run at app open (WelcomeActivity) and again after
        // the "+" list showed. Now the scan is deferred until the user
        // actually opens the add-app list (getInstalledAppList arms it)
        // and its result is cached for PREVIEW_TTL_MS; the background
        // refresh ListActivity already triggers after showing the list
        // keeps the cache warm without blocking the UI.
        private const val PREVIEW_TTL_MS = 5 * 60 * 1000L

        // Nhan Ban Ao 1.9: bounds for the duplicate-merge data check in
        // dedupeMainGridEntries(). Only entries that actually collide on
        // (package, display label) are ever measured, and the walk stops
        // at these caps so a huge instance (Facebook) can never stall the
        // grid load — past the cap the size is just "big".
        private const val DEDUPE_MAX_FILES_VISITED = 1500
        private const val DEDUPE_SIZE_CAP_BYTES = 64L * 1024 * 1024
        @Volatile private var previewArmed = false
        @Volatile private var lastPreviewAtMs = 0L

        // 1.13: process-wide single-flight for cache cleanup. It lives
        // in the companion (not an Activity/repository instance) so an
        // Activity recreation cannot start a second tree walk/delete
        // while the first is still running.
        private val cleanupRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    private fun safeLoadAppLabel(applicationInfo: ApplicationInfo): String {
        labelCache[applicationInfo.packageName]?.let { return it }
        return try {
            val label =
                    BlackBoxCore.getPackageManager().getApplicationLabel(applicationInfo).toString()
            labelCache[applicationInfo.packageName] = label
            label
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load label for ${applicationInfo.packageName}: ${e.message}")
            applicationInfo.packageName
        }
    }

    private fun drawableToIconBitmap(
            drawable: android.graphics.drawable.Drawable
    ): android.graphics.Bitmap? {
        return try {
            if (drawable is android.graphics.drawable.BitmapDrawable &&
                            drawable.bitmap != null
            ) {
                val bitmap = drawable.bitmap
                if (bitmap.width > ICON_SIZE_PX || bitmap.height > ICON_SIZE_PX) {
                    android.graphics.Bitmap.createScaledBitmap(
                            bitmap,
                            ICON_SIZE_PX,
                            ICON_SIZE_PX,
                            true
                    )
                } else {
                    bitmap
                }
            } else {
                val bitmap =
                        android.graphics.Bitmap.createBitmap(
                                ICON_SIZE_PX,
                                ICON_SIZE_PX,
                                android.graphics.Bitmap.Config.ARGB_8888
                        )
                val canvas = android.graphics.Canvas(bitmap)
                drawable.setBounds(0, 0, ICON_SIZE_PX, ICON_SIZE_PX)
                drawable.draw(canvas)
                bitmap
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to convert icon drawable: ${e.message}")
            null
        }
    }

    /** Drawn blue "f" icon for Facebook packages whose real icon cannot load. */
    private fun facebookFallbackIcon(
            packageName: String
    ): android.graphics.drawable.Drawable? {
        if (packageName != "com.facebook.lite" &&
                        packageName != "com.facebook.katana"
        ) {
            return null
        }
        val bitmap =
                android.graphics.Bitmap.createBitmap(
                        ICON_SIZE_PX,
                        ICON_SIZE_PX,
                        android.graphics.Bitmap.Config.ARGB_8888
                )
        val canvas = android.graphics.Canvas(bitmap)
        val bg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        bg.color = android.graphics.Color.rgb(24, 119, 242)
        canvas.drawRoundRect(
                android.graphics.RectF(
                        0f,
                        0f,
                        ICON_SIZE_PX.toFloat(),
                        ICON_SIZE_PX.toFloat()
                ),
                ICON_SIZE_PX * 0.22f,
                ICON_SIZE_PX * 0.22f,
                bg
        )
        val fg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        fg.color = android.graphics.Color.WHITE
        fg.textSize = ICON_SIZE_PX * 0.82f
        fg.typeface = android.graphics.Typeface.DEFAULT_BOLD
        fg.textAlign = android.graphics.Paint.Align.CENTER
        val baseline = ICON_SIZE_PX * 0.5f - (fg.descent() + fg.ascent()) / 2f
        canvas.drawText("f", ICON_SIZE_PX * 0.5f, baseline, fg)
        return android.graphics.drawable.BitmapDrawable(
                BlackBoxCore.getContext().resources,
                bitmap
        )
    }

    private fun safeLoadAppIcon(
            applicationInfo: ApplicationInfo
    ): android.graphics.drawable.Drawable? {
        val packageName = applicationInfo.packageName

        // Cache hit: wrap the cached bitmap in a fresh Drawable (cheap) instead
        // of re-fetching through the virtual PackageManager.
        iconCache.get(packageName)?.let { cached ->
            return android.graphics.drawable.BitmapDrawable(
                    BlackBoxCore.getContext().resources,
                    cached
            )
        }

        return try {

            if (MemoryManager.shouldSkipIconLoading()) {
                Log.w(
                        TAG,
                        "Memory usage high (${MemoryManager.getMemoryUsagePercentage()}%), skipping icon for $packageName"
                )
                return null
            }

            // 1.22: FB Lite clones showed the generic Android icon (anh
            // 15/12 "mat fb lite") while the nick inside was alive. The
            // virtual PM cannot resolve FB Lite's split-APK icon resource,
            // so prefer the real phone's icon for the same package, then
            // the virtual one, then a drawn Facebook fallback.
            val icon =
                    try {
                        BlackBoxCore.getContext().packageManager
                                .getApplicationIcon(packageName)
                    } catch (e: Exception) {
                        // Virtual PM returns the generic Android icon (no
                        // exception) for FB Lite, so use the drawn fallback
                        // for Facebook packages instead of that generic icon.
                        facebookFallbackIcon(packageName)
                                ?: BlackBoxCore.getPackageManager()
                                        .getApplicationIcon(applicationInfo)
                    }

            val bitmap = drawableToIconBitmap(icon)
            if (bitmap != null) {
                iconCache.put(packageName, bitmap)
                android.graphics.drawable.BitmapDrawable(
                        BlackBoxCore.getContext().resources,
                        bitmap
                )
            } else {
                icon
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load icon for $packageName: ${e.message}")
            null
        }
    }

    /**
     * Nhan Ban Ao 1.4: cached label/icon loading shared with the merged
     * home of 1.4–1.6. Nhan Ban Ao 1.7: the merged home is gone, but the
     * per-space grids now derive icons for every instance in every other
     * space, so the same cache keeps those loads from re-fetching each
     * icon through the virtual PackageManager on every open.
     */
    fun loadCachedAppLabel(applicationInfo: ApplicationInfo): String {
        return safeLoadAppLabel(applicationInfo)
    }

    fun loadCachedAppIcon(
            applicationInfo: ApplicationInfo
    ): android.graphics.drawable.Drawable? {
        return safeLoadAppIcon(applicationInfo)
    }

    /**
     * Nhan Ban Ao 1.8: cache-aware preview refresh. Before the user has
     * opened the add-app list at least once this process (the
     * WelcomeActivity call at app open) it is a no-op — the expensive
     * zip scan of every real-phone APK no longer runs on startup. After
     * that it rescans only when the cached result is older than
     * PREVIEW_TTL_MS.
     */
    fun previewInstallList() {
        if (!previewArmed) return
        if (System.currentTimeMillis() - lastPreviewAtMs < PREVIEW_TTL_MS) return
        scanPreviewInstallList()
    }

    private fun scanPreviewInstallList() {
        try {
            synchronized(mInstalledList) {
                val installedApplications: List<ApplicationInfo> =
                        BlackBoxCore.getPackageManager().getInstalledApplications(0)
                val installedList = mutableListOf<AppInfo>()

                for (installedApplication in installedApplications) {
                    try {
                        val file = File(installedApplication.sourceDir)

                        if ((installedApplication.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
                                continue

                        if (!AbiUtils.isSupport(file)) continue

                        
                        if (BlackBoxCore.get().isBlackBoxApp(installedApplication.packageName)) {
                            Log.d(
                                    TAG,
                                    "Filtering out BlackBox app: ${installedApplication.packageName}"
                            )
                            continue
                        }

                        val isXpModule = false

                        val info =
                                AppInfo(
                                        safeLoadAppLabel(installedApplication),
                                        safeLoadAppIcon(
                                                installedApplication
                                        ), 
                                        installedApplication.packageName,
                                        installedApplication.sourceDir,
                                        isXpModule
                                )
                        installedList.add(info)
                    } catch (e: Exception) {
                        Log.e(
                                TAG,
                                "Error processing app ${installedApplication.packageName}: ${e.message}"
                        )
                    }
                }
                this.mInstalledList.clear()
                this.mInstalledList.addAll(installedList)
                lastPreviewAtMs = System.currentTimeMillis()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in previewInstallList: ${e.message}")
        }
    }

    fun getInstalledAppList(
            userID: Int,
            loadingLiveData: MutableLiveData<Boolean>,
            appsLiveData: MutableLiveData<List<InstalledAppBean>>
    ) {
        try {
            loadingLiveData.postValue(true)
            // Nhan Ban Ao 1.8: opening the add-app list is what arms (and,
            // on first open, runs) the deferred preview scan — the list
            // below is then built from a real result, never an empty
            // cache. Later opens serve the cached list instantly and let
            // previewInstallList() refresh it in the background past TTL.
            previewArmed = true
            if (lastPreviewAtMs == 0L) scanPreviewInstallList()
            synchronized(mInstalledList) {
                val blackBoxCore = BlackBoxCore.get()
                // 1.2: removed a Log.d that stringified the ENTIRE installed-app
                // list on every load (pure waste on a hot path).
                val newInstalledList =
                        mInstalledList.map {
                            InstalledAppBean(
                                    it.name,
                                    it.icon, 
                                    it.packageName,
                                    it.sourceDir,
                                    blackBoxCore.isInstalled(it.packageName, userID)
                            )
                        }
                appsLiveData.postValue(newInstalledList)
                loadingLiveData.postValue(false)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in getInstalledAppList: ${e.message}")
            loadingLiveData.postValue(false)
            appsLiveData.postValue(emptyList())
        }
    }

    /**
     * Loads one space's grid and posts it to [appsLiveData].
     * Returns the posted list size (0 on failure/empty) so the
     * ViewModel's empty-grid retry does not have to guess from the
     * asynchronously-posted LiveData value.
     *
     * Nhan Ban Ao 1.8: the forced System.gc() calls that used to run
     * here (and mid-list) are gone — explicit GC on the load path only
     * added jank; the runtime collects on its own schedule.
     */
    fun getVmInstallList(userId: Int, appsLiveData: MutableLiveData<List<AppInfo>>): Int {
        try {
            val blackBoxCore = BlackBoxCore.get()

            
            val users = blackBoxCore.users
            Log.d(TAG, "getVmInstallList: userId=$userId, total users=${users.size}")
            users.forEach { user -> Log.d(TAG, "User: id=${user.id}, name=${user.name}") }

            val sortListData = AppManager.mRemarkSharedPreferences.getString("AppList$userId", "")
            val sortList = sortListData?.split(",")

            
            var applicationList: List<ApplicationInfo>? = null
            var retryCount = 0
            val maxRetries = 3

            while (applicationList == null && retryCount < maxRetries) {
                try {
                    applicationList = blackBoxCore.getInstalledApplications(0, userId)
                    if (applicationList == null) {
                        Log.w(
                                TAG,
                                "getVmInstallList: Attempt ${retryCount + 1} returned null, retrying..."
                        )
                        retryCount++
                        Thread.sleep(100) 
                    }
                } catch (e: Exception) {
                    Log.e(
                            TAG,
                            "getVmInstallList: Error getting applications on attempt ${retryCount + 1}: ${e.message}"
                    )
                    retryCount++
                    if (retryCount < maxRetries) {
                        Thread.sleep(200) 
                    }
                }
            }

            
            if (applicationList == null) {
                Log.e(
                        TAG,
                        "getVmInstallList: applicationList is null for userId=$userId after $maxRetries attempts"
                )
                appsLiveData.postValue(emptyList())
                return 0
            }

            
            Log.d(
                    TAG,
                    "getVmInstallList: userId=$userId, applicationList.size=${applicationList.size}"
            )
            if (applicationList.isNotEmpty()) {
                Log.d(TAG, "First app: ${applicationList.first().packageName}")
            } else {
                Log.w(TAG, "getVmInstallList: No applications found for userId=$userId")
            }

            val appInfoList = mutableListOf<AppInfo>()

            
            val sortedApplicationList =
                    if (!sortList.isNullOrEmpty()) {
                        try {
                            applicationList.sortedWith(AppsSortComparator(sortList))
                        } catch (e: Exception) {
                            Log.e(TAG, "getVmInstallList: Error sorting applications: ${e.message}")
                            applicationList 
                        }
                    } else {
                        applicationList
                    }

            
            sortedApplicationList.forEachIndexed { index, applicationInfo ->
                try {

                    if (applicationInfo == null) {
                        Log.w(
                                TAG,
                                "getVmInstallList: Skipping null applicationInfo at index $index"
                        )
                        return@forEachIndexed
                    }

                    
                    if (applicationInfo.packageName.isNullOrBlank()) {
                        Log.w(
                                TAG,
                                "getVmInstallList: Skipping app with null/blank package name at index $index"
                        )
                        return@forEachIndexed
                    }

                    // Nhan Ban Ao 1.15: the in-box photo-picker stub is
                    // infrastructure, not a clone the user manages —
                    // never show it in the grid (one space, one nick
                    // grid, no extra entries).
                    if (applicationInfo.packageName ==
                                    "com.onebitmonochrome.blackboxgallery") {
                        return@forEachIndexed
                    }
                    // 1.53: explicitly deleted clones never resurrect,
                    // even if core still lists the package (ghost card).
                    if (InstanceStore.isDeleted(applicationInfo.packageName, userId)) {
                        return@forEachIndexed
                    }

                    // Nhan Ban Ao 1.3: a custom instance name (keyed by
                    // package + this user) replaces the plain app label.
                    // Nhan Ban Ao 1.4: the per-instance notification switch
                    // state rides along so the grid can dim OFF instances.
                    // 1.14: status dot from recorded evidence only
                    // (InstanceStore.sessionDot), never from data size.
                    val dot = InstanceStore.sessionDot(
                            applicationInfo.packageName, userId)
                    val info =
                            AppInfo(
                                    InstanceStore.getCustomName(
                                            applicationInfo.packageName,
                                            userId
                                    )
                                            ?: safeLoadAppLabel(applicationInfo),
                                    safeLoadAppIcon(
                                            applicationInfo
                                    ),
                                    applicationInfo.packageName,
                                    applicationInfo.sourceDir ?: "",
                                    false,
                                    notificationsEnabled =
                                            InstanceStore.isNotificationsEnabled(
                                                    applicationInfo.packageName,
                                                    userId
                                            ),
                                    sessionStatus = dot.status,
                                    sessionVerdictAtMs = dot.verdictAtMs,
                                    sessionLastResumedAtMs = dot.lastResumedAtMs
                            )

                    appInfoList.add(info)

                    
                    if (index > 0 && index % 50 == 0) {
                        Log.d(
                                TAG,
                                "getVmInstallList: Processed $index/${sortedApplicationList.size} apps - ${MemoryManager.getMemoryInfo()}"
                        )
                    }
                } catch (e: Exception) {
                    Log.e(
                            TAG,
                            "getVmInstallList: Error processing app at index $index (${applicationInfo?.packageName}): ${e.message}"
                    )
                    
                }
            }

            // Nhan Ban Ao 1.3/1.7: derived icons — every instance living in
            // another space is appended to this grid so the user sees and
            // launches them without switching spaces.
            lastGridLoadIncomplete = !appendLinkedInstances(userId, appInfoList)

            // Nhan Ban Ao 1.4: apply the persisted full grid order (native +
            // linked icons) saved by drag-reorder / sort-by-name.
            applyGridOrder(userId, appInfoList)

            // Nhan Ban Ao 1.9: single grid — merge entries that look
            // identical (same package + same display label), keeping the
            // instance with more real data. Display filter only; the
            // hidden instance and its data are untouched. (Integration
            // note: this runs here, in the load path the UI actually
            // uses, not in a parallel loader nobody calls.)
            val mergedList = dedupeMainGridEntries(userId, appInfoList)
            if (mergedList.size != appInfoList.size) {
                appInfoList.clear()
                appInfoList.addAll(mergedList)
            }

            Log.d(
                    TAG,
                    "getVmInstallList: processed ${appInfoList.size} apps - ${MemoryManager.getMemoryInfo()}"
            )

            
            
            if (appInfoList.isEmpty()) {
                Log.d(
                        TAG,
                        "getVmInstallList: No virtual apps found for userId=$userId, showing empty list (correct for new users)"
                )
            } else {
                Log.d(
                        TAG,
                        "getVmInstallList: Showing ${appInfoList.size} virtual apps for userId=$userId"
                )
            }

            
            try {
                appsLiveData.postValue(appInfoList)
            } catch (e: Exception) {
                Log.e(TAG, "getVmInstallList: Error posting to LiveData: ${e.message}")
                
                try {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        try {
                            appsLiveData.postValue(appInfoList)
                        } catch (e2: Exception) {
                            Log.e(
                                    TAG,
                                    "getVmInstallList: Fallback posting also failed: ${e2.message}"
                            )
                        }
                    }
                } catch (e3: Exception) {
                    Log.e(
                            TAG,
                            "getVmInstallList: Could not schedule fallback posting: ${e3.message}"
                    )
                }
            }
            return appInfoList.size
        } catch (e: Exception) {
            Log.e(TAG, "Error in getVmInstallList: ${e.message}")
            try {
                appsLiveData.postValue(emptyList())
            } catch (e2: Exception) {
                Log.e(TAG, "getVmInstallList: Error posting empty list: ${e2.message}")
            }
        }
        return 0
    }

    // ---------------- Nhan Ban Ao 1.9: duplicate merge ----------------

    /**
     * Nhan Ban Ao 1.9: merges grid entries that look identical to the
     * user — same package AND same display label (trimmed, whitespace
     * collapsed, case-insensitive; the label is the custom instance
     * name when one is set, else the app label / numbered label).
     * Entries with different labels (e.g. "Facebook" vs "Facebook 2",
     * or two different custom names) are never merged.
     *
     * Which copy survives, in order:
     * 1. the instance with more real data on disk (bounded walk of its
     *    data dir, cache/code_cache excluded — see
     *    [boundedInstanceDataSize]); a logged-in, in-use instance beats
     *    an empty shell;
     * 2. on a tie (including both empty / unreadable), the instance in
     *    the earlier-created space (smaller owner userId);
     * 3. still tied, the first entry in the current order.
     *
     * The survivor keeps the FIRST occurrence's slot in the list, so
     * the saved grid order does not jump. This is a display filter
     * only: the hidden instance, its data and its custom-name mapping
     * are left completely untouched on disk and reappear here as soon
     * as their labels differ again.
     *
     * [mainUserId] is the space the grid belongs to: an entry with
     * linkedUserId -1 is owned by [mainUserId], any other entry by its
     * linkedUserId. Called from [getVmInstallList] after the saved grid
     * order is applied, so the survivor keeps the arranged slot.
     */
    fun dedupeMainGridEntries(mainUserId: Int, entries: List<AppInfo>): List<AppInfo> {
        if (entries.size < 2) return entries.toList()

        fun ownerOf(info: AppInfo): Int =
                if (info.linkedUserId >= 0) info.linkedUserId else mainUserId

        val sizeCache = HashMap<String, Long>()
        fun dataScore(info: AppInfo): Long =
                sizeCache.getOrPut("${info.packageName}@${ownerOf(info)}") {
                    boundedInstanceDataSize(info.packageName, ownerOf(info))
                }

        val result = mutableListOf<AppInfo>()
        val slotByKey = HashMap<String, Int>()
        for (entry in entries) {
            val normalizedLabel =
                    entry.name.trim().replace(Regex("\\s+"), " ")
                            .lowercase(java.util.Locale.ROOT)
            val key = "${entry.packageName}\n$normalizedLabel"
            val slot = slotByKey[key]
            if (slot == null) {
                slotByKey[key] = result.size
                result.add(entry)
                continue
            }
            val current = result[slot]
            if (ownerOf(current) == ownerOf(entry)) {
                // The very same instance derived twice — keep the first.
                continue
            }
            val currentScore = dataScore(current)
            val entryScore = dataScore(entry)
            val entryWins =
                    when {
                        entryScore != currentScore -> entryScore > currentScore
                        ownerOf(entry) != ownerOf(current) ->
                                ownerOf(entry) < ownerOf(current)
                        else -> false
                    }
            val kept = if (entryWins) entry else current
            val hidden = if (entryWins) current else entry
            if (entryWins) result[slot] = entry
            Log.d(
                    TAG,
                    "dedupeMainGridEntries: '${entry.name}' (${entry.packageName}) " +
                            "kept user ${ownerOf(kept)}, hid user ${ownerOf(hidden)} " +
                            "(display only, data untouched)"
            )
        }
        return result
    }

    /**
     * Nhan Ban Ao 1.9: cheap "how much real data does this instance
     * hold" probe for [dedupeMainGridEntries]. Walks the instance data
     * dir (cache/code_cache excluded — they say nothing about a live
     * session) but stops after [DEDUPE_MAX_FILES_VISITED] entries or
     * [DEDUPE_SIZE_CAP_BYTES] bytes, whichever comes first, so it stays
     * a bounded stat walk, never a full du. 0 when the dir is missing
     * or unreadable. Read-only: nothing is created, moved or deleted.
     */
    // Nhan Ban Ao 1.14: the status dot no longer lives here. The
    // 1.13 version guessed it from bounded data size + backup age
    // and showed permanently-locked accounts as green. The dot now
    // comes from InstanceStore.sessionDot() — recorded resumed-
    // activity evidence only, grey "chưa kiểm tra" until a verdict
    // has actually been proven on a real device. boundedInstance-
    // DataSize below remains ONLY for the duplicate merge above;
    // it must never feed a session/login state again.

    private fun boundedInstanceDataSize(packageName: String, userId: Int): Long {
        return try {
            val root = BEnvironment.getDataDir(packageName, userId)
            if (!root.isDirectory) return 0L
            var total = 0L
            var visited = 0
            val stack = java.util.ArrayDeque<File>()
            stack.add(root)
            while (stack.isNotEmpty() && visited < DEDUPE_MAX_FILES_VISITED) {
                val dir = stack.removeLast()
                val children = dir.listFiles() ?: continue
                for (child in children) {
                    if (++visited > DEDUPE_MAX_FILES_VISITED) break
                    // Never follow a symlink out of the instance tree
                    // (read-only probe, but a link loop / outside tree
                    // must not inflate or stall the walk).
                    if (isSymlink(child)) continue
                    if (child.isDirectory) {
                        if (dir == root &&
                                        (child.name == "cache" || child.name == "code_cache")
                        ) {
                            continue
                        }
                        stack.add(child)
                    } else {
                        total += child.length()
                        if (total >= DEDUPE_SIZE_CAP_BYTES) return total
                    }
                }
            }
            total
        } catch (e: Exception) {
            Log.w(TAG, "boundedInstanceDataSize($packageName@$userId) failed: ${e.message}")
            0L
        }
    }

    /**
     * Nhan Ban Ao 1.3: appended "linked" grid entries for instances that
     * live in other spaces but were cloned from [displayUserId]'s screen.
     *
     * Nhan Ban Ao 1.7: generalized — with the merged "Tất cả bản nhân"
     * home gone, EVERY space's grid now derives an entry for EVERY
     * instance living in another space, whether or not it was cloned
     * from this screen, so whichever space he is standing in shows (and
     * can launch) every instance. Each entry still launches the real
     * instance via its own (package, userId) — the instance itself, its
     * data and its device identity are untouched. Entries are derived
     * from what is actually installed right now, so an uninstalled
     * instance's icon simply disappears instead of failing when tapped.
     * The recorded 1.3 links are no longer needed for display; dead ones
     * are still pruned below as housekeeping.
     */
    // 1.35: grid diag into the same bbx-diag.log the media diag uses,
    // so one file read on device distinguishes list-null / list-empty /
    // users-missing / custom-names-empty instead of guessing.
    private fun gridDiag(line: String) {
        try {
            top.niunaijun.blackbox.fake.PickerIntentRouter.diagFile("grid $line")
        } catch (e: Exception) {
            Log.w(TAG, "gridDiag failed: ${e.message}")
        }
        Log.i(TAG, "grid $line")
    }

    /**
     * Nhan Ban Ao 1.37: restore spaces core no longer lists.
     *
     * On device (1.36 toast): users=[0] total=2 restored=0 — the 6
     * nick clones live in other virtual users, and every core query
     * is gated on the user existing (isInstalled /
     * getInstalledApplications return false/empty for a missing
     * user), so card-level restore alone could not revive them and
     * the link prune below would even delete their link records.
     * The space registry itself (user.conf) is what lost them.
     *
     * Evidence that a uid was a real space, gathered WITHOUT
     * trusting core.users: custom names, saved grid-order keys of
     * every space, recorded links of every space, session-verdict
     * records, and non-empty on-disk instance dirs (data/user,
     * data/user_de, external Android/data). Any uid with such
     * evidence that core does not list is re-registered via
     * createUser (which persists it back into user.conf); package
     * settings and instance data on disk are untouched, so the
     * clones become listable/launchable again exactly as they were.
     * Returns the uids actually restored.
     */
    private fun restoreMissingSpaces(): Set<Int> {
        val core = BlackBoxCore.get()
        val known = core.users.map { it.id }.toSet()
        // uid -> evidence descriptions (for the diag line)
        val evidence = LinkedHashMap<Int, MutableSet<String>>()
        fun note(uid: Int, what: String) {
            if (uid < 0 || uid in known) return
            evidence.getOrPut(uid) { mutableSetOf() }.add(what)
        }
        try {
            for ((key, _) in InstanceStore.getAllCustomNames()) note(key.second, "name:${key.first}")
            // 1.38: synchronous-commit registry written at clone
            // creation / backfilled from the grid -- the evidence
            // that survives even when apply()-written records die.
            for ((key, _) in InstanceStore.getAllRegistryInstances()) note(key.second, "registry:${key.first}")
            for (key in InstanceStore.getAllGridOrderKeys()) {
                val at = key.lastIndexOf('@')
                if (at <= 0) continue
                val uid = key.substring(at + 1).toIntOrNull() ?: continue
                note(uid, "order:${key.substring(0, at)}")
            }
            for ((_, links) in InstanceStore.getAllLinks()) {
                for ((pkg, targetUid) in links) note(targetUid, "link:$pkg")
            }
            for ((pkg, uid) in InstanceStore.getAllVerdictInstances()) note(uid, "verdict:$pkg")
            // On-disk instance dirs, incl. uid dirs core does not list.
            val diskRoots = mutableListOf<File>()
            try {
                BEnvironment.getUserDir(0).parentFile?.let { diskRoots.add(it) }
                BEnvironment.getDeDataDir("x", 0).parentFile?.parentFile?.let { diskRoots.add(it) }
                BEnvironment.getExternalUserDir(0).parentFile?.let { diskRoots.add(it) }
            } catch (e: Exception) {
                gridDiag("restore disk roots failed: ${e.message}")
            }
            for (root in diskRoots) {
                val uidDirs = try { root.listFiles() } catch (e: Exception) { null }
                for (uidDir in uidDirs ?: emptyArray()) {
                    val uid = uidDir.name.toIntOrNull() ?: continue
                    if (!uidDir.isDirectory || uid in known) continue
                    // data/user/<uid>/<pkg> directly; external layout
                    // is storage/emulated/<uid>/Android/data/<pkg>.
                    val pkgParents = listOf(
                            uidDir,
                            File(uidDir, "Android/data")
                    )
                    for (parent in pkgParents) {
                        val pkgDirs = try { parent.listFiles() } catch (e: Exception) { null }
                        for (pkgDir in pkgDirs ?: emptyArray()) {
                            val pkg = pkgDir.name
                            if (!pkgDir.isDirectory || !pkg.contains('.')) continue
                            if (pkg == "com.onebitmonochrome.blackboxgallery" ||
                                            pkg == "vn.nhanban.ao") continue
                            val children = try { pkgDir.listFiles() } catch (e: Exception) { null }
                            if (children != null && children.isNotEmpty()) {
                                note(uid, "disk:$pkg")
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            gridDiag("restore evidence scan failed: ${e.message}")
        }
        if (evidence.isEmpty()) return emptySet()
        gridDiag("restore evidence users=$known missing=${evidence.mapValues { it.value }}")
        val restored = mutableSetOf<Int>()
        for (uid in evidence.keys.sorted()) {
            try {
                core.createUser(uid)
                if (core.users.any { it.id == uid }) {
                    restored.add(uid)
                    gridDiag("restored space $uid evidence=${evidence[uid]}")
                } else {
                    gridDiag("restore space $uid FAILED users=${core.users.map { it.id }}")
                }
            } catch (e: Exception) {
                gridDiag("restore space $uid error: ${e.message}")
            }
        }
        return restored
    }

    private fun appendLinkedInstances(displayUserId: Int, appInfoList: MutableList<AppInfo>): Boolean {
        try {
            val core = BlackBoxCore.get()
            // 1.37: re-register spaces core lost BEFORE pruning
            // links / listing apps — both are gated on the user
            // existing, so running them first destroys evidence
            // (link prune) and hides every clone in those spaces.
            val restoredSpaces = restoreMissingSpaces()
            // The trailing "next space" page is not a real space yet —
            // it keeps its plain empty grid, as before.
            gridDiag("load display=$displayUserId users=${core.users.map { it.id }} restoredSpaces=$restoredSpaces native=${appInfoList.map { it.packageName }}")
            if (core.users.none { it.id == displayUserId }) {
                gridDiag("display space not in users, linked skipped")
                return true
            }

            // Housekeeping from 1.3: prune recorded links whose target
            // instance no longer exists.
            for ((packageName, targetUserId) in InstanceStore.getLinks(displayUserId)) {
                try {
                    // 1.38: a link into a space core does not list is
                    // RESTORE EVIDENCE, not housekeeping garbage --
                    // pruning it (isInstalled is false for a missing
                    // user) is how evidence died before restore ran.
                    // Only prune when the target space exists and the
                    // instance really is gone from it.
                    val targetSpaceKnown = core.users.any { it.id == targetUserId }
                    if (targetUserId == displayUserId ||
                                    (targetSpaceKnown &&
                                            !core.isInstalled(packageName, targetUserId))
                    ) {
                        InstanceStore.removeLink(displayUserId, packageName, targetUserId)
                    }
                } catch (e: Exception) {
                    Log.e(
                            TAG,
                            "Error pruning link $packageName@$targetUserId: ${e.message}"
                    )
                }
            }

            val otherUserIds =
                    core.users.map { it.id }.filter { it != displayUserId }.sorted()
            // 1.13 grid speed: one pass builds package -> holder users;
            // instance numbering and installed checks then need no
            // per-app IPC (was O(apps x users) isInstalled calls).
            val appsByUser = HashMap<Int, List<ApplicationInfo>>()
            val holdersByPackage = HashMap<String, MutableList<Int>>()
            // 1.34: a space whose list comes back null (service not
            // ready right after an update / process restart) used to
            // NPE in the holders loop below and abort appending EVERY
            // other space — the grid fell back to the main space's
            // native cards only. Retry each space, null-guard it, and
            // isolate failures per space.
            val failedUserIds = mutableSetOf<Int>()
            for (userId in core.users.map { it.id }.sorted()) {
                var apps: List<ApplicationInfo>? = null
                var attempt = 0
                while (apps == null && attempt < 3) {
                    try {
                        apps = core.getInstalledApplications(0, userId)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error listing apps of user $userId: ${e.message}")
                    }
                    if (apps == null) {
                        attempt++
                        if (attempt < 3) Thread.sleep(200)
                    }
                }
                if (apps == null) {
                    failedUserIds.add(userId)
                    apps = emptyList()
                    gridDiag("space $userId list=NULL after retries")
                } else {
                    gridDiag("space $userId list=${apps.size} pkgs=${apps.map { it.packageName }}")
                }
                appsByUser[userId] = apps
                for (app in apps) {
                    val pkg = app.packageName
                    if (!pkg.isNullOrBlank()) {
                        holdersByPackage.getOrPut(pkg) { mutableListOf() }.add(userId)
                    }
                }
            }
            // 1.38: backfill the durable registry for every instance
            // visible right now (clones made before 1.38 included),
            // one commit, missing keys only. From this load on, every
            // space on the grid has synchronous-commit evidence, so a
            // future user.conf loss is restorable instead of final.
            try {
                val seen = LinkedHashMap<Pair<String, Int>, String>()
                for ((uid, apps) in appsByUser) {
                    for (app in apps) {
                        val pkg = app.packageName
                        if (pkg.isNullOrBlank() ||
                                        pkg == "com.onebitmonochrome.blackboxgallery") continue
                        seen[pkg to uid] =
                                InstanceStore.getCustomName(pkg, uid) ?: pkg
                    }
                }
                if (seen.isNotEmpty()) InstanceStore.recordRegistryBatch(seen)
            } catch (e: Exception) {
                gridDiag("registry backfill failed: ${e.message}")
            }
            for (targetUserId in otherUserIds) {
                val apps = appsByUser[targetUserId] ?: emptyList()
                for (appInfo in apps) {
                    try {
                        val packageName = appInfo.packageName
                        if (packageName.isNullOrBlank()) continue
                        // 1.15: picker stub stays out of the grid.
                        if (packageName ==
                                        "com.onebitmonochrome.blackboxgallery") continue
                        val label = safeLoadAppLabel(appInfo)
                        val holders = holdersByPackage[packageName] ?: emptyList()
                        val index = holders.indexOf(targetUserId)
                        val displayName =
                                InstanceStore.getCustomName(packageName, targetUserId)
                                        ?: "$label ${if (index >= 0) index + 1 else 1}"
                        // 1.14: status dot from recorded evidence
                        // only, keyed by the OWNING user (targetUserId).
                        val dot = InstanceStore.sessionDot(packageName, targetUserId)
                        appInfoList.add(
                                AppInfo(
                                        displayName,
                                        safeLoadAppIcon(appInfo),
                                        packageName,
                                        appInfo.sourceDir ?: "",
                                        false,
                                        linkedUserId = targetUserId,
                                        notificationsEnabled =
                                                InstanceStore.isNotificationsEnabled(
                                                        packageName,
                                                        targetUserId
                                                ),
                                        sessionStatus = dot.status,
                                        sessionVerdictAtMs = dot.verdictAtMs,
                                        sessionLastResumedAtMs = dot.lastResumedAtMs
                                )
                        )
                    } catch (e: Exception) {
                        Log.e(
                                TAG,
                                "Error adding derived icon for user $targetUserId: ${e.message}"
                        )
                    }
                }
            }
            // 1.35: STRONGER restore, unconditional. 1.34 only restored
            // named cards for spaces whose list returned NULL; on device
            // the grid stayed at 2 cards, so the real failure is one of:
            // list returns EMPTY (not null), core.users misses the other
            // spaces, or custom-names are empty. Restore every instance
            // evidenced by ANY durable record and not already shown:
            // custom names, saved grid-order keys (pkg@uid), recorded
            // links of every space, and on-disk data dirs under
            // data/user/<uid>/<pkg> (incl. uid dirs core.users does not
            // list). Evidence alone is not enough for name/order/link
            // records: the data dir must exist or core must still report
            // it installed, so uninstalled clones do not resurrect as
            // ghost cards. Data itself is never touched.
            var restored = 0
            try {
                val shown = appInfoList.map {
                    it.packageName to if (it.linkedUserId >= 0) it.linkedUserId else displayUserId
                }.toMutableSet()
                val customNames = InstanceStore.getAllCustomNames()
                // 1.38: registry candidates first (strongest evidence:
                // synchronous commit at creation time).
                val registry = InstanceStore.getAllRegistryInstances()
                gridDiag("registry=${registry.size} ${registry.entries.map { "${it.key.first}@${it.key.second}=${it.value}" }}")
                gridDiag("customNames=${customNames.size} ${customNames.entries.map { "${it.key.first}@${it.key.second}=${it.value}" }}")
                // candidate (pkg, uid) -> label, strongest evidence first
                val candidates = LinkedHashMap<Pair<String, Int>, String>()
                for ((key, name) in registry) if (key !in candidates) candidates[key] = name
                for ((key, name) in customNames) if (key !in candidates) candidates[key] = name
                val orderKeys = InstanceStore.getGridOrder(displayUserId) +
                        InstanceStore.getMergedGridOrder()
                gridDiag("gridOrderKeys=$orderKeys")
                for (key in orderKeys) {
                    val at = key.lastIndexOf('@')
                    if (at <= 0) continue
                    val uid = key.substring(at + 1).toIntOrNull() ?: continue
                    val pkg = key.substring(0, at)
                    if ((pkg to uid) !in candidates) candidates[pkg to uid] = customNames[pkg to uid] ?: pkg
                }
                // 1.37: links of every space, not only spaces core
                // currently lists (a lost space's links are evidence).
                for ((_, links) in InstanceStore.getAllLinks()) {
                    for ((pkg, targetUid) in links) {
                        if ((pkg to targetUid) !in candidates) candidates[pkg to targetUid] =
                                customNames[pkg to targetUid] ?: pkg
                    }
                }
                // On-disk scan: every numeric uid dir, every package dir.
                val diskUids = mutableSetOf<Int>()
                try {
                    val userRoot = BEnvironment.getUserDir(displayUserId).parentFile
                    val uidDirs = userRoot?.listFiles()
                    gridDiag("disk userRoot=$userRoot uidDirs=${uidDirs?.map { it.name }}")
                    for (uidDir in uidDirs ?: emptyArray()) {
                        val uid = uidDir.name.toIntOrNull() ?: continue
                        if (!uidDir.isDirectory) continue
                        diskUids.add(uid)
                        val pkgDirs = uidDir.listFiles() ?: continue
                        for (pkgDir in pkgDirs) {
                            val pkg = pkgDir.name
                            if (!pkgDir.isDirectory || !pkg.contains('.')) continue
                            if (pkg == "com.onebitmonochrome.blackboxgallery" || pkg == "vn.nhanban.ao") continue
                            val children = pkgDir.listFiles()
                            if (children == null || children.isEmpty()) continue
                            if ((pkg to uid) !in candidates) candidates[pkg to uid] =
                                    customNames[pkg to uid] ?: pkg
                        }
                    }
                } catch (e: Exception) {
                    gridDiag("disk scan failed: ${e.message}")
                }
                // 1.36: also derive candidates from installed base
                // APKs under data/app/<pkg> crossed with every uid
                // seen on disk / in core.users -- covers clones whose
                // data dir was wiped/moved but whose install record
                // (base.apk) still exists in the box.
                try {
                    val appRoot = BEnvironment.getAppRootDir()
                    val pkgDirs = appRoot?.listFiles()
                    gridDiag("appRoot=$appRoot pkgs=${pkgDirs?.map { it.name }}")
                    val uidPool = (diskUids + core.users.map { it.id }).toSet()
                    for (pkgDir in pkgDirs ?: emptyArray()) {
                        val pkg = pkgDir.name
                        if (!pkgDir.isDirectory || !pkg.contains('.')) continue
                        if (pkg == "com.onebitmonochrome.blackboxgallery" ||
                                        pkg == "vn.nhanban.ao") continue
                        val hasBase = File(pkgDir, "base.apk").isFile ||
                                (pkgDir.listFiles()?.isNotEmpty() == true)
                        if (!hasBase) continue
                        for (uid in uidPool) {
                            if ((pkg to uid) !in candidates &&
                                            (pkg to uid) !in shown) {
                                candidates[pkg to uid] =
                                        customNames[pkg to uid] ?: pkg
                            }
                        }
                    }
                } catch (e: Exception) {
                    gridDiag("app scan failed: ${e.message}")
                }
                gridDiag("candidates=${candidates.size} ${candidates.keys} diskUids=$diskUids failed=$failedUserIds")
                for ((key, label) in candidates) {
                    val (packageName, ownerUserId) = key
                    if (key in shown) continue
                    if (InstanceStore.isDeleted(packageName, ownerUserId)) continue
                    val dataDir = try {
                        BEnvironment.getDataDir(packageName, ownerUserId)
                    } catch (e: Exception) { null }
                    val hasData = dataDir?.isDirectory == true &&
                            (dataDir.listFiles()?.isNotEmpty() == true)
                    val installed = try {
                        core.isInstalled(packageName, ownerUserId)
                    } catch (e: Exception) { false }
                    // 1.36: a custom name / saved grid-order entry
                    // is durable user evidence -- restore the card
                    // even when hasData/installed probes both miss
                    // (probes may be the broken part); tapping a
                    // truly dead clone fails visibly, a missing card
                    // hides a live login. Disk/app-scan-only
                    // candidates still need hasData or installed.
                    val strongEvidence =
                            registry.containsKey(packageName to ownerUserId) ||
                                    customNames.containsKey(packageName to ownerUserId) ||
                                    orderKeys.contains("$packageName@$ownerUserId")
                    if (!hasData && !installed && !strongEvidence) {
                        gridDiag("skip ghost $packageName@$ownerUserId hasData=$hasData installed=$installed")
                        continue
                    }
                    val dot = InstanceStore.sessionDot(packageName, ownerUserId)
                    appInfoList.add(
                            AppInfo(
                                    label,
                                    null,
                                    packageName,
                                    "",
                                    false,
                                    linkedUserId = if (ownerUserId == displayUserId) -1 else ownerUserId,
                                    notificationsEnabled =
                                            InstanceStore.isNotificationsEnabled(
                                                    packageName, ownerUserId),
                                    sessionStatus = dot.status,
                                    sessionVerdictAtMs = dot.verdictAtMs,
                                    sessionLastResumedAtMs = dot.lastResumedAtMs
                            )
                    )
                    shown.add(key)
                    restored++
                    gridDiag("restored $label $packageName@$ownerUserId hasData=$hasData installed=$installed")
                }
            } catch (e: Exception) {
                gridDiag("restore failed: ${e.message}")
            }
            gridDiag("done total=${appInfoList.size} restored=$restored failed=$failedUserIds cards=${appInfoList.map { "${it.name}/${it.packageName}@${if (it.linkedUserId >= 0) it.linkedUserId else displayUserId}" }}")
            // 1.39 (anh chot 27/12): grid summary to internal diag
            // file only -- no long toast on the UI.
            gridDiag("summary total=${appInfoList.size} restored=$restored " +
                    "users=${core.users.map { it.id }} restoredSpaces=$restoredSpaces " +
                    "failed=$failedUserIds diag=${top.niunaijun.blackbox.fake.PickerIntentRouter.diagFileStatus()}")
            return failedUserIds.isEmpty()
        } catch (e: Exception) {
            Log.e(TAG, "Error in appendLinkedInstances: ${e.message}")
            return false
        }
    }

    /** Order key of one grid entry: package name, or "package@userId" for linked icons. */
    private fun gridOrderKey(info: AppInfo): String {
        return if (info.linkedUserId >= 0) {
            "${info.packageName}@${info.linkedUserId}"
        } else {
            info.packageName
        }
    }

    /**
     * Nhan Ban Ao 1.4: stable-sorts the built grid list by the persisted
     * full order (see InstanceStore). Entries missing from the saved order
     * (newly installed/cloned apps) keep their current relative order at
     * the end.
     */
    private fun applyGridOrder(displayUserId: Int, appInfoList: MutableList<AppInfo>) {
        try {
            if (appInfoList.size < 2) return
            val order = InstanceStore.getGridOrder(displayUserId)
            val indexByKey = HashMap<String, Int>(order.size)
            order.forEachIndexed { index, key -> indexByKey.putIfAbsent(key, index) }
            // 1.55: a clone missing from the saved order (created via a
            // path that never recorded it) used to float wherever the
            // native/linked enumeration put it -- the new TikTok 2 card
            // jumped to the front on 29/12. Missing entries now append
            // deterministically (oldest registry record first, then
            // package, then owner space) and the FULL order is
            // persisted once, so exit/reopen can never reshuffle.
            val registry = InstanceStore.getAllRegistryInstances()
            fun createdAt(info: AppInfo): Long {
                val owner = if (info.linkedUserId >= 0) info.linkedUserId else displayUserId
                val raw = registry[info.packageName to owner] ?: return Long.MAX_VALUE
                return raw.substringAfterLast('|').toLongOrNull() ?: Long.MAX_VALUE
            }
            val sorted =
                    appInfoList.sortedWith(
                            compareBy<AppInfo> { indexByKey[gridOrderKey(it)] ?: Int.MAX_VALUE }
                                    .thenBy { createdAt(it) }
                                    .thenBy { it.packageName }
                                    .thenBy { it.linkedUserId }
                    )
            appInfoList.clear()
            appInfoList.addAll(sorted)
            val fullOrder = sorted.map { gridOrderKey(it) }.distinct()
            if (fullOrder != order) {
                InstanceStore.saveGridOrder(displayUserId, fullOrder)
                Log.i(TAG, "applyGridOrder persisted stable order $fullOrder")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error applying grid order: ${e.message}")
        }
    }

    /** Nhan Ban Ao 1.4: persists the FULL grid order, linked icons included. */
    fun updateGridOrder(userID: Int, dataList: List<AppInfo>) {
        try {
            InstanceStore.saveGridOrder(userID, dataList.map { gridOrderKey(it) })
        } catch (e: Exception) {
            Log.e(TAG, "Error updating grid order: ${e.message}")
        }
    }

    /**
     * Nhan Ban Ao 1.4: clears ONLY the cache directories of every instance
     * in every space (internal cache + code_cache, device-protected cache,
     * external cache) plus each user's media mirror cache. App data —
     * logins included — is never touched. Returns the total number of
     * bytes freed, or -1 when another cleanup is already running
     * (process-wide single-flight, see [cleanupRunning]). Call from a
     * background thread: this walks the whole virtual storage tree.
     *
     * 1.13 symlink safety: every node touched below is lstat'ed first.
     * A symlink is only ever unlinked itself — its target is never
     * listed, sized or deleted — so a planted link inside a cache or
     * mirror dir cannot make cleanup delete outside the virtual tree.
     */
    fun clearAllInstancesCache(): Long {
        if (!cleanupRunning.compareAndSet(false, true)) {
            Log.w(TAG, "Cache cleanup already running; refusing a second pass")
            return -1L
        }
        var freed = 0L
        try {
            val core = BlackBoxCore.get()
            for (user in core.users) {
                val apps =
                        try {
                            core.getInstalledApplications(0, user.id)
                        } catch (e: Exception) {
                            Log.e(TAG, "Error listing apps of user ${user.id}: ${e.message}")
                            emptyList()
                        }
                for (app in apps) {
                    val pkg = app.packageName
                    if (pkg.isNullOrBlank()) continue
                    val dirs =
                            listOf(
                                    BEnvironment.getDataCacheDir(pkg, user.id),
                                    File(BEnvironment.getDataDir(pkg, user.id), "code_cache"),
                                    File(BEnvironment.getDeDataDir(pkg, user.id), "cache"),
                                    File(BEnvironment.getDeDataDir(pkg, user.id), "code_cache"),
                                    BEnvironment.getExternalDataCacheDir(pkg, user.id)
                            )
                    for (dir in dirs) {
                        freed += clearDirContents(dir)
                    }
                }
                // 1.13: Dọn dẹp also empties the media mirror cache
                // (Pictures/BlackBoxMirror) for this user and counts
                // the freed MB; it previously grew without bound.
                freed += clearMirrorDir(user.id)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error clearing all instance caches: ${e.message}")
        } finally {
            cleanupRunning.set(false)
        }
        return freed
    }

    /**
     * lstat-based symlink test. A missing node is not a symlink; any
     * other lstat failure is treated as "unsafe" (true) so callers
     * refuse to descend/delete through it.
     */
    private fun isSymlink(file: File): Boolean {
        return try {
            android.system.OsConstants.S_ISLNK(
                    android.system.Os.lstat(file.absolutePath).st_mode)
        } catch (e: android.system.ErrnoException) {
            e.errno != android.system.OsConstants.ENOENT
        } catch (e: Exception) {
            true
        }
    }

    /** lstat size of one node (a symlink's own size, never its target's). */
    private fun lstatSize(file: File): Long {
        return try {
            android.system.Os.lstat(file.absolutePath).st_size
        } catch (e: Exception) {
            0L
        }
    }

    /**
     * Empty one user's mirror cache. Each path component
     * (Pictures, then BlackBoxMirror) is lstat'ed: a symlinked or
     * non-directory component refuses the whole cleanup for this user.
     * The expected path is built by string concatenation from the
     * canonical user dir — deliberately NOT canonicalized again,
     * because canonicalizing the suffix would resolve a planted
     * symlink and make the comparison pass against its target.
     */
    private fun clearMirrorDir(userId: Int): Long {
        return try {
            val userDir = BEnvironment.getExternalUserDir(userId)
            val pictures = File(userDir, "Pictures")
            val mirror = File(pictures, "BlackBoxMirror")
            for (component in listOf(pictures, mirror)) {
                if (!component.exists() && !isSymlink(component)) return 0L
                if (isSymlink(component) || !component.isDirectory) {
                    Log.w(TAG, "Cleanup refused mirror path component " +
                            "$component for user $userId (symlink or not a dir)")
                    return 0L
                }
            }
            val expected = userDir.canonicalPath + File.separator +
                    "Pictures" + File.separator + "BlackBoxMirror"
            if (mirror.canonicalPath != expected) {
                Log.w(TAG, "Cleanup refused mirror dir escaping its tree " +
                        "for user $userId")
                return 0L
            }
            clearDirContents(mirror)
        } catch (e: Exception) {
            Log.e(TAG, "Error clearing mirror for user $userId: ${e.message}")
            0L
        }
    }

    /**
     * Deletes the CONTENTS of [dir] (never the dir itself); returns
     * bytes freed. A symlinked [dir] is refused outright, and every
     * child goes through the symlink-safe [deleteRecursively].
     */
    private fun clearDirContents(dir: File): Long {
        var freed = 0L
        try {
            if (isSymlink(dir)) {
                Log.w(TAG, "Cleanup refused symlinked dir $dir")
                return 0L
            }
            if (!dir.isDirectory) return 0L
            val children = dir.listFiles() ?: return 0L
            for (child in children) {
                val size = dirSize(child)
                if (deleteRecursively(child)) {
                    freed += size
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error clearing cache dir $dir: ${e.message}")
        }
        return freed
    }

    /**
     * Size of [file] without ever following symlinks: a link counts
     * as its own lstat size and its target tree is never walked.
     */
    private fun dirSize(file: File): Long {
        return try {
            when {
                isSymlink(file) -> lstatSize(file)
                file.isDirectory ->
                        file.listFiles()?.sumOf { dirSize(it) } ?: 0L
                else -> file.length()
            }
        } catch (e: Exception) {
            0L
        }
    }

    /**
     * Deletes [file]; a symlink is unlinked itself and its target is
     * never listed or touched. Returns true only when [file] (and,
     * for a real directory, every child) is actually gone.
     */
    private fun deleteRecursively(file: File): Boolean {
        return try {
            if (isSymlink(file) || !file.isDirectory) {
                // Plain file, symlink (unlink the link only), or a
                // node that vanished meanwhile: delete() on a missing
                // path returns false, which is the honest verdict.
                return file.delete() || !file.exists() && !isSymlink(file)
            }
            var allDeleted = true
            val children = file.listFiles()
            if (children == null) {
                allDeleted = false
            } else {
                for (child in children) {
                    if (!deleteRecursively(child)) allDeleted = false
                }
            }
            file.delete() && allDeleted
        } catch (e: Exception) {
            Log.w(TAG, "Cleanup could not delete $file: ${e.message}")
            false
        }
    }

    /**
     * 1-based position of an instance among all instances of its package, in
     * ascending userId order ("Facebook 1", "Facebook 2", ...) — the same
     * numbering the removed merged grid used, kept so derived icons are
     * labelled identically in every space.
     */
    private fun instanceIndex(packageName: String, targetUserId: Int): Int {
        return try {
            val core = BlackBoxCore.get()
            val holders =
                    core.users.map { it.id }.sorted().filter {
                        core.isInstalled(packageName, it)
                    }
            val idx = holders.indexOf(targetUserId)
            if (idx >= 0) idx + 1 else 1
        } catch (e: Exception) {
            1
        }
    }

    /**
     * [cloneIfAlreadyInstalled] is set ONLY by the "+" add-app flow
     * (Nhan Ban Ao 1.10): picking an app that already lives in the
     * target (main) space must create one MORE instance in another
     * space, not silently reinstall/update the existing copy in place
     * (the 1.9 bug: "+" always targeted the main space, so picking
     * Facebook updated it there and no new icon appeared). It stays
     * false for the update-from-host paths (long-press menu, AutoSetup),
     * which deliberately reinstall the same package into the same space
     * to update it while keeping its data.
     */
    fun installApk(
            source: String,
            userId: Int,
            resultLiveData: MutableLiveData<String>,
            cloneIfAlreadyInstalled: Boolean = false
    ) {
        try {
            val normalizedSource = normalizeApkSource(source)
            val parsedUri = runCatching { Uri.parse(normalizedSource) }.getOrNull()
            val scheme = parsedUri?.scheme
            val looksLikeApkPath =
                    normalizedSource.endsWith(".apk", ignoreCase = true) ||
                            normalizedSource.contains(".apk?", ignoreCase = true) ||
                            normalizedSource.endsWith(".apks", ignoreCase = true) ||
                            normalizedSource.contains(".apks?", ignoreCase = true)
            val localFile = if (scheme.isNullOrEmpty()) File(normalizedSource) else null
            val isLocalFilePath = localFile?.exists() == true || looksLikeApkPath
            val isContentOrFileUri = scheme == ContentResolver.SCHEME_CONTENT || scheme == ContentResolver.SCHEME_FILE

            Log.i(
                TAG,
                "installApk: userId=$userId scheme=${scheme ?: "<none>"} " +
                    "isContentOrFileUri=$isContentOrFileUri isLocalFilePath=$isLocalFilePath " +
                    "source=$normalizedSource"
            )

            
            if (normalizedSource.contains("blackbox") ||
                            normalizedSource.contains("niunaijun") ||
                            normalizedSource.contains("vspace") ||
                            normalizedSource.contains("virtual")
            ) {
                
                try {
                    val blackBoxCore = BlackBoxCore.get()
                    val hostPackageName = BlackBoxCore.getHostPkg()

                    // For local file paths we can pre-check the archive; for content/file Uris the core
                    // install path will still reject the host package after parsing.
                    if (isLocalFilePath) {
                        val file = localFile ?: File(normalizedSource)
                        if (file.exists()) {
                            val packageInfo =
                                    BlackBoxCore.getPackageManager()
                                            .getPackageArchiveInfo(file.absolutePath, 0)
                            if (packageInfo != null && packageInfo.packageName == hostPackageName) {
                                resultLiveData.postValue(
                                        "Cannot install BlackBox app from within BlackBox. This would create infinite recursion and is not allowed for security reasons."
                                )
                                return
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Could not verify if this is BlackBox app: ${e.message}")
                }
            }

            val blackBoxCore = BlackBoxCore.get()

            // Nhan Ban Ao 1.10: "+" picked an app (package-name source =
            // chosen from the host app list) that is ALREADY installed in
            // the target space. Installing it there again would only
            // update that copy in place — no new instance, no new icon.
            // Route to the existing clone path instead: first space
            // without the app (or a brand-new space, created with a fresh
            // device identity), clone_success toast, and the result
            // observer refreshes the grid + scanUser() so the new
            // "Facebook N" icon shows immediately. File/URI sources and
            // apps not yet in the target space keep the old path below.
            val isPackageNameSource = !isContentOrFileUri && !isLocalFilePath
            if (cloneIfAlreadyInstalled && isPackageNameSource) {
                val alreadyInTarget = try {
                    blackBoxCore.isInstalled(normalizedSource, userId)
                } catch (e: Exception) {
                    Log.w(TAG, "isInstalled check failed: ${e.message}")
                    false
                }
                if (alreadyInTarget) {
                    Log.i(
                            TAG,
                            "installApk: $normalizedSource already in user $userId, " +
                                    "cloning one more instance instead"
                    )
                    cloneAppToAnotherSpace(
                            normalizedSource,
                            userId,
                            resultLiveData,
                            displayUserId = userId
                    )
                    scanUser()
                    return
                }
            }

            // Nhan Ban Ao 1.2: installing into a not-yet-created user makes the
            // engine create that space implicitly — remember whether it existed
            // so a successful install can give the NEW space a fresh random
            // device identity (existing spaces are never re-identified).
            val userExistedBefore = try {
                blackBoxCore.users.any { it.id == userId }
            } catch (e: Exception) {
                true
            }

            val installResult = when {
                isContentOrFileUri && parsedUri != null -> {
                    blackBoxCore.installPackageAsUser(parsedUri, userId)
                }

                isLocalFilePath -> {
                    val file = localFile ?: File(normalizedSource)
                    blackBoxCore.installPackageAsUser(file, userId)
                }

                else -> {
                    // Treat as package-name cloning (installed-on-host -> install-by-system).
                    blackBoxCore.installPackageAsUser(normalizedSource, userId)
                }
            }

            if (installResult.success) {
                if (!userExistedBefore && !DeviceSpoofManager.hasSavedProfile(userId)) {
                    try {
                        DeviceSpoofManager.generateRandomProfile(userId)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error assigning random identity: ${e.message}")
                    }
                }
                updateAppSortList(userId, installResult.packageName, true)
                // 1.38: durable evidence (synchronous commit) + photo
                // picker stub in this space right away, so a freshly
                // recreated FB clone opens smooth and Photo works on
                // first use, and its space can never vanish silently.
                // setCustomName=false: update-from-host must not freeze
                // a plain label over the user's own naming.
                try {
                    val pkg = installResult.packageName
                    if (!pkg.isNullOrBlank() &&
                                    pkg != "com.onebitmonochrome.blackboxgallery") {
                        InstanceStore.recordCloneEvidence(
                                displayUserId = userId,
                                packageName = pkg,
                                targetUserId = userId,
                                label = InstanceStore.getCustomName(pkg, userId) ?: pkg,
                                setCustomName = false
                        )
                        com.onebitmonochrome.blacksbbox.view.gallery
                                .BlackBoxGuestGalleryInstaller
                                .ensureInstalled(BlackBoxCore.getContext(), userId)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "post-install evidence/stub failed: ${e.message}")
                }
                resultLiveData.postValue(getString(R.string.install_success))
            } else {
                resultLiveData.postValue(getString(R.string.install_fail, installResult.msg))
            }
            scanUser()
        } catch (e: Exception) {
            Log.e(TAG, "Error installing APK: ${e.message}")
            resultLiveData.postValue("Installation failed: ${e.message}")
        }
    }

    private fun normalizeApkSource(source: String): String {
        val s = source.trim()
        if (s.isEmpty()) return s

        // Some pickers/providers return malformed forms like:
        // - "content:/authority/..." (missing second slash)
        // - "/content:/authority/..." (File.absolutePath of the malformed form)
        if (s.startsWith("/content:/")) {
            return "content://" + s.removePrefix("/content:/")
        }
        if (s.startsWith("content:/") && !s.startsWith("content://")) {
            return "content://" + s.removePrefix("content:/")
        }
        if (s.startsWith("/file:/")) {
            return "file://" + s.removePrefix("/file:/")
        }
        if (s.startsWith("file:/") && !s.startsWith("file://")) {
            return "file://" + s.removePrefix("file:/")
        }
        return s
    }

    fun unInstall(packageName: String, userID: Int, resultLiveData: MutableLiveData<String>) {
        try {
            // 1.53: tombstone FIRST — ghost cards whose core uninstall
            // silently fails must still disappear and never resurrect.
            InstanceStore.markDeleted(packageName, userID)
            BlackBoxCore.get().uninstallPackageAsUser(packageName, userID)
            updateAppSortList(userID, packageName, false)
            // Nhan Ban Ao 1.3: the instance's custom name and every grid link
            // pointing at it die together with the instance.
            // Nhan Ban Ao 1.4: its notification switch state dies with it too.
            // Nhan Ban Ao 1.14: its session verdict / last-opened record
            // dies with it too — a future clone reusing this (package,
            // user) slot must start grey "chưa kiểm tra", never inherit
            // the old instance's green/red.
            try {
                InstanceStore.clearName(packageName, userID)
                InstanceStore.clearRegistry(packageName, userID)
                InstanceStore.clearNotificationsEnabled(packageName, userID)
                InstanceStore.clearVerdict(packageName, userID)
                InstanceStore.removeLinksTargeting(packageName, userID)
            } catch (e: Exception) {
                Log.e(TAG, "Error cleaning instance metadata: ${e.message}")
            }
            scanUser()
            resultLiveData.postValue(getString(R.string.uninstall_success))
        } catch (e: Exception) {
            Log.e(TAG, "Error uninstalling APK: ${e.message}")
            resultLiveData.postValue("Uninstallation failed: ${e.message}")
        }
    }

    fun launchApk(packageName: String, userId: Int, launchLiveData: MutableLiveData<Boolean>) {
        try {
            // Nhan Ban Ao 1.15: make sure this space has the current
            // in-box photo-picker stub before the guest starts, so
            // pick-image flows (Facebook Lite selfie upload) always
            // find a handler. Covers spaces created after AutoSetup's
            // once-per-process sweep. Failure never blocks the launch.
            if (packageName != "com.onebitmonochrome.blackboxgallery") {
                try {
                    com.onebitmonochrome.blacksbbox.view.gallery
                        .BlackBoxGuestGalleryInstaller
                        .ensureInstalled(BlackBoxCore.getContext(), userId)
                } catch (e: Exception) {
                    Log.w(TAG, "Gallery stub ensure before launch failed: ${e.message}")
                }
            }
            val result = BlackBoxCore.get().launchApk(packageName, userId)
            launchLiveData.postValue(result)
            // 1.55: first-entry death (29/12 TikTok 2: guest process
            // SIGKILLed seconds after the first tap, second tap worked).
            // For an instance that has never recorded a successful
            // resume, watch briefly and relaunch ONCE if it died, so
            // the user never has to tap twice. Instances with a
            // recorded resume are left alone -- a quick exit there is
            // the user's own back press, never fight it.
            if (result && InstanceStore.sessionDot(packageName, userId)
                            .lastResumedAtMs == 0L) {
                Thread({
                    try {
                        Thread.sleep(6000)
                        if (!BlackBoxCore.isRunningApplication(packageName, userId)) {
                            Log.w(TAG, "First-entry death $packageName@$userId, relaunch once")
                            BlackBoxCore.get().launchApk(packageName, userId)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "First-entry watchdog failed: ${e.message}")
                    }
                }, "first-entry-watchdog").apply { isDaemon = true }.start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error launching APK: ${e.message}")
            launchLiveData.postValue(false)
        }
    }

    fun clearApkData(packageName: String, userID: Int, resultLiveData: MutableLiveData<String>) {
        try {
            BlackBoxCore.get().clearPackage(packageName, userID)
            // Nhan Ban Ao 1.14 (cross-review): the wiped instance must
            // not keep a session verdict / last-opened record from
            // before the wipe — once the proven-activity sets are
            // filled, a leftover LIVE verdict would paint a freshly
            // wiped (logged-out) clone green for up to 7 days.
            InstanceStore.clearVerdict(packageName, userID)
            resultLiveData.postValue(getString(R.string.clear_success))
        } catch (e: Exception) {
            Log.e(TAG, "Error clearing APK data: ${e.message}")
            resultLiveData.postValue("Clear failed: ${e.message}")
        }
    }

    
    /**
     * Finds the first virtual user (space) that does NOT yet have [packageName] installed.
     * Instances of the same app are separated purely by virtual user id, so cloning an app
     * one more time = installing it into the first space that lacks it (or a brand-new space).
     */
    fun findCloneTargetUserId(packageName: String): Int {
        val core = BlackBoxCore.get()
        val existingIds = core.users.map { it.id }.sorted()
        for (id in existingIds) {
            if (!core.isInstalled(packageName, id)) {
                return id
            }
        }
        return (existingIds.lastOrNull() ?: -1) + 1
    }

    /**
     * Nhan Ban Ao 1.4: (package, userId) of the instance created by the most
     * recent successful clone through THIS repository instance, so the UI
     * can offer the one-tap "enable notifications for the new instance?"
     * prompt right in the clone flow. Null when the last clone failed (or
     * none ran). Read-and-clear via [consumeLastCloneTarget].
     */
    @Volatile private var lastCloneTarget: Pair<String, Int>? = null

    fun consumeLastCloneTarget(): Pair<String, Int>? {
        val target = lastCloneTarget
        lastCloneTarget = null
        return target
    }

    /**
     * Clones [packageName] (currently installed in [fromUserId]) into another space so the
     * new instance has fully separate data. Prefers cloning from the host copy when the app
     * is installed on the host (keeps split APKs intact); otherwise installs from the APK
     * file of the existing virtual copy.
     */
    fun cloneAppToAnotherSpace(
            packageName: String,
            fromUserId: Int,
            resultLiveData: MutableLiveData<String>,
            displayUserId: Int = fromUserId
    ) {
        lastCloneTarget = null
        try {
            val core = BlackBoxCore.get()
            val targetUser = findCloneTargetUserId(packageName)
            if (!core.users.any { it.id == targetUser }) {
                core.createUser(targetUser)
                // Nhan Ban Ao 1.2: a clone landing in a brand-new space gets a
                // fresh random device identity from birth. Existing spaces
                // keep whatever identity they already have.
                try {
                    DeviceSpoofManager.generateRandomProfile(targetUser)
                } catch (e: Exception) {
                    Log.e(TAG, "Error assigning random identity: ${e.message}")
                }
            }

            val hostHasApp =
                    try {
                        BlackBoxCore.getPackageManager().getInstalledApplications(0)
                                .any { it.packageName == packageName }
                    } catch (e: Exception) {
                        false
                    }

            val installResult =
                    if (hostHasApp) {
                        core.installPackageAsUser(packageName, targetUser)
                    } else {
                        val sourceDir =
                                try {
                                    core.getInstalledApplications(0, fromUserId)
                                            .firstOrNull { it.packageName == packageName }
                                            ?.sourceDir
                                } catch (e: Exception) {
                                    null
                                }
                        val sourceFile = sourceDir?.let { File(it) }
                        if (sourceFile != null && sourceFile.exists()) {
                            core.installPackageAsUser(sourceFile, targetUser)
                        } else {
                            core.installPackageAsUser(packageName, targetUser)
                        }
                    }

            if (installResult.success) {
                updateAppSortList(targetUser, packageName, true)
                // Nhan Ban Ao 1.4: remember the new instance so the UI can
                // ask about its notification switch right away.
                lastCloneTarget = packageName to targetUser
                // Nhan Ban Ao 1.38: recreate-clone path, one shot.
                // (a) Always give the new clone its own numbered label
                // ("Facebook 2") as a custom name -- never merged away
                // by dedupe, and the name itself is restore evidence.
                // (b) Record registry+name+link+grid-order in ONE
                // synchronous commit BEFORE posting success, so the
                // new space survives process death / app update /
                // user.conf loss (21/12: old spaces + all apply()
                // evidence vanished, restore had nothing to work with).
                // (c) Install the photo-picker stub into the new space
                // now, so FB Photo works on first open without waiting
                // for AutoSetup's sweep or the launch-time ensure.
                val cloneLabel = uniqueCloneLabel(packageName, targetUser, displayUserId)
                InstanceStore.recordCloneEvidence(
                        displayUserId = displayUserId,
                        packageName = packageName,
                        targetUserId = targetUser,
                        label = cloneLabel,
                        setCustomName = true
                )
                try {
                    com.onebitmonochrome.blacksbbox.view.gallery
                            .BlackBoxGuestGalleryInstaller
                            .ensureInstalled(BlackBoxCore.getContext(), targetUser)
                } catch (e: Exception) {
                    Log.w(TAG, "clone stub ensure failed: ${e.message}")
                }
                resultLiveData.postValue(getString(R.string.clone_success, targetUser.toString()))
            } else {
                resultLiveData.postValue(
                        getString(R.string.clone_fail, installResult.msg ?: "")
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error cloning app: ${e.message}")
            resultLiveData.postValue(getString(R.string.clone_fail, e.message ?: ""))
        }
    }

    /**
     * Nhan Ban Ao 1.10: a fresh clone normally labels itself
     * "Facebook N" via [instanceIndex] (linked entries in
     * [appendLinkedInstances]), distinct from the main-space "Facebook"
     * and from every other numbered clone. The one way it can still
     * collide — and then be hidden by [dedupeMainGridEntries], which
     * merges same-package + same-label entries — is a stale custom name
     * left on the target space (or a custom name on another instance
     * that happens to equal the new numbered label). When the new
     * instance's display label equals another instance's, give it the
     * first unused "Facebook N" as a custom name so its icon always
     * shows. Labels are computed exactly as the grid computes them for
     * [displayUserId]'s screen: native entry = custom name or plain
     * label, linked entries = custom name or "label + instanceIndex".
     * No collision = nothing is written.
     */
    /**
     * 1.38: the label a fresh clone is born with. Numbered by holder
     * order ("Facebook 2" for the second holder), bumped past any
     * label another instance already shows, so the new card is
     * always distinct on the grid and its custom name doubles as
     * durable restore evidence. Falls back to the package name when
     * the label cannot be read -- evidence must still be written.
     */
    private fun uniqueCloneLabel(
            packageName: String,
            targetUserId: Int,
            displayUserId: Int
    ): String {
        return try {
            val core = BlackBoxCore.get()
            val appInfo = core.getInstalledApplications(0, targetUserId)
                    .firstOrNull { it.packageName == packageName }
            val plainLabel = appInfo?.let { safeLoadAppLabel(it) } ?: packageName
            InstanceStore.getCustomName(packageName, targetUserId)?.let { return it }
            val holders = core.users.map { it.id }.sorted()
                    .filter { core.isInstalled(packageName, it) }
            fun normalize(label: String): String =
                    label.trim().replace(Regex("\\s+"), " ")
                            .lowercase(java.util.Locale.ROOT)
            val otherLabels = holders.filter { it != targetUserId }.map { uid ->
                normalize(
                        InstanceStore.getCustomName(packageName, uid)
                                ?: if (uid == displayUserId) plainLabel
                                else "$plainLabel ${instanceIndex(packageName, uid)}"
                )
            }.toSet()
            var n = maxOf(2, instanceIndex(packageName, targetUserId))
            if (holders.size <= 1 && targetUserId == displayUserId) {
                return plainLabel
            }
            while (normalize("$plainLabel $n") in otherLabels) n++
            "$plainLabel $n"
        } catch (e: Exception) {
            Log.e(TAG, "uniqueCloneLabel failed: ${e.message}")
            packageName
        }
    }

    private fun ensureUniqueCloneLabel(
            packageName: String,
            targetUserId: Int,
            displayUserId: Int
    ) {
        try {
            val core = BlackBoxCore.get()
            val holders = core.users.map { it.id }.sorted()
                    .filter { core.isInstalled(packageName, it) }
            if (holders.size < 2 || targetUserId !in holders) return
            val appInfo = core.getInstalledApplications(0, targetUserId)
                    .firstOrNull { it.packageName == packageName } ?: return
            val plainLabel = safeLoadAppLabel(appInfo)
            fun labelOf(uid: Int): String =
                    InstanceStore.getCustomName(packageName, uid)
                            ?: if (uid == displayUserId) {
                                plainLabel
                            } else {
                                "$plainLabel ${instanceIndex(packageName, uid)}"
                            }
            fun normalize(label: String): String =
                    label.trim().replace(Regex("\\s+"), " ")
                            .lowercase(java.util.Locale.ROOT)
            val otherLabels = holders.filter { it != targetUserId }
                    .map { normalize(labelOf(it)) }.toSet()
            if (normalize(labelOf(targetUserId)) !in otherLabels) return
            var n = 2
            while (normalize("$plainLabel $n") in otherLabels) n++
            InstanceStore.setCustomName(packageName, targetUserId, "$plainLabel $n")
            Log.i(
                    TAG,
                    "ensureUniqueCloneLabel: $packageName@$targetUserId relabelled " +
                            "'$plainLabel $n' to avoid a duplicate grid label"
            )
        } catch (e: Exception) {
            Log.e(TAG, "ensureUniqueCloneLabel failed: ${e.message}")
        }
    }

    private fun scanUser() {
        // Intentionally no longer auto-deletes the last user when it has no apps.
        // Since 1.1 a space can be created explicitly and stay empty on purpose;
        // deleting it here (as a side effect of unrelated install/uninstall calls)
        // made freshly created spaces silently disappear. Spaces are now removed
        // only through the explicit "delete current space" action in MainActivity.
    }

    
    private fun updateAppSortList(userID: Int, pkg: String, isAdd: Boolean) {
        try {
            val savedSortList = AppManager.mRemarkSharedPreferences.getString("AppList$userID", "")

            val sortList = linkedSetOf<String>()
            if (savedSortList != null) {
                sortList.addAll(savedSortList.split(","))
            }

            if (isAdd) {
                sortList.add(pkg)
            } else {
                sortList.remove(pkg)
            }

            AppManager.mRemarkSharedPreferences.edit().apply {
                putString("AppList$userID", sortList.joinToString(","))
                apply()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error updating app sort list: ${e.message}")
        }
    }

    
    fun updateApkOrder(userID: Int, dataList: List<AppInfo>) {
        try {
            AppManager.mRemarkSharedPreferences.edit().apply {
                putString("AppList$userID", dataList.joinToString(",") { it.packageName })
                apply()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error updating APK order: ${e.message}")
        }
    }
}
