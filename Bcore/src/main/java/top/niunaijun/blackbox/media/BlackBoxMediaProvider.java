package top.niunaijun.blackbox.media;

import android.content.ContentProvider;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.OperationApplicationException;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.content.pm.PackageManager;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.provider.MediaStore;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.utils.Slog;

public class BlackBoxMediaProvider extends ContentProvider {
    private static final String TAG = "BlackBoxMediaProvider";

    public static final String METHOD_RESCAN = "rescan";
    public static final String EXTRA_USER_ID = "user_id";

    /**
     * Real MediaStore ids are shifted by this offset in every cursor handed
     * to the guest. Virtual ids are small AUTOINCREMENT values that would
     * otherwise collide with real ids (tapping a real photo would open the
     * virtual file with the same id). Item URIs carrying an offset id are
     * routed straight back to the real item; writes never are.
     *
     * 1.12: lowered from 10^12 to 10^9. Offset ids now fit in a signed int
     * (raw id < 10^9, so offset id < 2*10^9 < 2^31-1): guests that read
     * _id with getInt() (Facebook's picker does) no longer overflow.
     * Virtual AUTOINCREMENT ids stay far below 10^9, so the bands cannot
     * collide in practice.
     */
    private static final long REAL_ID_OFFSET = 1_000_000_000L;

    /**
     * Synthesized thumbnail rows (owner item standing in for a
     * missing real thumbnail) get ids in their own band below the
     * real offset: [SYNTH_THUMB_ID_OFFSET, REAL_ID_OFFSET). Using
     * the owner's guest id as the thumbnail _id (previous behavior)
     * collided with both the owner item id and any real thumbnail
     * whose raw id equals the owner id, so opening the row could
     * show a different photo. A thumbnails URI in this band routes
     * back to the owner item. Owners at or above the band width
     * (raw id >= 250M, not seen on real devices) fall back to the
     * owner guest id.
     */
    private static final long SYNTH_THUMB_ID_OFFSET = 750_000_000L;

    private static boolean isSynthThumbId(long id) {
        return id >= SYNTH_THUMB_ID_OFFSET && id < REAL_ID_OFFSET;
    }

    /** Raw owner id for a synthesized thumbnail id, or -1. */
    private static long synthThumbOwnerRaw(Uri uri) {
        if (!isThumbnailsUri(uri)) {
            return -1L;
        }
        long id = BlackBoxMediaContract.getIdFromUri(uri);
        return isSynthThumbId(id) ? id - SYNTH_THUMB_ID_OFFSET : -1L;
    }

    /**
     * User forced by applyBatch for the duration of the batch. The
     * provider runs in the host process and cannot see the guest
     * session; the stub encodes the session user in operation URIs,
     * and applyBatch pins every nested operation to that one user
     * even if an individual operation URI was crafted differently.
     */
    private static final ThreadLocal<Integer> APPLY_BATCH_USER =
            new ThreadLocal<>();

    private static int effectiveUserId(Uri uri) {
        Integer forced = APPLY_BATCH_USER.get();
        return forced != null ? forced
                : BlackBoxMediaContract.getUserId(uri);
    }

    /** Safety cap for materializing a merged collection in this process. */
    private static final int MAX_MERGED_ROWS = 20000;

    // ------------------------------------------------------------------
    // Mirror-copy materialization (1.12)
    //
    // 1.11 handed real rows _data=null and relied on the guest opening the
    // content URI. Facebook's picker instead loads thumbnails by file
    // path (Fresco path-based), so every real cell stayed grey even
    // though openFile/openTypedAssetFile delegation was correct.
    // Returning the real _data path is not an option: the guest's
    // filesystem hooks redirect /storage/emulated/0 into the virtual
    // tree, so the path would resolve to a missing virtual file (and
    // would break isolation if it did resolve). Instead, rows actually
    // returned to the guest get a full copy inside this user's virtual
    // external tree (Pictures/BlackBoxMirror/), and _data points at the
    // copy. The copy's path contains "/blackbox/", which both the Java
    // (IOCore) and native (IO.cpp) hooks pass through untouched, exactly
    // like virtual rows' _data. Guest edits/deletes can only touch the
    // copy; the real file is never exposed.
    // ------------------------------------------------------------------

    /** Max real rows copied per collection query (item queries exempt).
     * 1.28: 120, not 300 -- copying hundreds of full-size photos
     * synchronously inside the guest's grid query stalls it past
     * the point Facebook Lite gives up and shows a white grid.
     * The first screenful is copied in page order; later rows keep
     * _data=null and load by content URI / item query on select. */
    private static final int MAX_MIRROR_ROWS_PER_QUERY = 120;
    /** LRU ceiling for one user's mirror cache. */
    private static final long MAX_MIRROR_CACHE_BYTES = 512L * 1024 * 1024;
    /**
     * Collection queries do not copy a single item larger than this,
     * whatever its mime type (scrolling a grid must not pull
     * gigabytes); _data stays null for it. An item query -- the guest
     * actually selected it -- always materializes regardless of size
     * or the per-query caps, so posting a chosen large video still
     * works. A cache hit is always handed out: it costs no copy.
     */
    private static final long MAX_MIRROR_ITEM_BYTES_COLLECTION = 32L * 1024 * 1024;
    /** New-copy byte budget per collection query; rest keep _data=null.
     * 1.28: a few large videos used to exhaust the whole budget
     * before any photo on the page got a mirror path. */
    private static final long MAX_MIRROR_COPY_BYTES_PER_QUERY = 96L * 1024 * 1024;
    /**
     * Eviction/sibling cleanup never deletes a copy touched within
     * this window: a cursor handed out moments ago may still be read
     * by path in the guest.
     */
    private static final long MIRROR_EVICT_GRACE_MS = 30L * 60 * 1000;
    /** A failed copy is not retried for this long (per cache key). */
    private static final long MIRROR_FAIL_RETRY_MS = 2L * 60 * 1000;
    private static final String MIRROR_RELATIVE_DIR = "Pictures/BlackBoxMirror";
    /** Serializes mirror copies/eviction across query threads. */
    private static final Object MIRROR_LOCK = new Object();
    /** Cache key -> last copy-failure time; guarded by MIRROR_LOCK. */
    private static final Map<String, Long> MIRROR_FAILURES = new HashMap<>();
    /** 1.13: last eviction scan per user (picker speed throttle). */
    private static final Map<Integer, Long> MIRROR_LAST_EVICT_MS = new HashMap<>();
    private static final long MIRROR_EVICT_THROTTLE_MS = 5L * 60 * 1000;

    // ------------------------------------------------------------------
    // 1.13 diagnostics (tag BBXMediaDiag, Slog.i = always on). One line
    // per query + first-20/exception lines for open/getType/loadThumbnail.
    // Never logs file names, full paths, bucket names, selection literals
    // or GPS -- only route/volume/shape/counts/reasons.
    // ------------------------------------------------------------------
    static final String DIAG_TAG = "BBXMediaDiag";
    private static final AtomicBoolean DIAG_PERMS_LOGGED = new AtomicBoolean(false);
    private static final Map<String, AtomicInteger> DIAG_CALL_COUNTS =
            new java.util.concurrent.ConcurrentHashMap<>();

    static final class DiagStats {
        int realRows;
        int virtualRows;
        int mergedRows;
        int eligible;
        int copied;
        int cacheHit;
        final Map<String, Integer> missReasons = new LinkedHashMap<>();
        String firstDataKind = "none";
        boolean firstDataExists;

        void miss(String reason) {
            Integer count = missReasons.get(reason);
            missReasons.put(reason, count == null ? 1 : count + 1);
        }
    }

    private static final ThreadLocal<DiagStats> DIAG_STATS = new ThreadLocal<>();

    private void diagPermissionSnapshotOnce() {
        if (!DIAG_PERMS_LOGGED.compareAndSet(false, true) || getContext() == null) {
            return;
        }
        try {
            Slog.i(DIAG_TAG, "host perms images=" + hasPerm("android.permission.READ_MEDIA_IMAGES")
                    + " video=" + hasPerm("android.permission.READ_MEDIA_VIDEO")
                    + " visual=" + hasPerm("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
                    + " readExternal=" + hasPerm("android.permission.READ_EXTERNAL_STORAGE")
                    + " allFiles=" + (Build.VERSION.SDK_INT >= 30
                            && Environment.isExternalStorageManager())
                    + " sdk=" + Build.VERSION.SDK_INT);
        } catch (Throwable e) {
            Slog.i(DIAG_TAG, "host perms snapshot failed: " + e.getClass().getSimpleName());
        }
    }

    private boolean hasPerm(String permission) {
        try {
            return getContext().checkSelfPermission(permission)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable e) {
            return false;
        }
    }

    private static String idBand(Uri uri) {
        long id = BlackBoxMediaContract.getIdFromUri(uri);
        if (id >= REAL_ID_OFFSET) {
            return "offset";
        }
        if (isSynthThumbId(id)) {
            return "synth-thumb";
        }
        return id > 0 ? "raw" : "collection";
    }

    /**
     * Diag-safe mode/mime/size: guest-supplied strings are never
     * logged verbatim (a mode or mime argument can carry arbitrary
     * text). Only whitelisted modes, mime categories and WxH sizes
     * survive.
     */
    private static String diagModeOrMime(String modeOrMime) {
        if (modeOrMime == null) {
            return null;
        }
        if (modeOrMime.matches("\\d{1,6}x\\d{1,6}")) {
            return modeOrMime;
        }
        switch (modeOrMime) {
            case "r":
            case "rt":
            case "w":
            case "wa":
            case "rw":
            case "rwt":
            case "ok":
            case "null":
            case "EX":
            case "ok-virtual":
            case "ok-real":
            case "ok-fullsize":
                return modeOrMime;
            default:
                break;
        }
        int slash = modeOrMime.indexOf('/');
        if (slash > 0) {
            String category = modeOrMime.substring(0, slash)
                    .toLowerCase(Locale.ROOT);
            if ("image".equals(category) || "video".equals(category)
                    || "audio".equals(category) || "text".equals(category)
                    || "application".equals(category)) {
                return category + "/*";
            }
        }
        return "other";
    }

    /** First-20, then 1-in-100, plus every-exception diag line. */
    private static void diagCall(String method, Uri uri, String modeOrMime,
                                 String result, Throwable error) {
        AtomicInteger counter = DIAG_CALL_COUNTS.get(method);
        if (counter == null) {
            counter = new AtomicInteger();
            DIAG_CALL_COUNTS.put(method, counter);
        }
        int n = counter.incrementAndGet();
        if (n <= 20 || n % 100 == 0 || error != null) {
            String safeMode = diagModeOrMime(modeOrMime);
            top.niunaijun.blackbox.fake.PickerIntentRouter.diagFile(
                    "provider " + method + " #" + n + " band=" + idBand(uri)
                    + " path=" + (uri == null ? "null" : uri.getPath())
                    + " mode/mime=" + safeMode
                    + " -> " + diagModeOrMime(result)
                    + (error != null ? " EX " + error.getClass().getSimpleName() : ""));
            Slog.i(DIAG_TAG, method + " #" + n + " band=" + idBand(uri)
                    + " volume=" + BlackBoxMediaContract.volumeOf(uri)
                    + (safeMode != null ? " mode/mime=" + safeMode : "")
                    + " -> " + diagModeOrMime(result)
                    + (error != null ? " EX " + error.getClass().getSimpleName() : ""));
        }
    }

    private static final AtomicInteger DIAG_QUERY_COUNT = new AtomicInteger();

    private void diagQuery(String route, Uri uri, String[] projection,
                           String sortOrder, long startMs, Cursor cursor,
                           Throwable error) {
        diagPermissionSnapshotOnce();
        DiagStats stats = DIAG_STATS.get();
        DIAG_STATS.remove();
        // Sampled: picker scrolling fires a query per page; logging
        // every one floods logcat and leaks query cadence/shape.
        int queryNumber = DIAG_QUERY_COUNT.incrementAndGet();
        if (error == null && queryNumber > 20 && queryNumber % 50 != 0) {
            return;
        }
        boolean projData = false;
        if (projection != null) {
            for (String column : projection) {
                if (isDataColumnExpr(column)) {
                    projData = true;
                    break;
                }
            }
        }
        String[] term = parseSortTerm(sortOrder);
        if (term != null && !BlackBoxMediaContract.isSafeSortOrder(sortOrder)) {
            // Never log a guest-invented sort column verbatim.
            term = new String[]{"other", term[1]};
        }
        int[] limitOffset = parseLimitOffset(sortOrder);
        int cursorRows = -1;
        if (cursor != null) {
            try {
                cursorRows = cursor.getCount();
            } catch (Throwable ignored) {
                cursorRows = -1;
            }
        }
        Slog.i(DIAG_TAG, "query route=" + route
                + " volume=" + BlackBoxMediaContract.volumeOf(uri)
                + " band=" + idBand(uri)
                + " projData=" + projData
                + " sort=" + (term != null ? term[0] + "/" + term[1] : "none")
                + " limit=" + (limitOffset != null ? limitOffset[0] : -1)
                + " offset=" + (limitOffset != null ? limitOffset[1] : 0)
                + " rows real=" + (stats != null ? stats.realRows : -1)
                + " virtual=" + (stats != null ? stats.virtualRows : -1)
                + " merged=" + (stats != null ? stats.mergedRows : cursorRows)
                + " eligible=" + (stats != null ? stats.eligible : 0)
                + " copied=" + (stats != null ? stats.copied : 0)
                + " cacheHit=" + (stats != null ? stats.cacheHit : 0)
                + " miss=" + (stats != null && !stats.missReasons.isEmpty()
                        ? stats.missReasons.toString() : "{}")
                + " firstData=" + (stats != null ? stats.firstDataKind : "none")
                + " firstExists=" + (stats != null && stats.firstDataExists)
                + " ms=" + (System.currentTimeMillis() - startMs)
                + (error != null ? " EX " + error.getClass().getSimpleName() : ""));
    }

    private static String routeOf(Uri uri, String[] projection, String selection) {
        if (BlackBoxMediaContract.getIdFromUri(uri) >= REAL_ID_OFFSET) {
            return "real-item";
        }
        if (isThumbnailsCollectionUri(uri)) {
            return "thumbnails";
        }
        if (isCollectionUri(uri)) {
            return isBucketQuery(projection, selection) ? "bucket" : "merged";
        }
        if (isDownloadsCollectionUri(uri)) {
            return "downloads";
        }
        return isItemUri(uri) ? "item" : "virtual";
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Nullable
    @Override
    public Cursor query(@NonNull Uri uri,
                        @Nullable String[] projection,
                        @Nullable String selection,
                        @Nullable String[] selectionArgs,
                        @Nullable String sortOrder) {
        long startMs = System.currentTimeMillis();
        try {
            Cursor cursor = queryInternal(uri, projection, selection,
                    selectionArgs, sortOrder);
            // Peek mirror stats before diagQuery consumes them.
            DiagStats peekStats = DIAG_STATS.get();
            // 1.30: unsampled file log of EVERY query, every route,
            // incl. calling/app package -- 1.29 priority toast never
            // appeared, so either the grid query never reaches this
            // provider or isDiagGuest() is false in this process.
            try {
                top.niunaijun.blackbox.fake.PickerIntentRouter.diagFile(
                        "provider query route=" + routeOf(uri, projection, selection)
                        + " path=" + uri.getPath()
                        + " rows=" + (cursor == null ? -1 : cursor.getCount())
                        + " calling=" + getCallingPackage()
                        + " app=" + top.niunaijun.blackbox.app.BActivityThread.getAppPackageName()
                        + " diagGuest=" + top.niunaijun.blackbox.fake.PickerIntentRouter.isDiagGuest()
                        + " real=" + (peekStats != null ? peekStats.realRows : -1)
                        + " virtual=" + (peekStats != null ? peekStats.virtualRows : -1)
                        + " copy=" + (peekStats != null ? peekStats.copied : -1)
                        + " cache=" + (peekStats != null ? peekStats.cacheHit : -1)
                        + " miss=" + (peekStats != null ? peekStats.missReasons : null)
                        + " dataDau=" + (peekStats != null ? peekStats.firstDataKind : "?")
                        + "/" + (peekStats != null && peekStats.firstDataExists)
                        + " loc=" + selection
                        + " args=" + java.util.Arrays.toString(selectionArgs)
                        + " xep=" + sortOrder
                        + " cot=" + java.util.Arrays.toString(projection));
            } catch (Throwable ignored) {
            }
            diagQuery(routeOf(uri, projection, selection), uri, projection,
                    sortOrder, startMs, cursor, null);
            // 1.28 diagnosis: one summary toast for grid-like
            // collection queries (the LIMIT 1 cover query is known
            // good and only flooded the toast queue in 1.27, hiding
            // the grid query). Rows + mirror copied/cache/miss +
            // first _data kind distinguish "0 rows returned" from
            // "rows returned but _data null/discarded".
            try {
                // 1.29: also cover thumbnails/downloads routes -- a
                // grid fed from those never toasted in 1.28, so the
                // white grid could not be told apart from a query
                // that never reached this provider. Priority toast
                // owns the queue ~12s (permission chatter dropped).
                // 1.30: no isDiagGuest() gate -- in the provider
                // process getAppPackageName() may be the host, which
                // would silently suppress every grid toast (1.29).
                if (isCollectionUri(uri) || isThumbnailsCollectionUri(uri)
                        || isDownloadsCollectionUri(uri)) {
                    int rows = cursor == null ? -1 : cursor.getCount();
                    int[] limitOffset = parseLimitOffset(sortOrder);
                    boolean coverQuery = limitOffset != null && limitOffset[0] == 1;
                    if (!coverQuery) {
                        top.niunaijun.blackbox.fake.PickerIntentRouter.diagPriority(
                                "Lưới ảnh[" + routeOf(uri, projection, selection)
                                        + "]: " + rows + " dòng "
                                        + uri.getPath()
                                        + " | thật=" + (peekStats != null ? peekStats.realRows : -1)
                                        + " ảo=" + (peekStats != null ? peekStats.virtualRows : -1)
                                        + " copy=" + (peekStats != null ? peekStats.copied : -1)
                                        + " cache=" + (peekStats != null ? peekStats.cacheHit : -1)
                                        + " miss=" + (peekStats != null ? peekStats.missReasons : null)
                                        + " dataĐầu=" + (peekStats != null ? peekStats.firstDataKind : "?")
                                        + "/" + (peekStats != null && peekStats.firstDataExists)
                                        + " | lọc=" + selection
                                        + " | args=" + java.util.Arrays.toString(selectionArgs)
                                        + " | xếp=" + sortOrder
                                        + " | cột=" + java.util.Arrays.toString(projection));
                    }
                }
            } catch (Throwable ignored) {
            }
            return cursor;
        } catch (RuntimeException e) {
            diagQuery(routeOf(uri, projection, selection), uri, projection,
                    sortOrder, startMs, null, e);
            top.niunaijun.blackbox.fake.PickerIntentRouter.diagFile(
                    "provider query EX route=" + routeOf(uri, projection, selection)
                    + " path=" + uri.getPath() + " " + e.getClass().getSimpleName()
                    + " loc=" + selection + " xep=" + sortOrder);
            throw e;
        }
    }

    @Nullable
    private Cursor queryInternal(@NonNull Uri uri,
                        @Nullable String[] projection,
                        @Nullable String selection,
                        @Nullable String[] selectionArgs,
                        @Nullable String sortOrder) {
        int userId = effectiveUserId(uri);
        long id = BlackBoxMediaContract.getIdFromUri(uri);
        long synthOwnerRaw = synthThumbOwnerRaw(uri);
        if (synthOwnerRaw >= 0) {
            // Synthesized thumbnail id: serve the owner item in
            // thumbnail shape, never the real thumbnail that happens
            // to share a numeric id.
            String[] columns = ensureDataColumn(thumbnailColumns(uri, projection));
            List<Row> rows = new ArrayList<>();
            Row synthesized = synthesizeThumbnailRow(uri, columns, synthOwnerRaw,
                    stripKindSelection(selection, selectionArgs).kindValue);
            if (synthesized != null) {
                rows.add(synthesized);
            }
            return finishMerged(rows, columns, null, uri, userId, true);
        }
        if (id >= REAL_ID_OFFSET) {
            // Offset id handed out by a merged collection cursor: this is a
            // real item, read it (read-only) from the real MediaStore.
            return queryRealItem(uri, projection, selection, selectionArgs, sortOrder, userId);
        }
        // Item URI whose id is not in the virtual store (e.g. a real photo the
        // guest picked from the system gallery): read it from the real
        // MediaStore through the host resolver instead of returning empty.
        // A virtual entry always wins over a real item with the same raw id.
        if (isItemUri(uri) && findVirtualEntry(userId, uri) == null) {
            // Materialize like queryRealItem: returning the raw real cursor
            // leaked the real _data path and handed out a non-offset _id
            // that later item URIs would resolve against the virtual store.
            Cursor realCursor = queryRealItemMaterialized(uri,
                    BlackBoxMediaContract.toPublicUri(uri),
                    projection, selection, selectionArgs, sortOrder, userId);
            if (realCursor != null) {
                return realCursor;
            }
            Slog.w(TAG, "query: virtual miss and real MediaStore fallback failed band="
                    + idBand(uri) + ", returning empty virtual cursor");
        }
        if (isThumbnailsCollectionUri(uri)) {
            return queryRealThumbnails(uri, projection, selection, selectionArgs, sortOrder,
                    userId);
        }
        if (isCollectionUri(uri)) {
            // Gallery/picker queries hit the collection URI, not item URIs.
            // Serving the virtual library only here is what made the picker
            // show "no photos on this device" (1.8 only fell back per item).
            // Merge the real library (read-only, offset ids) with the
            // virtual one so in-box captures still show up.
            if (isBucketQuery(projection, selection)) {
                // 1.13: augmented projection (bare _id/_size/date_modified
                // alongside the aggregates) so the album cover row can be
                // mirror-copied; literal _id rewritten to raw for real side.
                OwnerSelection realSel = rewriteLiteralIdSelection(selection, selectionArgs);
                Cursor realCursor = queryRealMediaStore(uri,
                        sanitizeProjection(augmentedProjection(
                                ensureDataColumn(columnsOf(projection)), uri)),
                        realSel.selection,
                        adjustOffsetArgs(realSel.selection, realSel.args),
                        sourceSortOrder(sortOrder));
                return mergeBucketRows(realCursor, userId, uri, projection, sortOrder,
                        selection, selectionArgs);
            }
            return queryMergedCollection(uri, projection, selection, selectionArgs, sortOrder,
                    userId, true);
        }
        if (isDownloadsCollectionUri(uri)) {
            return queryMergedCollection(uri, projection, selection, selectionArgs, sortOrder,
                    userId, false);
        }
        // 1.13: force _data into the output shape even when the guest
        // did not project it (path-based loaders read it by name).
        return BlackBoxMediaStore.query(userId, uri,
                ensureDataColumn(columnsOf(projection)),
                selection, selectionArgs, sortOrder);
    }

    /**
     * Bundle form of query (API 26+; Facebook targets far newer). The
     * framework default drops QUERY_ARG_SQL_GROUP_BY, which album/bucket
     * queries rely on, so unpack the arguments ourselves and route through
     * the same merged-collection path as the 5-arg form.
     */
    @Nullable
    @Override
    public Cursor query(@NonNull Uri uri, @Nullable String[] projection,
                        @Nullable Bundle queryArgs, @Nullable CancellationSignal signal) {
        if (queryArgs == null) {
            return query(uri, projection, null, null, null);
        }
        String selection = queryArgs.getString(ContentResolver.QUERY_ARG_SQL_SELECTION);
        String[] selectionArgs = queryArgs.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS);
        String sortOrder = queryArgs.getString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER);
        if (sortOrder == null) {
            String[] sortColumns = queryArgs.getStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS);
            if (sortColumns != null && sortColumns.length > 0) {
                int direction = queryArgs.getInt(ContentResolver.QUERY_ARG_SORT_DIRECTION,
                        ContentResolver.QUERY_SORT_DIRECTION_DESCENDING);
                StringBuilder builder = new StringBuilder();
                for (String column : sortColumns) {
                    // Sort columns are spliced into SQL: only plain
                    // whitelisted column names may pass.
                    if (column == null
                            || !BlackBoxMediaContract.isSafeSortOrder(column)
                            || column.contains(",")
                            || column.toLowerCase(Locale.ROOT).contains("limit")) {
                        continue;
                    }
                    if (builder.length() > 0) {
                        builder.append(", ");
                    }
                    builder.append(column.trim());
                }
                if (builder.length() > 0) {
                    builder.append(direction == ContentResolver.QUERY_SORT_DIRECTION_ASCENDING
                            ? " ASC" : " DESC");
                    sortOrder = builder.toString();
                }
            }
        }
        // 1.30: bundle-form entry, every call (FB targets API 26+,
        // so the grid query most likely arrives here first).
        top.niunaijun.blackbox.fake.PickerIntentRouter.diagFile(
                "provider bundle-query path=" + uri.getPath()
                + " keys=" + queryArgs.keySet()
                + " loc=" + selection
                + " args=" + java.util.Arrays.toString(selectionArgs)
                + " xep=" + sortOrder
                + " cot=" + java.util.Arrays.toString(projection));
        String groupBy = queryArgs.getString(ContentResolver.QUERY_ARG_SQL_GROUP_BY);
        if (groupBy != null && isCollectionUri(uri)) {
            long bundleStartMs = System.currentTimeMillis();
            int userId = effectiveUserId(uri);
            Cursor realCursor = null;
            ContentResolver resolver = hostResolver();
            // Pagination is applied once, on the merged rows in
            // finishMerged; the real source must return the first
            // (limit + offset) rows with no offset, otherwise page 2+
            // skips rows twice. Same for a LIMIT/OFFSET embedded in the
            // SQL sort order.
            int bundleLimit = queryArgs.getInt(ContentResolver.QUERY_ARG_LIMIT, -1);
            int bundleOffset = Math.max(0,
                    queryArgs.getInt(ContentResolver.QUERY_ARG_OFFSET, 0));
            String mergedSortOrder = sortOrder;
            if (bundleLimit >= 0 && parseLimitOffset(sortOrder) == null) {
                mergedSortOrder = (sortOrder == null ? "" : sortOrder + " ")
                        + "LIMIT " + bundleLimit
                        + (bundleOffset > 0 ? " OFFSET " + bundleOffset : "");
            }
            String having = queryArgs.getString(
                    ContentResolver.QUERY_ARG_SQL_HAVING);
            boolean forwardable = BlackBoxMediaContract.isSafeSelection(selection)
                    && BlackBoxMediaContract.isSafeSortOrder(sortOrder)
                    && BlackBoxMediaContract.isSafeSortOrder(groupBy)
                    && !groupBy.toLowerCase(Locale.ROOT).contains("limit")
                    && BlackBoxMediaContract.isSafeSelection(having);
            if (resolver != null && forwardable) {
                try {
                    // Whitelist bundle: only the SQL keys we have
                    // validated are forwarded. In particular the
                    // MATCH_TRASHED / MATCH_PENDING / MATCH_FAVORITE
                    // query args (and any other guest key) never
                    // reach the real provider, so a guest cannot ask
                    // for trashed/pending real items. Selection args
                    // may carry offset ids; the real provider wants
                    // raw ids, exactly like the 5-arg query path.
                    Bundle realArgs = new Bundle();
                    OwnerSelection realSel =
                            rewriteLiteralIdSelection(selection, selectionArgs);
                    realArgs.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                            realSel.selection);
                    realArgs.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                            adjustOffsetArgs(realSel.selection, realSel.args));
                    realArgs.putString(ContentResolver.QUERY_ARG_SQL_GROUP_BY,
                            groupBy);
                    if (having != null) {
                        realArgs.putString(ContentResolver.QUERY_ARG_SQL_HAVING,
                                having);
                    }
                    if (bundleLimit >= 0) {
                        long sourceLimit = (long) bundleLimit + bundleOffset;
                        realArgs.putInt(ContentResolver.QUERY_ARG_LIMIT,
                                (int) Math.min(sourceLimit, MAX_MERGED_ROWS));
                        realArgs.putInt(ContentResolver.QUERY_ARG_OFFSET, 0);
                    }
                    if (sortOrder != null) {
                        realArgs.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                                sourceSortOrder(sortOrder));
                    }
                    realCursor = resolver.query(BlackBoxMediaContract.toPublicUri(uri),
                            sanitizeProjection(augmentedProjection(
                                    ensureDataColumn(columnsOf(projection)), uri)),
                            realArgs, signal);
                } catch (Exception e) {
                    Slog.w(TAG, "bucket query fallback failed band=" + idBand(uri)
                            + ": " + e.getClass().getSimpleName());
                }
            }
            Cursor bucketCursor = mergeBucketRows(realCursor, userId, uri, projection,
                    mergedSortOrder, selection, selectionArgs);
            diagQuery("bundle-bucket", uri, projection, mergedSortOrder,
                    bundleStartMs, bucketCursor, null);
            top.niunaijun.blackbox.fake.PickerIntentRouter.diagFile(
                    "provider bundle-bucket path=" + uri.getPath()
                    + " rows=" + (bucketCursor == null ? -1 : bucketCursor.getCount())
                    + " groupBy=" + groupBy + " loc=" + selection
                    + " xep=" + mergedSortOrder);
            return bucketCursor;
        }
        int limit = queryArgs.getInt(ContentResolver.QUERY_ARG_LIMIT, -1);
        int offset = Math.max(0, queryArgs.getInt(ContentResolver.QUERY_ARG_OFFSET, 0));
        // 1.28: do not append a second LIMIT when the SQL sort
        // order already carries one -- "date_added DESC LIMIT n
        // LIMIT n" is an unsafe sort, which silently replaced the
        // guest's ordering/limit on the real side.
        if (limit >= 0 && parseLimitOffset(sortOrder) == null) {
            sortOrder = (sortOrder == null ? "" : sortOrder + " ")
                    + "LIMIT " + limit + (offset > 0 ? " OFFSET " + offset : "");
        }
        return query(uri, projection, selection, selectionArgs, sortOrder);
    }

    @Nullable
    @Override
    public String getType(@NonNull Uri uri) {
        String type = null;
        try {
            int userId = effectiveUserId(uri);
            long synthOwnerRaw = synthThumbOwnerRaw(uri);
            if (synthOwnerRaw >= 0) {
                type = getRealMediaStoreType(ownerItemUri(uri, synthOwnerRaw));
            } else if (BlackBoxMediaContract.getIdFromUri(uri) >= REAL_ID_OFFSET) {
                type = getRealMediaStoreType(realItemUri(uri));
            } else if (isItemUri(uri) && findVirtualEntry(userId, uri) == null) {
                type = getRealMediaStoreType(uri);
            } else {
                type = BlackBoxMediaStore.getType(userId, uri);
            }
            if (type == null) {
                // 1.13: collection-shaped fallback instead of null --
                // a null type makes several guest loaders give up on
                // the cell entirely.
                type = fallbackTypeFor(uri);
            }
            diagCall("getType", uri, null, type == null ? "null" : type, null);
            return type;
        } catch (RuntimeException e) {
            diagCall("getType", uri, null, "EX", e);
            throw e;
        }
    }

    /** Dir/item mime by collection shape; null only for unknown shapes. */
    @Nullable
    private static String fallbackTypeFor(Uri uri) {
        boolean item = isItemUri(uri);
        if (BlackBoxMediaContract.isVideosUri(uri)
                || (isThumbnailsUri(uri) && uri.getPathSegments().size() >= 2
                        && "video".equals(uri.getPathSegments().get(1)))) {
            return item ? "video/*" : "vnd.android.cursor.dir/video";
        }
        if (isThumbnailsUri(uri) || BlackBoxMediaContract.isImagesUri(uri)) {
            return item ? "image/*" : "vnd.android.cursor.dir/image";
        }
        if (isDownloadsUri(uri)) {
            return item ? "*/*" : "vnd.android.cursor.dir/download";
        }
        if (BlackBoxMediaContract.isFilesUri(uri)) {
            return item ? "*/*" : "vnd.android.cursor.dir/file";
        }
        return null;
    }

    @Nullable
    @Override
    public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) {
        if (isThumbnailsUri(uri)) {
            // No virtual thumbnails table: never let a thumbnails write
            // land in the global virtual media store.
            Slog.w(TAG, "insert refused for thumbnails band=" + idBand(uri));
            return null;
        }
        if (BlackBoxMediaContract.getIdFromUri(uri) >= REAL_ID_OFFSET) {
            // Offset id = real item: writes never reach the real store.
            Slog.w(TAG, "insert refused for real (offset-id) band=" + idBand(uri));
            return null;
        }
        try {
            Uri insertedUri = BlackBoxMediaStore.insert(effectiveUserId(uri), uri, values != null ? values : new ContentValues());
            notifyMediaChange(uri);
            return insertedUri;
        } catch (Exception e) {
            Slog.w(TAG, "insert failed band=" + idBand(uri) + ": " + e.getClass().getSimpleName());
            return null;
        }
    }

    @Override
    public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) {
        if (isThumbnailsUri(uri)) {
            // A selection-less thumbnails delete must not wipe the
            // virtual media store.
            Slog.w(TAG, "delete refused for thumbnails band=" + idBand(uri));
            return 0;
        }
        if (BlackBoxMediaContract.getIdFromUri(uri) >= REAL_ID_OFFSET) {
            // Explicit gate: a real (offset-id) item is read-only. Do not
            // rely on the virtual DB simply not matching the id.
            Slog.w(TAG, "delete refused for real (offset-id) band=" + idBand(uri));
            return 0;
        }
        int deleted = BlackBoxMediaStore.delete(effectiveUserId(uri), uri, selection, selectionArgs);
        if (deleted > 0) {
            notifyMediaChange(uri);
        }
        return deleted;
    }

    @Override
    public int update(@NonNull Uri uri,
                      @Nullable ContentValues values,
                      @Nullable String selection,
                      @Nullable String[] selectionArgs) {
        if (isThumbnailsUri(uri)) {
            Slog.w(TAG, "update refused for thumbnails band=" + idBand(uri));
            return 0;
        }
        if (BlackBoxMediaContract.getIdFromUri(uri) >= REAL_ID_OFFSET) {
            // Explicit gate, same as delete: real items are read-only.
            Slog.w(TAG, "update refused for real (offset-id) band=" + idBand(uri));
            return 0;
        }
        int updated = BlackBoxMediaStore.update(effectiveUserId(uri), uri, values != null ? values : new ContentValues(), selection, selectionArgs);
        if (updated > 0) {
            notifyMediaChange(uri);
        }
        return updated;
    }

    @Nullable
    @Override
    public ParcelFileDescriptor openFile(@NonNull Uri uri, @NonNull String mode)
            throws FileNotFoundException {
        try {
            ParcelFileDescriptor descriptor = openFileInternal(uri, mode);
            diagCall("openFile", uri, mode,
                    descriptor != null ? "ok" : "null", null);
            // 1.19 diagnosis: gallery rows exist (58) but cells stay
            // blank on the real phone — show whether file opens work.
            top.niunaijun.blackbox.fake.PickerIntentRouter.diag(
                    "Mở file ảnh: " + (descriptor != null ? "OK" : "rỗng"));
            return descriptor;
        } catch (FileNotFoundException e) {
            diagCall("openFile", uri, mode, "EX", e);
            top.niunaijun.blackbox.fake.PickerIntentRouter.diag(
                    "Mở file ảnh: LỖI " + e.getClass().getSimpleName());
            throw e;
        }
    }

    private ParcelFileDescriptor openFileInternal(Uri uri, String mode)
            throws FileNotFoundException {
        int userId = effectiveUserId(uri);
        long synthOwnerRaw = synthThumbOwnerRaw(uri);
        if (synthOwnerRaw >= 0) {
            return openRealMediaStoreFile(ownerItemUri(uri, synthOwnerRaw), mode);
        }
        if (BlackBoxMediaContract.getIdFromUri(uri) >= REAL_ID_OFFSET) {
            return openRealMediaStoreFile(realItemUri(uri), mode);
        }
        if (isItemUri(uri) && findVirtualEntry(userId, uri) == null) {
            return openRealMediaStoreFile(uri, mode);
        }
        try {
            return BlackBoxMediaStore.openFile(userId, uri, mode);
        } catch (Exception e) {
            // Virtual entry exists but its file is gone/unreadable: last
            // resort is the real item with the same id (read-only).
            Slog.w(TAG, "openFile: virtual open failed band=" + idBand(uri)
                    + ": " + e.getClass().getSimpleName() + ", trying real MediaStore fallback");
            if (isItemUri(uri)) {
                try {
                    return openRealMediaStoreFile(uri, mode);
                } catch (FileNotFoundException realError) {
                    realError.addSuppressed(e);
                    throw realError;
                }
            }
            FileNotFoundException failure =
                    new FileNotFoundException("Virtual open failed: " + e);
            failure.initCause(e);
            throw failure;
        }
    }

    /** Read modes guests use: "r" and "rt" (truncate-read alias). */
    private static boolean isReadMode(String mode) {
        return "r".equals(mode) || "rt".equals(mode);
    }

    /**
     * Thumbnails: ContentResolver.loadThumbnail() in the guest lands here
     * (via the default loadThumbnail -> openTypedAssetFile with EXTRA_SIZE).
     * Delegate real items to the real MediaProvider so the picker gets fast
     * thumbnails instead of decoding full-size photos; virtual items keep
     * the default openFile path. Read-only, like openFile above.
     */
    @Nullable
    @Override
    public AssetFileDescriptor openAssetFile(@NonNull Uri uri, @NonNull String mode)
            throws FileNotFoundException {
        try {
            AssetFileDescriptor descriptor = openAssetFileInternal(uri, mode);
            diagCall("openAssetFile", uri, mode,
                    descriptor != null ? "ok" : "null", null);
            return descriptor;
        } catch (FileNotFoundException e) {
            diagCall("openAssetFile", uri, mode, "EX", e);
            throw e;
        }
    }

    private AssetFileDescriptor openAssetFileInternal(Uri uri, String mode)
            throws FileNotFoundException {
        Uri realUri = realItemUriIfReal(uri);
        Exception delegateError = null;
        if (realUri != null && isReadMode(mode)) {
            ContentResolver resolver = hostResolver();
            if (resolver != null) {
                try {
                    AssetFileDescriptor descriptor =
                            resolver.openAssetFileDescriptor(realUri, "r");
                    if (descriptor != null) {
                        return descriptor;
                    }
                } catch (Exception e) {
                    delegateError = e;
                    Slog.w(TAG, "openAssetFile delegate failed band=" + idBand(uri)
                            + ": " + e.getClass().getSimpleName());
                }
            }
        }
        try {
            AssetFileDescriptor descriptor = super.openAssetFile(uri, mode);
            if (descriptor == null) {
                FileNotFoundException failure =
                        new FileNotFoundException("No asset (null descriptor)");
                if (delegateError != null) {
                    failure.initCause(delegateError);
                }
                throw failure;
            }
            return descriptor;
        } catch (FileNotFoundException e) {
            if (delegateError != null && e.getCause() == null) {
                e.initCause(delegateError);
            }
            throw e;
        }
    }

    @Nullable
    @Override
    public AssetFileDescriptor openTypedAssetFile(@NonNull Uri uri, @NonNull String mimeType,
                                                  @Nullable Bundle opts)
            throws FileNotFoundException {
        try {
            AssetFileDescriptor descriptor =
                    openTypedAssetFileInternal(uri, mimeType, opts);
            diagCall("openTypedAssetFile", uri, mimeType,
                    descriptor != null ? "ok" : "null", null);
            return descriptor;
        } catch (FileNotFoundException e) {
            diagCall("openTypedAssetFile", uri, mimeType, "EX", e);
            throw e;
        }
    }

    private AssetFileDescriptor openTypedAssetFileInternal(Uri uri, String mimeType,
                                                  @Nullable Bundle opts)
            throws FileNotFoundException {
        Uri realUri = realItemUriIfReal(uri);
        Exception delegateError = null;
        if (realUri != null) {
            ContentResolver resolver = hostResolver();
            if (resolver != null) {
                try {
                    AssetFileDescriptor descriptor =
                            resolver.openTypedAssetFileDescriptor(realUri, mimeType, opts);
                    if (descriptor != null) {
                        return descriptor;
                    }
                } catch (Exception e) {
                    delegateError = e;
                    Slog.w(TAG, "openTypedAssetFile delegate failed band="
                            + idBand(uri) + ": " + e.getClass().getSimpleName());
                }
            }
        }
        // Delegate unavailable/failed (or virtual item): serve the
        // full-size file through openAssetFile instead of
        // super.openTypedAssetFile, whose mime-type check against
        // getType() can throw and leave the picker with nothing.
        // A full-size decode beats a grey cell.
        try {
            AssetFileDescriptor fullSize = openAssetFile(uri, "r");
            if (fullSize == null) {
                throw new FileNotFoundException("No asset (null descriptor)");
            }
            return fullSize;
        } catch (FileNotFoundException e) {
            if (delegateError != null && e.getCause() == null) {
                e.initCause(delegateError);
            }
            throw e;
        }
    }

    /**
     * 1.13: explicit loadThumbnail (API 29+). The framework default
     * routes through openTypedAssetFile(EXTRA_SIZE), which several
     * guest loaders never reach; delegate straight to the host
     * resolver for real items, and decode full-size (sampled) when
     * the delegate fails. Virtual items keep the default path.
     */
    // No @Override: the SDK stub hides ContentProvider.loadThumbnail,
    // but the framework dispatches to this exact signature at runtime
    // (API 29+); declaring it here overrides it in the guest process.
    @Nullable
    public Bitmap loadThumbnail(@NonNull Uri uri, @Nullable Size size,
                                @Nullable CancellationSignal signal)
            throws IOException {
        // Null/huge sizes must not crash or OOM this process: a
        // thumbnail never needs more than 2048px on a side.
        Size target = cappedThumbnailSize(size);
        Uri realUri = realItemUriIfReal(uri);
        if (realUri == null || Build.VERSION.SDK_INT < 29) {
            // Virtual item: decode its own file sampled (the framework
            // default would do the same via openTypedAssetFile).
            ParcelFileDescriptor descriptor = null;
            try {
                descriptor = openFile(uri, "r");
                Bitmap bitmap = decodeSampled(descriptor, target);
                diagCall("loadThumbnail", uri, target.getWidth() + "x" + target.getHeight(),
                        bitmap != null ? "ok-virtual" : "null", null);
                return bitmap;
            } catch (IOException e) {
                diagCall("loadThumbnail", uri, target.getWidth() + "x" + target.getHeight(),
                        "EX", e);
                throw e;
            } finally {
                if (descriptor != null) {
                    try {
                        descriptor.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        Exception delegateError = null;
        ContentResolver resolver = hostResolver();
        if (resolver != null) {
            try {
                Bitmap bitmap = resolver.loadThumbnail(realUri, target, signal);
                if (bitmap != null) {
                    diagCall("loadThumbnail", uri,
                            target.getWidth() + "x" + target.getHeight(), "ok-real", null);
                    return bitmap;
                }
            } catch (Exception e) {
                delegateError = e;
                Slog.w(TAG, "loadThumbnail delegate failed band=" + idBand(uri)
                        + ": " + e.getClass().getSimpleName());
            }
        }
        // Full-size fallback: open through our own openFile (real or
        // virtual routing already resolved) and decode sampled.
        ParcelFileDescriptor descriptor = null;
        try {
            descriptor = openFile(uri, "r");
            Bitmap bitmap = decodeSampled(descriptor, target);
            if (bitmap != null) {
                diagCall("loadThumbnail", uri,
                        target.getWidth() + "x" + target.getHeight(),
                        "ok-fullsize", delegateError);
                return bitmap;
            }
            IOException failure = new IOException("Thumbnail decode returned null");
            if (delegateError != null) {
                failure.initCause(delegateError);
            }
            diagCall("loadThumbnail", uri,
                    target.getWidth() + "x" + target.getHeight(), "EX", failure);
            throw failure;
        } catch (IOException e) {
            if (delegateError != null && e.getCause() == null) {
                e.initCause(delegateError);
            }
            diagCall("loadThumbnail", uri,
                    target.getWidth() + "x" + target.getHeight(), "EX", e);
            throw e;
        } finally {
            if (descriptor != null) {
                try {
                    descriptor.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static final int MAX_THUMBNAIL_DIMENSION = 2048;

    /** Requested thumbnail size, null-safe and capped. */
    @NonNull
    private static Size cappedThumbnailSize(@Nullable Size size) {
        if (size == null) {
            return new Size(512, 512);
        }
        int width = Math.min(MAX_THUMBNAIL_DIMENSION,
                Math.max(1, size.getWidth()));
        int height = Math.min(MAX_THUMBNAIL_DIMENSION,
                Math.max(1, size.getHeight()));
        return new Size(width, height);
    }

    /** Decode a file descriptor down-sampled toward the requested size. */
    @Nullable
    private static Bitmap decodeSampled(ParcelFileDescriptor descriptor,
                                        @Nullable Size size)
            throws IOException {
        if (descriptor == null) {
            return null;
        }
        Size target = cappedThumbnailSize(size);
        // The bounds decode consumes the descriptor; without an
        // explicit rewind the real decode starts at EOF and returns
        // null (the fallback then looked like a corrupt image).
        rewind(descriptor);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFileDescriptor(descriptor.getFileDescriptor(), null, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        int sample = 1;
        int targetW = target.getWidth();
        int targetH = target.getHeight();
        while (sample < 64
                && bounds.outWidth / (sample * 2) >= targetW
                && bounds.outHeight / (sample * 2) >= targetH) {
            sample *= 2;
        }
        options.inSampleSize = sample;
        rewind(descriptor);
        return BitmapFactory.decodeFileDescriptor(
                descriptor.getFileDescriptor(), null, options);
    }

    private static void rewind(ParcelFileDescriptor descriptor) {
        try {
            Os.lseek(descriptor.getFileDescriptor(), 0, OsConstants.SEEK_SET);
        } catch (Exception ignored) {
            // Non-seekable descriptor: decode proceeds from wherever
            // it is, exactly as before.
        }
    }

    /** Public real URI when this item URI denotes a real item, else null. */
    @Nullable
    private Uri realItemUriIfReal(Uri uri) {
        long synthOwnerRaw = synthThumbOwnerRaw(uri);
        if (synthOwnerRaw >= 0) {
            return ownerItemUri(uri, synthOwnerRaw);
        }
        if (BlackBoxMediaContract.getIdFromUri(uri) >= REAL_ID_OFFSET) {
            return realItemUri(uri);
        }
        int userId = effectiveUserId(uri);
        if (isItemUri(uri) && findVirtualEntry(userId, uri) == null) {
            return BlackBoxMediaContract.toPublicUri(uri);
        }
        return null;
    }

    @Nullable
    @Override
    public Bundle call(@NonNull String method, @Nullable String arg, @Nullable Bundle extras) {
        if (METHOD_RESCAN.equals(method)) {
            // The user_id extra is guest-controlled and is ignored:
            // a guest must not rescan (or probe) another nick's
            // library. The session user arrives in arg, written by
            // the stub in the guest process, or is forced by an
            // enclosing applyBatch. Without either, do nothing.
            Integer forced = APPLY_BATCH_USER.get();
            int userId = forced != null ? forced : parseSessionUserArg(arg);
            Bundle result = new Bundle();
            if (userId < 0) {
                result.putBoolean("success", false);
                return result;
            }
            BlackBoxMediaStore.rescanUser(userId);
            result.putBoolean("success", true);
            return result;
        }
        return super.call(method, arg, extras);
    }

    private static int parseSessionUserArg(@Nullable String arg) {
        if (arg == null) {
            return -1;
        }
        try {
            int userId = Integer.parseInt(arg.trim());
            return userId >= 0 ? userId : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Batch operations arrive with operation URIs the stub rewrote
     * to the private authority carrying the session user. Pin the
     * whole batch to that one user: every operation URI is forced
     * to it, and nested provider calls see it via APPLY_BATCH_USER
     * even if an operation URI could not be cloned. A batch with
     * no session user encoded anywhere is rejected instead of
     * silently falling back to user 0.
     */
    @NonNull
    @Override
    public ContentProviderResult[] applyBatch(
            @NonNull String authority,
            @NonNull ArrayList<ContentProviderOperation> operations)
            throws OperationApplicationException {
        int sessionUser = -1;
        for (ContentProviderOperation operation : operations) {
            Uri uri = operation.getUri();
            if (uri != null
                    && uri.getQueryParameter(
                            BlackBoxMediaContract.USER_ID_QUERY_PARAM) != null) {
                sessionUser = BlackBoxMediaContract.getUserId(uri);
                break;
            }
        }
        if (sessionUser < 0) {
            throw new OperationApplicationException(
                    "applyBatch without session user");
        }
        ArrayList<ContentProviderOperation> rewritten =
                new ArrayList<>(operations.size());
        for (ContentProviderOperation operation : operations) {
            Uri uri = operation.getUri();
            if (uri == null) {
                rewritten.add(operation);
                continue;
            }
            Uri forcedUri = BlackBoxMediaContract.toPrivateUri(uri, sessionUser);
            ContentProviderOperation clone = BlackBoxMediaContract
                    .rewriteOperation(operation, forcedUri, sessionUser);
            // Clone failure is not fatal: APPLY_BATCH_USER below
            // still forces the user for every nested call.
            rewritten.add(clone != null ? clone : operation);
        }
        Integer previous = APPLY_BATCH_USER.get();
        APPLY_BATCH_USER.set(sessionUser);
        try {
            return super.applyBatch(
                    BlackBoxMediaContract.getPrivateAuthority(), rewritten);
        } finally {
            if (previous == null) {
                APPLY_BATCH_USER.remove();
            } else {
                APPLY_BATCH_USER.set(previous);
            }
        }
    }

    private static boolean isItemUri(Uri uri) {
        return BlackBoxMediaContract.getIdFromUri(uri) > 0;
    }

    /**
     * The virtual entry for this item URI, or null when the virtual store has
     * no such id -- or has it under a different media type than the URI asks
     * for (e.g. a real video id that happens to collide with a virtual image
     * id must not be shadowed by that image).
     */
    @Nullable
    private static BlackBoxMediaEntry findVirtualEntry(int userId, Uri uri) {
        if (isThumbnailsUri(uri)) {
            // Thumbnail ids live in their own namespace; a virtual media
            // entry with the same numeric id must not shadow them.
            return null;
        }
        BlackBoxMediaEntry entry = BlackBoxMediaStore.getEntry(userId, BlackBoxMediaContract.getIdFromUri(uri));
        if (entry == null) {
            return null;
        }
        int requestedType = MediaStore.Files.FileColumns.MEDIA_TYPE_NONE;
        if (BlackBoxMediaContract.isImagesUri(uri)) {
            requestedType = MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE;
        } else if (BlackBoxMediaContract.isVideosUri(uri)) {
            requestedType = MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
        }
        if (requestedType != MediaStore.Files.FileColumns.MEDIA_TYPE_NONE
                && entry.getMediaType() != requestedType) {
            return null;
        }
        return entry;
    }

    @Nullable
    private ContentResolver hostResolver() {
        return getContext() != null ? getContext().getContentResolver() : null;
    }

    /** '?' placeholders outside single-quoted string literals. */
    private static int countPlaceholders(@Nullable String selection) {
        if (selection == null) {
            return 0;
        }
        int count = 0;
        boolean inQuote = false;
        for (int i = 0; i < selection.length(); i++) {
            char c = selection.charAt(i);
            if (c == '\'') {
                if (inQuote && i + 1 < selection.length()
                        && selection.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                inQuote = !inQuote;
            } else if (!inQuote && c == '?') {
                count++;
            }
        }
        return count;
    }

    @Nullable
    private Cursor queryRealMediaStore(Uri uri, String[] projection, String selection,
                                       String[] selectionArgs, String sortOrder) {
        // Never forward a selection/sort that could escape into a
        // subquery oracle over the real library, and never forward
        // a placeholder/arg mismatch. Callers fall back to the
        // virtual library or local aggregation on null.
        if (!BlackBoxMediaContract.isSafeSelection(selection)
                || countPlaceholders(selection)
                        != (selectionArgs == null ? 0 : selectionArgs.length)) {
            return null;
        }
        if (!BlackBoxMediaContract.isSafeSortOrder(sortOrder)) {
            sortOrder = isThumbnailsUri(uri) || isDownloadsUri(uri)
                    ? BlackBoxMediaContract.COL_ID + " DESC"
                    : BlackBoxMediaContract.COL_DATE_MODIFIED + " DESC, "
                            + BlackBoxMediaContract.COL_ID + " DESC";
        } else {
            sortOrder = BlackBoxMediaContract.clampSortLimit(sortOrder);
        }
        projection = sanitizeProjection(projection);
        ContentResolver resolver = hostResolver();
        if (resolver == null) {
            Slog.w(TAG, "query fallback: no host context band=" + idBand(uri));
            return null;
        }
        Uri realUri = BlackBoxMediaContract.toPublicUri(uri);
        try {
            return resolver.query(realUri, projection, selection, selectionArgs, sortOrder);
        } catch (IllegalArgumentException e) {
            // Projection/sort may name virtual-only columns (user_id,
            // canonical_path, root_path) or columns newer MediaProviders
            // removed (latitude/longitude, ...): degrade the projection
            // step by step -- sanitized, then a known-good minimal one --
            // but never drop the selection: returning the whole unfiltered
            // library is a wrong result set, worse than an empty one.
            // Missing columns are filled with nulls when merging.
            Slog.w(TAG, "query fallback rejected band=" + idBand(uri) + ": " + e.getClass().getSimpleName()
                    + ", retrying with degraded projection");
            try {
                return resolver.query(realUri, sanitizeProjection(projection), selection, selectionArgs, null);
            } catch (Exception firstRetryError) {
                Slog.w(TAG, "query fallback sanitized retry failed band=" + idBand(uri)
                        + ": " + firstRetryError.getClass().getSimpleName());
            }
            try {
                return resolver.query(realUri, minimalRealProjection(uri), selection, selectionArgs, null);
            } catch (Exception secondRetryError) {
                Slog.w(TAG, "query fallback minimal retry failed band=" + idBand(uri)
                        + ": " + secondRetryError.getClass().getSimpleName());
                return null;
            }
        } catch (Exception e) {
            // Includes SecurityException when the host lacks media permission.
            Slog.w(TAG, "query fallback failed band=" + idBand(uri) + ": " + e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Columns every MediaProvider version accepts for this URI kind.
     * Downloads/thumbnails tables reject media-table-only columns
     * (datetaken, bucket_*, ...), so their minimal sets differ.
     */
    private static String[] minimalRealProjection(Uri uri) {
        if (isThumbnailsUri(uri)) {
            return new String[]{
                    BlackBoxMediaContract.COL_ID,
                    thumbnailOwnerColumn(uri),
                    BlackBoxMediaContract.COL_DATA,
                    BlackBoxMediaContract.COL_WIDTH,
                    BlackBoxMediaContract.COL_HEIGHT
            };
        }
        if (isDownloadsUri(uri)) {
            return new String[]{
                    BlackBoxMediaContract.COL_ID,
                    BlackBoxMediaContract.COL_DISPLAY_NAME,
                    BlackBoxMediaContract.COL_TITLE,
                    BlackBoxMediaContract.COL_MIME_TYPE,
                    BlackBoxMediaContract.COL_SIZE,
                    BlackBoxMediaContract.COL_DATE_ADDED,
                    BlackBoxMediaContract.COL_DATE_MODIFIED,
                    BlackBoxMediaContract.COL_RELATIVE_PATH
            };
        }
        return new String[]{
                BlackBoxMediaContract.COL_ID,
                BlackBoxMediaContract.COL_MEDIA_TYPE,
                BlackBoxMediaContract.COL_DISPLAY_NAME,
                BlackBoxMediaContract.COL_MIME_TYPE,
                BlackBoxMediaContract.COL_SIZE,
                BlackBoxMediaContract.COL_DATE_ADDED,
                BlackBoxMediaContract.COL_DATE_MODIFIED,
                BlackBoxMediaContract.COL_DATE_TAKEN,
                BlackBoxMediaContract.COL_RELATIVE_PATH,
                BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME,
                BlackBoxMediaContract.COL_BUCKET_ID,
                BlackBoxMediaContract.COL_WIDTH,
                BlackBoxMediaContract.COL_HEIGHT,
                BlackBoxMediaContract.COL_DURATION,
                "orientation",
                BlackBoxMediaContract.COL_TITLE
        };
    }

    /**
     * Columns whose values must never reach the guest from a real
     * row, in any expression shape: plain, MAX(_data),
     * substr(latitude,...), _data || '', CASE WHEN xmp... The real
     * _data path is replaced by the mirror copy; GPS/xmp and the
     * internal bookkeeping columns are simply null. "kind" is
     * stripped because newer real providers reject it.
     */
    private static final Pattern SENSITIVE_COLUMN_TOKEN = Pattern.compile(
            "(?i)\\b(_data|latitude|longitude|xmp|user_id|canonical_path"
                    + "|root_path|kind)\\b");

    /** Path/name columns: plain values are rewritten or nulled. */
    private static final Pattern PATH_NAME_COLUMN_TOKEN = Pattern.compile(
            "(?i)\\b(relative_path|_display_name|bucket_display_name)\\b");

    private static final Pattern PLAIN_COLUMN = Pattern.compile(
            "(?is)^\\s*(?:\\w+\\.)?\\w+(?:\\s+as\\s+\\w+)?\\s*$");

    private static boolean referencesSensitiveColumn(@Nullable String column) {
        return column != null
                && SENSITIVE_COLUMN_TOKEN.matcher(column).find();
    }

    private static boolean isPathNameExpression(@Nullable String column) {
        return column != null
                && PATH_NAME_COLUMN_TOKEN.matcher(column).find()
                && !PLAIN_COLUMN.matcher(column).matches();
    }

    @Nullable
    private static String[] sanitizeProjection(@Nullable String[] projection) {
        if (projection == null || projection.length == 0) {
            return projection;
        }
        List<String> kept = new ArrayList<>();
        for (String column : projection) {
            if (column == null || referencesSensitiveColumn(column)
                    || isPathNameExpression(column)) {
                // Dropped before forwarding; materialize fills the
                // guest column with null (or the mirror path for
                // plain _data / MAX(_data)).
                continue;
            }
            kept.add(column);
        }
        return kept.isEmpty() ? null : kept.toArray(new String[0]);
    }

    /**
     * 1.21: Facebook Lite queries MediaStore.Files (external/file) and
     * then opens external/file/<id>. Modern MediaProvider refuses
     * opening image/video rows through the Files URI for a legacy
     * targetSdk host, so mirror copies failed, _data stayed null and
     * the internal gallery grid stayed blank despite 58 rows. The
     * same row opens fine through images/media/<id> or
     * video/media/<id>; try those first for Files URIs.
     */
    static java.util.List<Uri> candidateRealItemUris(Uri uri) {
        java.util.List<Uri> out = new ArrayList<>();
        Uri publicUri = BlackBoxMediaContract.toPublicUri(uri);
        List<String> seg = publicUri.getPathSegments();
        long id = BlackBoxMediaContract.getIdFromUri(uri);
        if (id > 0 && seg.size() >= 2
                && BlackBoxMediaContract.isExternalVolumeSegment(seg.get(0))
                && "file".equals(seg.get(1))) {
            for (String kind : new String[]{"images", "video"}) {
                out.add(new Uri.Builder().scheme("content")
                        .authority(BlackBoxMediaContract.PUBLIC_AUTHORITY)
                        .appendPath(seg.get(0)).appendPath(kind)
                        .appendPath("media").appendPath(String.valueOf(id))
                        .build());
            }
        }
        out.add(publicUri);
        return out;
    }

    @Nullable
    private String getRealMediaStoreType(Uri uri) {
        ContentResolver resolver = hostResolver();
        if (resolver == null) {
            Slog.w(TAG, "getType fallback: no host context band=" + idBand(uri));
            return null;
        }
        for (Uri realUri : candidateRealItemUris(uri)) {
            try {
                String type = resolver.getType(realUri);
                if (type != null) return type;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private ParcelFileDescriptor openRealMediaStoreFile(Uri uri, String mode)
            throws FileNotFoundException {
        // Read-only on purpose: a write mode against a real MediaStore item
        // could truncate the user's actual photo/video. "r" and "rt" are
        // the read modes guests use; anything else is refused loudly
        // (1.13: throw with cause instead of returning null, which guest
        // loaders treat as an unexplained grey cell).
        if (!isReadMode(mode)) {
            throw new FileNotFoundException(
                    "Real MediaStore item is read-only, mode=" + mode);
        }
        ContentResolver resolver = hostResolver();
        if (resolver == null) {
            throw new FileNotFoundException("No host context for real MediaStore");
        }
        Exception last = null;
        for (Uri realUri : candidateRealItemUris(uri)) {
            try {
                ParcelFileDescriptor descriptor =
                        resolver.openFileDescriptor(realUri, "r");
                if (descriptor != null) return descriptor;
            } catch (Exception e) {
                last = e;
            }
        }
        FileNotFoundException failure = new FileNotFoundException(
                "Real MediaStore open failed: " + last);
        if (last != null) failure.initCause(last);
        throw failure;
    }

    // ------------------------------------------------------------------
    // Merged real + virtual collection queries (read-only real side)
    // ------------------------------------------------------------------

    private static boolean isCollectionUri(Uri uri) {
        return BlackBoxMediaContract.getIdFromUri(uri) <= 0
                && (BlackBoxMediaContract.isImagesUri(uri)
                || BlackBoxMediaContract.isVideosUri(uri)
                || BlackBoxMediaContract.isFilesUri(uri));
    }

    private static boolean isDownloadsCollectionUri(Uri uri) {
        return isDownloadsUri(uri)
                && BlackBoxMediaContract.getIdFromUri(uri) <= 0
                && uri.getPathSegments().size() == 2;
    }

    /** external/downloads[/id]. */
    private static boolean isDownloadsUri(Uri uri) {
        return uri != null
                && uri.getPathSegments().size() >= 2
                && BlackBoxMediaContract.isExternalVolumeSegment(uri.getPathSegments().get(0))
                && "downloads".equals(uri.getPathSegments().get(1));
    }

    /** external/images/thumbnails[/id] or external/video/thumbnails[/id]. */
    private static boolean isThumbnailsUri(Uri uri) {
        if (uri == null || uri.getPathSegments().size() < 3) {
            return false;
        }
        List<String> segments = uri.getPathSegments();
        return BlackBoxMediaContract.isExternalVolumeSegment(segments.get(0))
                && ("images".equals(segments.get(1)) || "video".equals(segments.get(1)))
                && "thumbnails".equals(segments.get(2));
    }

    private static boolean isThumbnailsCollectionUri(Uri uri) {
        return isThumbnailsUri(uri)
                && BlackBoxMediaContract.getIdFromUri(uri) <= 0;
    }

    /** image_id for image thumbnails, video_id for video thumbnails. */
    private static String thumbnailOwnerColumn(Uri uri) {
        return uri != null && uri.getPathSegments().size() >= 2
                && "video".equals(uri.getPathSegments().get(1))
                ? "video_id" : "image_id";
    }

    private static boolean isBucketQuery(@Nullable String[] projection, @Nullable String selection) {
        if (selection != null && selection.toUpperCase(Locale.ROOT).contains("GROUP BY")) {
            return true;
        }
        if (projection != null) {
            for (String column : projection) {
                // 1.28: only a real aggregate makes this an album
                // query. Any "(" used to route a plain grid query
                // whose projection carries an expression (CASE /
                // CAST / strftime ...) into mergeBucketRows, which
                // returns one row per album -- Facebook Lite's grid
                // then shows white/empty and taps select nothing,
                // while the album dropdown (a true bucket query)
                // and the LIMIT 1 cover query both look fine.
                if (column != null && isCountColumn(column)) {
                    return true;
                }
                if (column != null && DATA_EXPR.matcher(column).matches()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Public real item URI for an offset-id private item URI. */
    private static Uri realItemUri(Uri uri) {
        return realItemUriFor(uri,
                BlackBoxMediaContract.getIdFromUri(uri) - REAL_ID_OFFSET);
    }

    /**
     * Public real item URI for raw id {@code realId} under the collection
     * (or item) URI the guest queried: replaces a trailing numeric
     * segment, otherwise appends the id.
     */
    private static Uri realItemUriFor(Uri uri, long realId) {
        Uri publicUri = BlackBoxMediaContract.toPublicUri(uri);
        List<String> segments = publicUri.getPathSegments();
        Uri.Builder builder = publicUri.buildUpon().path(null).clearQuery();
        int keep = segments.size();
        if (keep > 0 && BlackBoxMediaContract.getIdFromUri(uri) > 0) {
            keep--;
        }
        for (int i = 0; i < keep; i++) {
            builder.appendPath(segments.get(i));
        }
        builder.appendPath(String.valueOf(realId));
        return builder.build();
    }

    /**
     * Upper bound for a plausible raw MediaStore id. Offset ids handed to
     * the guest therefore live in [REAL_ID_OFFSET, REAL_ID_OFFSET + this)
     * = [10^9, 2*10^9), inside signed-int range. A datetaken arg in
     * milliseconds (~1.7e12) falls far outside that band and must never
     * be "adjusted".
     */
    private static final long MAX_RAW_REAL_ID = 1_000_000_000L;

    // Id columns whose args may carry offset ids: "_id" everywhere, plus
    // "image_id"/"video_id" on the thumbnails collections. Owner and
    // plain-id placeholders share one column-expression shape --
    // bare, parenthesised, CAST, table-qualified, and shifted by a
    // numeric constant ("(image_id)=?", "CAST(image_id AS INTEGER)=?",
    // "image_id+5=?", "5+image_id=?") -- so no spelling can slip a
    // virtual id past the mapping below.
    private static final String ID_COLUMNS = "(?:_id|image_id|video_id)";
    private static final String OWNER_ID_COLUMNS = "(?:image_id|video_id)";

    private static String idColumnExpr(String columns) {
        return "(?:\\(?\\s*\\(?\\s*(?:\\d+\\s*\\+\\s*)?(?:\\w+\\.)?" + columns
                + "\\s*(?:[+-]\\s*\\d+)?\\s*\\)?\\s*\\)?"
                + "|cast\\s*\\(\\s*(?:\\w+\\.)?" + columns
                + "\\s*(?:[+-]\\s*\\d+)?\\s+as\\s+\\w+\\s*\\)"
                + "\\s*(?:[+-]\\s*\\d+)?)";
    }

    private static Pattern placeholderBeforePattern(String columns) {
        String expr = idColumnExpr(columns);
        return Pattern.compile(
                "(?is)(?:^|[^\\w.])(" + expr + ")"
                        + "\\s*(?:=|!=|<>|<=|>=|<|>|\\bin\\s*\\(|\\bbetween)\\s*\\(?\\s*$"
                        + "|(?:^|[^\\w.])(" + expr + ")"
                        + "\\s*(?:=|!=|<>|<=|>=|<|>)\\s*cast\\s*\\(\\s*$");
    }

    private static Pattern placeholderAfterPattern(String columns) {
        return Pattern.compile(
                "(?is)^\\s*(?:=|!=|<>|<=|>=|<|>)\\s*("
                        + idColumnExpr(columns) + ")(?:$|[^\\w])");
    }

    private static Pattern inListPattern(String columns) {
        return Pattern.compile(
                "(?is)(?:^|[^\\w.])(" + idColumnExpr(columns)
                        + ")\\s+in\\s*\\(\\s*$");
    }

    private static Pattern betweenFirstPattern(String columns) {
        return Pattern.compile(
                "(?is)(?:^|[^\\w.])(" + idColumnExpr(columns)
                        + ")\\s+between\\s*\\(?\\s*$");
    }

    private static Pattern betweenSecondPattern(String columns) {
        return Pattern.compile(
                "(?is)(?:^|[^\\w.])(" + idColumnExpr(columns)
                        + ")\\s+between\\s+\\(?\\s*(?:-?\\d+|\\?)\\s+and\\s*\\(?\\s*$");
    }

    private static final Pattern ID_PLACEHOLDER_BEFORE =
            placeholderBeforePattern(ID_COLUMNS);
    private static final Pattern ID_PLACEHOLDER_AFTER =
            placeholderAfterPattern(ID_COLUMNS);
    private static final Pattern ID_IN_LIST = inListPattern(ID_COLUMNS);
    private static final Pattern ID_BETWEEN_FIRST =
            betweenFirstPattern(ID_COLUMNS);
    private static final Pattern ID_BETWEEN_SECOND =
            betweenSecondPattern(ID_COLUMNS);

    // Owner-id columns only (thumbnails): distinguishes "image_id=?"
    // (virtual owner -> no virtual thumbnail) from "_id=?" (raw
    // thumbnail id, forwarded as-is).
    private static final Pattern OWNER_PLACEHOLDER_BEFORE =
            placeholderBeforePattern(OWNER_ID_COLUMNS);
    private static final Pattern OWNER_PLACEHOLDER_AFTER =
            placeholderAfterPattern(OWNER_ID_COLUMNS);
    private static final Pattern OWNER_IN_LIST =
            inListPattern(OWNER_ID_COLUMNS);
    private static final Pattern OWNER_BETWEEN_FIRST =
            betweenFirstPattern(OWNER_ID_COLUMNS);
    private static final Pattern OWNER_BETWEEN_SECOND =
            betweenSecondPattern(OWNER_ID_COLUMNS);

    /** Marker in a shifts array for "arg not governed by an id column". */
    private static final long NOT_GOVERNED = Long.MAX_VALUE;

    private static final Pattern ID_COLUMN_NAME = Pattern.compile(
            "(?i)\\b(?:_id|image_id|video_id|kind)\\b");
    private static final Pattern SHIFT_PREFIX = Pattern.compile(
            "(\\d+)\\s*\\+\\s*(?:\\w+\\.)?$");
    private static final Pattern SHIFT_SUFFIX = Pattern.compile(
            "^\\s*([+-])\\s*(\\d+)");

    /**
     * Numeric shift in an id column expression: "image_id+5" -> 5,
     * "5+image_id" -> 5, "image_id-5" -> -5, plain/CAST -> 0.
     * The effective guest id of a compared value is value - shift.
     */
    private static long extractIdShift(String expr) {
        if (expr == null) {
            return 0;
        }
        Matcher column = ID_COLUMN_NAME.matcher(expr);
        if (!column.find()) {
            return 0;
        }
        long shift = 0;
        Matcher prefix = SHIFT_PREFIX.matcher(expr.substring(0, column.start()));
        if (prefix.find()) {
            shift += parseClampedLong(prefix.group(1));
        }
        String rest = expr.substring(column.end());
        // Suffix shift may sit inside CAST (... +5 AS INTEGER) or
        // after it (CAST(...) + 5); collect both positions.
        for (int pass = 0; pass < 2; pass++) {
            Matcher suffix = SHIFT_SUFFIX.matcher(rest);
            if (suffix.find()) {
                long amount = parseClampedLong(suffix.group(2));
                shift += "-".equals(suffix.group(1)) ? -amount : amount;
                rest = rest.substring(suffix.end());
            }
            Matcher castTail = Pattern.compile("(?is)^\\s*(?:as\\s+\\w+\\s*)?\\)")
                    .matcher(rest);
            if (castTail.find()) {
                rest = rest.substring(castTail.end());
            } else {
                break;
            }
        }
        // Clamp so sentinel arithmetic below cannot overflow.
        return Math.max(-4_000_000_000L, Math.min(4_000_000_000L, shift));
    }

    /**
     * Parse a long, clamping overflow to Long.MAX/MIN instead of
     * throwing: a guest literal/arg with 30 digits must not crash
     * the provider, and clamping preserves range semantics
     * ("_id < 999...9" still matches, "_id = 999...9" still does not).
     */
    private static long parseClampedLong(String text) {
        String trimmed = text.trim();
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException e) {
            if (trimmed.matches("[+-]?\\d+")) {
                return trimmed.startsWith("-")
                        ? Long.MIN_VALUE : Long.MAX_VALUE;
            }
            throw e;
        }
    }

    /** Shifts of args governed by an id column; NOT_GOVERNED else. */
    private static long[] idGovernedShifts(@Nullable String selection,
                                           @Nullable String[] selectionArgs) {
        return governedShifts(selection, selectionArgs,
                ID_PLACEHOLDER_BEFORE, ID_PLACEHOLDER_AFTER, ID_IN_LIST,
                ID_BETWEEN_FIRST, ID_BETWEEN_SECOND);
    }

    /** Shifts of args governed by image_id/video_id. */
    private static long[] ownerGovernedShifts(@Nullable String selection,
                                              @Nullable String[] selectionArgs) {
        return governedShifts(selection, selectionArgs,
                OWNER_PLACEHOLDER_BEFORE, OWNER_PLACEHOLDER_AFTER,
                OWNER_IN_LIST, OWNER_BETWEEN_FIRST, OWNER_BETWEEN_SECOND);
    }

    private static long[] governedShifts(@Nullable String selection,
                                         @Nullable String[] selectionArgs,
                                         Pattern beforePattern, Pattern afterPattern,
                                         Pattern inListPattern,
                                         Pattern betweenFirstPattern,
                                         Pattern betweenSecondPattern) {
        long[] shifts = new long[selectionArgs == null ? 0 : selectionArgs.length];
        Arrays.fill(shifts, NOT_GOVERNED);
        if (selection == null || selectionArgs == null) {
            return shifts;
        }
        String masked = maskQuotedStrings(selection);
        // parts[i] is the selection text before the i-th "?" placeholder.
        String[] parts = masked.split("\\?", -1);
        long inListShift = NOT_GOVERNED;
        long betweenShift = NOT_GOVERNED;
        for (int i = 0; i < shifts.length; i++) {
            if (i >= parts.length - 1) {
                break;
            }
            String before = parts[i];
            String after = parts[i + 1];
            if (betweenShift != NOT_GOVERNED
                    && before.trim().equalsIgnoreCase("and")) {
                // "_id BETWEEN ? AND ?": the second bound is governed
                // too (its own text segment is just " AND ").
                shifts[i] = betweenShift;
                betweenShift = NOT_GOVERNED;
                inListShift = NOT_GOVERNED;
            } else if (inListShift != NOT_GOVERNED
                    && before.trim().matches(",?")) {
                // Continuation of "_id IN (?, ?, ...)".
                shifts[i] = inListShift;
                betweenShift = NOT_GOVERNED;
            } else {
                inListShift = NOT_GOVERNED;
                betweenShift = NOT_GOVERNED;
                Matcher beforeMatcher = beforePattern.matcher(before);
                Matcher afterMatcher = afterPattern.matcher(after);
                Matcher betweenSecondMatcher = betweenSecondPattern.matcher(before);
                if (beforeMatcher.find()) {
                    shifts[i] = extractIdShift(beforeMatcher.group(1) != null
                            ? beforeMatcher.group(1) : beforeMatcher.group(2));
                } else if (afterMatcher.find()) {
                    shifts[i] = extractIdShift(afterMatcher.group(1));
                } else if (betweenSecondMatcher.find()) {
                    shifts[i] = extractIdShift(betweenSecondMatcher.group(1));
                }
                if (shifts[i] != NOT_GOVERNED) {
                    Matcher inMatcher = inListPattern.matcher(before);
                    if (inMatcher.find()) {
                        inListShift = extractIdShift(inMatcher.group(1));
                        shifts[i] = inListShift;
                    }
                    Matcher betweenMatcher = betweenFirstPattern.matcher(before);
                    if (betweenMatcher.find()) {
                        betweenShift = extractIdShift(betweenMatcher.group(1));
                        shifts[i] = betweenShift;
                    }
                }
            }
        }
        return shifts;
    }

    /**
     * For owner BETWEEN placeholders: 1 = lower bound, 2 = upper
     * bound, 0 = not a BETWEEN bound. Used to map virtual owner
     * bounds to an empty real range instead of leaking real rows.
     */
    private static int[] ownerBetweenBounds(@Nullable String selection,
                                            @Nullable String[] selectionArgs) {
        int[] bounds = new int[selectionArgs == null ? 0 : selectionArgs.length];
        if (selection == null || selectionArgs == null) {
            return bounds;
        }
        String[] parts = maskQuotedStrings(selection).split("\\?", -1);
        boolean secondBound = false;
        for (int i = 0; i < bounds.length; i++) {
            if (i >= parts.length - 1) {
                break;
            }
            String before = parts[i];
            if (secondBound && before.trim().equalsIgnoreCase("and")) {
                bounds[i] = 2;
                secondBound = false;
            } else if (OWNER_BETWEEN_FIRST.matcher(before).find()) {
                bounds[i] = 1;
                secondBound = true;
            } else if (OWNER_BETWEEN_SECOND.matcher(before).find()) {
                bounds[i] = 2;
                secondBound = false;
            } else {
                secondBound = false;
            }
        }
        return bounds;
    }

    /**
     * Map id-governed placeholder args from guest id space to the
     * real provider's. Offset ids become raw. A virtual id
     * (0 < effective < offset) becomes the -1 sentinel (shifted
     * back by any column arithmetic): forwarding it as-is matched
     * the real row sharing the virtual numeric id. The sentinel
     * preserves comparison semantics for every operator -- "=" and
     * "<"/"<=" match no real row, "!=" and ">"/">=" match all,
     * IN lists match nothing for that element, and a BETWEEN bound
     * opens/closes the range on the correct side. Only governed
     * args are touched, so datetaken-millisecond args survive.
     */
    @Nullable
    private static String[] adjustOffsetArgs(@Nullable String selection,
                                             @Nullable String[] selectionArgs) {
        if (selectionArgs == null) {
            return null;
        }
        String[] adjusted = selectionArgs.clone();
        long[] shifts = idGovernedShifts(selection, selectionArgs);
        for (int i = 0; i < adjusted.length; i++) {
            if (shifts[i] == NOT_GOVERNED || adjusted[i] == null) {
                continue;
            }
            long value;
            try {
                value = parseClampedLong(adjusted[i]);
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (value == Long.MAX_VALUE || value == Long.MIN_VALUE) {
                adjusted[i] = String.valueOf(value);
                continue;
            }
            long effective = value - shifts[i];
            if (effective > 0 && effective < REAL_ID_OFFSET) {
                adjusted[i] = String.valueOf(-1L + shifts[i]);
            } else if (effective >= REAL_ID_OFFSET
                    && effective < REAL_ID_OFFSET + MAX_RAW_REAL_ID) {
                adjusted[i] = String.valueOf(value - REAL_ID_OFFSET);
            }
        }
        return adjusted;
    }

    private static String[] defaultColumns() {
        return new String[]{
                BlackBoxMediaContract.COL_ID,
                BlackBoxMediaContract.COL_MEDIA_TYPE,
                BlackBoxMediaContract.COL_DISPLAY_NAME,
                BlackBoxMediaContract.COL_TITLE,
                BlackBoxMediaContract.COL_MIME_TYPE,
                BlackBoxMediaContract.COL_SIZE,
                BlackBoxMediaContract.COL_DATE_ADDED,
                BlackBoxMediaContract.COL_DATE_MODIFIED,
                BlackBoxMediaContract.COL_DATE_TAKEN,
                BlackBoxMediaContract.COL_RELATIVE_PATH,
                BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME,
                BlackBoxMediaContract.COL_BUCKET_ID,
                BlackBoxMediaContract.COL_WIDTH,
                BlackBoxMediaContract.COL_HEIGHT,
                BlackBoxMediaContract.COL_DURATION,
                BlackBoxMediaContract.COL_IS_PENDING,
                BlackBoxMediaContract.COL_DATA
        };
    }

    private static String[] columnsOf(@Nullable String[] projection) {
        return projection != null && projection.length > 0 ? projection : defaultColumns();
    }

    private static final Pattern DATA_EXPR = Pattern.compile(
            "(?is)^\\s*(?:max|min)\\s*\\(\\s*(?:\\w+\\.)?_data\\s*\\)"
                    + "(?:\\s+as\\s+\\w+)?\\s*$");

    /**
     * True for a plain _data column and for MAX(_data)/MIN(_data)
     * aggregates (bucket covers): both must surface the mirror path,
     * never the real path the aggregate would otherwise leak.
     */
    private static boolean isDataColumnExpr(@Nullable String column) {
        if (column == null) {
            return false;
        }
        return BlackBoxMediaContract.COL_DATA.equalsIgnoreCase(baseColumnName(column))
                || DATA_EXPR.matcher(column).matches();
    }

    /**
     * 1.13: output columns always include _data. Materialize/mirror
     * only ran when the guest projected _data; guests that read the
     * path by column name from a cursor projected without it (or that
     * re-query by _id) got nothing. Extra column is harmless to
     * index-based readers.
     */
    private static String[] ensureDataColumn(String[] columns) {
        for (String column : columns) {
            if (isDataColumnExpr(column)) {
                return columns;
            }
        }
        String[] ensured = Arrays.copyOf(columns, columns.length + 1);
        ensured[columns.length] = BlackBoxMediaContract.COL_DATA;
        return ensured;
    }

    /**
     * 1.32: collection cursors also carry the safe picker columns
     * guests commonly read by name from the same cursor even when
     * they did not project them (FB Lite projects only
     * bucket_display_name/_id/media_type, then groups/sorts/loads
     * thumbnails in memory; a getColumnIndex("bucket_id") returning
     * -1 or a null date/mime can drop every row). Appended after
     * the guest's own columns, so index-based readers of the
     * projected columns are unaffected. All values already flow
     * through augmentedProjection/materialize; bucket_id is the
     * folder hash every picker normally receives, no path leaks
     * (relative_path/_display_name stay mirror-rewritten/null).
     */
    private static String[] ensurePickerColumns(String[] columns) {
        String[] extra = {
                BlackBoxMediaContract.COL_BUCKET_ID,
                BlackBoxMediaContract.COL_DATE_ADDED,
                BlackBoxMediaContract.COL_DATE_TAKEN,
                BlackBoxMediaContract.COL_MIME_TYPE,
                BlackBoxMediaContract.COL_WIDTH,
                BlackBoxMediaContract.COL_HEIGHT,
                BlackBoxMediaContract.COL_DURATION,
        };
        List<String> ensured = new ArrayList<>(Arrays.asList(columns));
        for (String need : extra) {
            boolean present = false;
            for (String column : ensured) {
                if (need.equalsIgnoreCase(baseColumnName(column))) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                ensured.add(need);
            }
        }
        return ensured.toArray(new String[0]);
    }

    /**
     * Projection actually sent to a source: the guest's columns plus _id and
     * date_modified, which merging needs for id offsetting and sorting even
     * when the guest did not ask for them.
     */
    private static String[] augmentedProjection(String[] columns) {
        return augmentedProjection(columns, null);
    }

    private static String[] augmentedProjection(String[] columns, @Nullable Uri uri) {
        // Columns merging/sorting needs even when the guest did not ask:
        // _id for offsetting + tie-break, the date columns and size/name
        // so finishMerged can sort by the column the guest requested
        // (Facebook sorts by datetaken, not date_modified), mime/size/
        // date_modified for the mirror-copy cache key and video cap, and
        // the display columns pickers commonly read from the same cursor
        // (width/height/orientation/duration/bucket) so a degraded retry
        // does not silently null them.
        boolean downloads = uri != null && isDownloadsUri(uri);
        List<String> needed = new ArrayList<>(Arrays.asList(
                BlackBoxMediaContract.COL_ID,
                BlackBoxMediaContract.COL_DATE_MODIFIED,
                BlackBoxMediaContract.COL_DATE_ADDED,
                BlackBoxMediaContract.COL_SIZE,
                BlackBoxMediaContract.COL_DISPLAY_NAME,
                BlackBoxMediaContract.COL_MIME_TYPE,
                BlackBoxMediaContract.COL_DATA,
                BlackBoxMediaContract.COL_RELATIVE_PATH));
        if (!downloads) {
            needed.add(BlackBoxMediaContract.COL_DATE_TAKEN);
            needed.addAll(Arrays.asList(
                    BlackBoxMediaContract.COL_WIDTH,
                    BlackBoxMediaContract.COL_HEIGHT,
                    "orientation",
                    BlackBoxMediaContract.COL_DURATION,
                    BlackBoxMediaContract.COL_BUCKET_ID,
                    BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME));
        }
        List<String> augmented = new ArrayList<>();
        for (String column : columns) {
            // The downloads provider rejects media-table-only columns
            // (datetaken included); forwarding a guest column it does
            // not have would force the degraded-projection retry and
            // could fail the whole real side. The guest still sees the
            // column, filled with null by materialize.
            if (downloads && isMediaTableOnlyColumn(baseColumnName(column))) {
                continue;
            }
            augmented.add(column);
        }
        for (String need : needed) {
            boolean present = false;
            for (String column : augmented) {
                if (need.equalsIgnoreCase(baseColumnName(column))) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                augmented.add(need);
            }
        }
        return augmented.toArray(new String[0]);
    }

    /** Columns the downloads table does not carry. */
    private static boolean isMediaTableOnlyColumn(String base) {
        return BlackBoxMediaContract.COL_DATE_TAKEN.equalsIgnoreCase(base)
                || BlackBoxMediaContract.COL_WIDTH.equalsIgnoreCase(base)
                || BlackBoxMediaContract.COL_HEIGHT.equalsIgnoreCase(base)
                || "orientation".equalsIgnoreCase(base)
                || BlackBoxMediaContract.COL_DURATION.equalsIgnoreCase(base)
                || BlackBoxMediaContract.COL_BUCKET_ID.equalsIgnoreCase(base)
                || BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME.equalsIgnoreCase(base)
                || BlackBoxMediaContract.COL_MEDIA_TYPE.equalsIgnoreCase(base);
    }

    /** Guest columns for a thumbnails query when none were requested. */
    private static String[] thumbnailColumns(Uri uri, @Nullable String[] projection) {
        if (projection != null && projection.length > 0) {
            return projection;
        }
        return new String[]{
                BlackBoxMediaContract.COL_ID,
                thumbnailOwnerColumn(uri),
                BlackBoxMediaContract.COL_DATA,
                BlackBoxMediaContract.COL_WIDTH,
                BlackBoxMediaContract.COL_HEIGHT
        };
    }

    /**
     * Projection sent to the real provider for this URI: thumbnails
     * tables only carry _id/owner/_data/width/height, so the media
     * augmentation would make the query throw.
     */
    private static String[] sourceProjection(Uri uri, String[] columns) {
        if (!isThumbnailsUri(uri)) {
            return augmentedProjection(columns, uri);
        }
        // 1.13: "kind" is stripped before forwarding (newer real
        // providers reject it / return empty); the guest still sees
        // the column, filled by materialize/synthesis.
        List<String> augmented = new ArrayList<>();
        for (String column : columns) {
            if (!"kind".equalsIgnoreCase(baseColumnName(column))) {
                augmented.add(column);
            }
        }
        for (String need : new String[]{BlackBoxMediaContract.COL_ID,
                thumbnailOwnerColumn(uri),
                BlackBoxMediaContract.COL_DATA,
                BlackBoxMediaContract.COL_WIDTH,
                BlackBoxMediaContract.COL_HEIGHT}) {
            boolean present = false;
            for (String column : augmented) {
                if (need.equalsIgnoreCase(baseColumnName(column))) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                augmented.add(need);
            }
        }
        return augmented.toArray(new String[0]);
    }

    /** "bucket_id AS x" -> "bucket_id"; "media._id" -> "_id". */
    private static String baseColumnName(String column) {
        if (column == null) {
            return "";
        }
        String base = column.trim();
        int asIndex = base.toUpperCase(Locale.ROOT).indexOf(" AS ");
        if (asIndex >= 0) {
            base = base.substring(0, asIndex).trim();
        }
        int dotIndex = base.lastIndexOf('.');
        if (dotIndex >= 0) {
            base = base.substring(dotIndex + 1);
        }
        return base;
    }

    /** Alias of "bucket_id AS x" -> "x", else null. */
    @Nullable
    private static String aliasOf(String column) {
        if (column == null) {
            return null;
        }
        int asIndex = column.toUpperCase(Locale.ROOT).indexOf(" AS ");
        return asIndex >= 0 ? column.substring(asIndex + 4).trim() : null;
    }

    private static int findColumnIndex(Cursor cursor, String requested) {
        int index = cursor.getColumnIndex(requested);
        if (index >= 0) {
            return index;
        }
        String alias = aliasOf(requested);
        if (alias != null) {
            index = cursor.getColumnIndex(alias);
            if (index >= 0) {
                return index;
            }
        }
        return cursor.getColumnIndex(baseColumnName(requested));
    }

    /**
     * Column names for the cursor handed to the guest: the alias when the
     * projection has one ("COUNT(*) AS count" -> "count"), otherwise the
     * base name ("media._id" -> "_id"). Keeping the raw projection
     * expression made getColumnIndexOrThrow("count") throw in the guest.
     * A bare aggregate with no alias keeps its expression, like SQLite.
     */
    private static String[] outputColumnNames(String[] columns) {
        String[] names = new String[columns.length];
        for (int i = 0; i < columns.length; i++) {
            String alias = aliasOf(columns[i]);
            if (alias != null && !alias.isEmpty()) {
                names[i] = alias;
            } else if (columns[i] != null && columns[i].contains("(")) {
                names[i] = columns[i].trim();
            } else {
                names[i] = baseColumnName(columns[i]);
            }
        }
        return names;
    }

    private static final class Row {
        final Object[] values;
        /** date_modified (s), falling back to date_added / datetaken. */
        long sortKey;
        long idValue;
        long dateModified;
        long dateAdded;
        /** Milliseconds, as MediaStore stores datetaken. */
        long dateTaken;
        long sizeValue;
        String displayName;
        /** True for rows that came from the real MediaStore. */
        boolean real;
        /** Raw (un-offset) real id, for mirror-copy source URI/cache key. */
        long realId;
        String mimeType;
        /**
         * Mirror cache namespace (img/vid/file/downloads/thumb-img/
         * thumb-vid/bucket): the same raw id exists in several
         * MediaStore tables, so the cache key must say which one.
         */
        String mirrorNamespace;
        /** Raw image_id/video_id for thumbnail rows, else 0. */
        long ownerId;
        /** Cover/item date_modified for the mirror cache key. */
        long mirrorDateModified;
        /** Cover/item _size for mirror validation; 0 = unknown. */
        long mirrorSize;
        /** Every _data column index in values (projection may repeat it). */
        int[] dataIndexes = new int[0];
        /** relative_path / _display_name indexes, rewritten to the mirror. */
        int[] relativePathIndexes = new int[0];
        int[] displayNameIndexes = new int[0];
        int[] bucketDisplayNameIndexes = new int[0];
        /**
         * Explicit public real URI to copy from (synthesized thumbnail
         * rows copy the owner item, not a thumbnails URI); null = derive
         * from the guest URI + realId.
         */
        Uri mirrorSourceUri;

        Row(Object[] values, long sortKey) {
            this.values = values;
            this.sortKey = sortKey;
        }
    }

    /** Mirror cache namespace for rows read through this URI. */
    private static String mirrorNamespaceFor(Uri uri) {
        if (isThumbnailsUri(uri)) {
            return "video".equals(uri.getPathSegments().get(1))
                    ? "thumb-vid" : "thumb-img";
        }
        if (isDownloadsUri(uri)) {
            return "downloads";
        }
        if (BlackBoxMediaContract.isImagesUri(uri)) {
            return "img";
        }
        if (BlackBoxMediaContract.isVideosUri(uri)) {
            return "vid";
        }
        return "file";
    }

    /** All indexes of {@code name} in the guest projection. */
    private static int[] indexesOfColumn(String[] columns, String name) {
        List<Integer> indexes = new ArrayList<>();
        for (int i = 0; i < columns.length; i++) {
            boolean match = BlackBoxMediaContract.COL_DATA.equalsIgnoreCase(name)
                    ? isDataColumnExpr(columns[i])
                    : name.equalsIgnoreCase(baseColumnName(columns[i]));
            if (match) {
                indexes.add(i);
            }
        }
        int[] result = new int[indexes.size()];
        for (int i = 0; i < indexes.size(); i++) {
            result[i] = indexes.get(i);
        }
        return result;
    }

    private static final Pattern ID_COLUMN_TOKEN = Pattern.compile(
            "(?i)\\b(_id|image_id|video_id)\\b");

    private static boolean referencesIdColumn(@Nullable String column) {
        return column != null && ID_COLUMN_TOKEN.matcher(column).find();
    }

    /** First id column named in an expression, lower-case, or "". */
    private static String idColumnNameOf(@Nullable String column) {
        if (column == null) {
            return "";
        }
        Matcher matcher = ID_COLUMN_TOKEN.matcher(column);
        return matcher.find() ? matcher.group(1).toLowerCase(Locale.ROOT) : "";
    }

    /**
     * Id projection shapes whose numeric value can be offset into
     * guest id space: plain/parenthesised/CAST/shifted id column
     * and MAX/MIN(id) aggregates (bucket covers).
     */
    private static boolean isOffsetableIdExpr(@Nullable String column) {
        if (column == null) {
            return false;
        }
        String trimmed = column.trim();
        if (Pattern.compile("(?is)^(?:max|min)\\s*\\(\\s*(?:\\w+\\.)?"
                        + "(?:_id|image_id|video_id)\\s*\\)"
                        + "(?:\\s+as\\s+\\w+)?$")
                .matcher(trimmed).matches()) {
            return true;
        }
        return Pattern.compile("(?is)^" + idColumnExpr(ID_COLUMNS)
                        + "(?:\\s+as\\s+\\w+)?$")
                .matcher(trimmed).matches();
    }

    /**
     * Copy a source cursor into rows shaped exactly like the guest's
     * projection. Real rows get offset _ids (and offset image_id/video_id
     * on thumbnails) and a placeholder null _data: the real file path
     * must not leak into the guest, whose filesystem hooks would redirect
     * it into the virtual tree (wrong/missing file). finishMerged later
     * replaces _data with the mirror-copy path for rows actually
     * returned (see mirror materialization above); rows that cannot be
     * copied keep null and fall back to content-URI opens. Virtual rows
     * keep their _data as before.
     */
    private static List<Row> materialize(Cursor cursor, String[] columns, boolean real,
                                         int userId, Uri uri, @Nullable String namespaceOverride) {
        List<Row> rows = new ArrayList<>();
        if (cursor == null) {
            return rows;
        }
        int[] indexes = new int[columns.length];
        for (int i = 0; i < columns.length; i++) {
            indexes[i] = findColumnIndex(cursor, columns[i]);
        }
        int dateModifiedIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_DATE_MODIFIED);
        int dateAddedIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_DATE_ADDED);
        int dateTakenIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_DATE_TAKEN);
        int idIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_ID);
        int sizeIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_SIZE);
        int displayNameIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_DISPLAY_NAME);
        int mimeIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_MIME_TYPE);
        int ownerIndex = isThumbnailsUri(uri)
                ? cursor.getColumnIndex(thumbnailOwnerColumn(uri)) : -1;
        int[] dataColumnIndexes = indexesOfColumn(columns, BlackBoxMediaContract.COL_DATA);
        while (rows.size() < MAX_MERGED_ROWS && cursor.moveToNext()) {
            Object[] values = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                String base = baseColumnName(columns[i]);
                if ("volume_name".equalsIgnoreCase(base)
                        && PLAIN_COLUMN.matcher(columns[i]).matches()) {
                    String volume = BlackBoxMediaContract.volumeOf(uri);
                    values[i] = volume != null ? volume
                            : BlackBoxMediaContract.EXTERNAL_VOLUME;
                    continue;
                }
                if (real && "kind".equalsIgnoreCase(base)
                        && PLAIN_COLUMN.matcher(columns[i]).matches()) {
                    // Stripped before forwarding; MINI_KIND default.
                    values[i] = 1;
                    continue;
                }
                if (BlackBoxMediaContract.COL_USER_ID.equalsIgnoreCase(base)
                        && PLAIN_COLUMN.matcher(columns[i]).matches()) {
                    values[i] = userId;
                    continue;
                }
                if (BlackBoxMediaContract.COL_CANONICAL_PATH.equalsIgnoreCase(base)
                        || BlackBoxMediaContract.COL_ROOT_PATH.equalsIgnoreCase(base)) {
                    values[i] = null;
                    continue;
                }
                if (real && referencesSensitiveColumn(columns[i])) {
                    // Any expression touching _data / latitude /
                    // longitude / xmp / internal columns: null.
                    // Plain _data and MAX(_data) are refilled with
                    // the mirror path in finishMerged; the real
                    // value never surfaces.
                    values[i] = null;
                    continue;
                }
                if (real && isPathNameExpression(columns[i])) {
                    // substr(relative_path,...) etc. would leak the
                    // real folder/name even after the plain columns
                    // are rewritten to the mirror.
                    values[i] = null;
                    continue;
                }
                if (real && referencesIdColumn(columns[i])
                        && !isOffsetableIdExpr(columns[i])
                        && !isCountColumn(columns[i])) {
                    // Unrecognised id expression: null rather than
                    // a raw (un-offset) real id.
                    values[i] = null;
                    continue;
                }
                int index = indexes[i];
                if (index < 0 || cursor.isNull(index)) {
                    values[i] = defaultValueFor(base);
                    continue;
                }
                Object value;
                switch (cursor.getType(index)) {
                    case Cursor.FIELD_TYPE_INTEGER:
                        value = cursor.getLong(index);
                        break;
                    case Cursor.FIELD_TYPE_FLOAT:
                        value = cursor.getDouble(index);
                        break;
                    case Cursor.FIELD_TYPE_BLOB:
                        value = cursor.getBlob(index);
                        break;
                    default:
                        value = cursor.getString(index);
                        break;
                }
                if (real && isOffsetableIdExpr(columns[i])
                        && value instanceof Number) {
                    long rawId = ((Number) value).longValue();
                    if (rawId > 0 && rawId < REAL_ID_OFFSET) {
                        value = rawId + REAL_ID_OFFSET;
                    }
                }
                values[i] = value;
            }
            long sortKey = 0;
            if (dateModifiedIndex >= 0 && !cursor.isNull(dateModifiedIndex)) {
                sortKey = cursor.getLong(dateModifiedIndex);
            }
            if (sortKey <= 0 && dateAddedIndex >= 0 && !cursor.isNull(dateAddedIndex)) {
                sortKey = cursor.getLong(dateAddedIndex);
            }
            if (sortKey <= 0 && dateTakenIndex >= 0 && !cursor.isNull(dateTakenIndex)) {
                sortKey = cursor.getLong(dateTakenIndex) / 1000L;
            }
            Row row = new Row(values, sortKey);
            if (idIndex >= 0 && !cursor.isNull(idIndex)) {
                long rawId = cursor.getLong(idIndex);
                row.idValue = real && rawId > 0 && rawId < REAL_ID_OFFSET
                        ? rawId + REAL_ID_OFFSET : rawId;
            }
            if (dateModifiedIndex >= 0 && !cursor.isNull(dateModifiedIndex)) {
                row.dateModified = cursor.getLong(dateModifiedIndex);
            }
            if (dateAddedIndex >= 0 && !cursor.isNull(dateAddedIndex)) {
                row.dateAdded = cursor.getLong(dateAddedIndex);
            }
            if (dateTakenIndex >= 0 && !cursor.isNull(dateTakenIndex)) {
                row.dateTaken = cursor.getLong(dateTakenIndex);
            }
            if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                row.sizeValue = cursor.getLong(sizeIndex);
            }
            if (displayNameIndex >= 0 && !cursor.isNull(displayNameIndex)) {
                row.displayName = cursor.getString(displayNameIndex);
            }
            row.real = real;
            row.dataIndexes = dataColumnIndexes;
            row.relativePathIndexes = indexesOfColumn(columns,
                    BlackBoxMediaContract.COL_RELATIVE_PATH);
            row.displayNameIndexes = indexesOfColumn(columns,
                    BlackBoxMediaContract.COL_DISPLAY_NAME);
            row.bucketDisplayNameIndexes = indexesOfColumn(columns,
                    BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME);
            row.mirrorNamespace = namespaceOverride != null
                    ? namespaceOverride : mirrorNamespaceFor(uri);
            row.mirrorDateModified = row.dateModified;
            row.mirrorSize = row.sizeValue;
            if (ownerIndex >= 0 && !cursor.isNull(ownerIndex)) {
                row.ownerId = cursor.getLong(ownerIndex);
            }
            if (real && idIndex >= 0 && !cursor.isNull(idIndex)) {
                row.realId = cursor.getLong(idIndex);
            }
            if (mimeIndex >= 0 && !cursor.isNull(mimeIndex)) {
                row.mimeType = cursor.getString(mimeIndex);
            }
            rows.add(row);
        }
        return rows;
    }

    @Nullable
    private static Object defaultValueFor(String baseColumn) {
        if ("orientation".equalsIgnoreCase(baseColumn)
                || "is_favorite".equalsIgnoreCase(baseColumn)
                || "is_trashed".equalsIgnoreCase(baseColumn)) {
            return 0;
        }
        if ("volume_name".equalsIgnoreCase(baseColumn)) {
            return BlackBoxMediaContract.EXTERNAL_VOLUME;
        }
        if ("kind".equalsIgnoreCase(baseColumn)) {
            return 1;
        }
        if ("owner_package_name".equalsIgnoreCase(baseColumn)) {
            return "";
        }
        return null;
    }

    private Cursor queryRealItem(Uri uri, String[] projection, String selection,
                                 String[] selectionArgs, String sortOrder, int userId) {
        Cursor cursor = queryRealItemMaterialized(uri, realItemUri(uri),
                projection, selection, selectionArgs, sortOrder, userId);
        if (cursor == null) {
            Slog.w(TAG, "query: real item fallback failed band=" + idBand(uri));
            String[] columns = ensureDataColumn(isThumbnailsUri(uri)
                    ? thumbnailColumns(uri, projection) : columnsOf(projection));
            return finishMerged(new ArrayList<Row>(), columns, null, uri, userId, true);
        }
        return cursor;
    }

    /**
     * One real item, materialized: _id offset, _data = mirror copy.
     * Item queries always materialize (the guest selected this item),
     * regardless of the collection row/video caps. Returns null when
     * the real provider is unavailable so the caller can fall back.
     */
    @Nullable
    private Cursor queryRealItemMaterialized(Uri guestUri, Uri realUri, String[] projection,
                                             String selection, String[] selectionArgs,
                                             String sortOrder, int userId) {
        String[] columns = ensureDataColumn(isThumbnailsUri(guestUri)
                ? thumbnailColumns(guestUri, projection) : columnsOf(projection));
        OwnerSelection realSel = rewriteLiteralIdSelection(selection, selectionArgs);
        Cursor realCursor = queryRealMediaStore(realUri,
                sanitizeProjection(sourceProjection(guestUri, columns)),
                realSel.selection,
                adjustOffsetArgs(realSel.selection, realSel.args), sortOrder);
        if (realCursor == null) {
            return null;
        }
        List<Row> rows;
        try {
            rows = materialize(realCursor, columns, true, userId, guestUri, null);
        } finally {
            realCursor.close();
        }
        return finishMerged(rows, columns, null, guestUri, userId, true);
    }

    private static final class OwnerSelection {
        final String selection;
        final String[] args;

        OwnerSelection(String selection, String[] args) {
            this.selection = selection;
            this.args = args;
        }
    }

    // Literal id conditions share the placeholder column-expression
    // shape (parenthesised / CAST / shifted), for owner columns and
    // plain _id alike. Group layout is identical for both so one
    // engine serves both: IN (prefix, not, content), BETWEEN
    // (prefix, lower, and, upper), compare (column, op, gap, value),
    // reversed (value, gap, op, column).
    private static Pattern inLiteralPattern(String columns) {
        // Content allows one nesting level so CAST(5 AS INTEGER)
        // elements are still seen (and mapped) instead of slipping
        // past the whole IN rewrite.
        return Pattern.compile(
                "(?is)(?:^|[^\\w.])(" + idColumnExpr(columns)
                        + "\\s+(not\\s+)?in\\s*)\\(((?:[^()]|\\([^()]*\\))*)\\)");
    }

    private static Pattern betweenLiteralPattern(String columns) {
        return Pattern.compile(
                "(?is)(?:^|[^\\w.])(" + idColumnExpr(columns)
                        + "\\s+between\\s+)(?:cast\\s*\\(\\s*)?(-?\\d+)"
                        + "(?:\\s+as\\s+\\w+\\s*\\))?(\\s+and\\s+)"
                        + "(?:cast\\s*\\(\\s*)?(-?\\d+)(?:\\s+as\\s+\\w+\\s*\\))?");
    }

    private static Pattern compareLiteralPattern(String columns) {
        return Pattern.compile(
                "(?is)(?:^|[^\\w.])(" + idColumnExpr(columns) + "\\s*)"
                        + "(=|!=|<>|<=|>=|<|>)(\\s*\\(?\\s*)"
                        + "(?:cast\\s*\\(\\s*)?(-?\\d+)"
                        + "(?:\\s+as\\s+\\w+\\s*\\))?");
    }

    private static Pattern compareLiteralReversedPattern(String columns) {
        return Pattern.compile(
                "(?is)(?<![\\w.])(?:cast\\s*\\(\\s*)?(-?\\d+)"
                        + "(?:\\s+as\\s+\\w+\\s*\\))?(\\s*)"
                        + "(=|!=|<>|<=|>=|<|>)"
                        + "(\\s*" + idColumnExpr(columns) + ")(?![\\w])");
    }

    private static final Pattern OWNER_IN_LITERAL =
            inLiteralPattern(OWNER_ID_COLUMNS);
    private static final Pattern OWNER_BETWEEN_LITERAL =
            betweenLiteralPattern(OWNER_ID_COLUMNS);
    private static final Pattern OWNER_COMPARE_LITERAL =
            compareLiteralPattern(OWNER_ID_COLUMNS);
    private static final Pattern OWNER_COMPARE_LITERAL_REVERSED =
            compareLiteralReversedPattern(OWNER_ID_COLUMNS);

    private static final Pattern ID_IN_LITERAL =
            inLiteralPattern("(?:_id)");
    private static final Pattern ID_BETWEEN_LITERAL =
            betweenLiteralPattern("(?:_id)");
    private static final Pattern ID_COMPARE_LITERAL =
            compareLiteralPattern("(?:_id)");
    private static final Pattern ID_COMPARE_LITERAL_REVERSED =
            compareLiteralReversedPattern("(?:_id)");

    /** Blank out single-quoted strings, preserving length/offsets. */
    private static String maskQuotedStrings(String selection) {
        char[] masked = selection.toCharArray();
        boolean inQuote = false;
        for (int i = 0; i < masked.length; i++) {
            if (masked[i] == '\'') {
                if (inQuote && i + 1 < masked.length && masked[i + 1] == '\'') {
                    masked[i] = ' ';
                    masked[i + 1] = ' ';
                    i++;
                    continue;
                }
                inQuote = !inQuote;
                masked[i] = ' ';
            } else if (inQuote) {
                masked[i] = ' ';
            }
        }
        return new String(masked);
    }

    /**
     * Map a literal id value to the real provider's space, or null
     * when it denotes a virtual id in an IN list (drop the element).
     * Offset ids become raw; virtual ids become the -1 sentinel
     * (shifted by any column arithmetic). Huge literals clamp to
     * Long.MAX/MIN instead of crashing or inverting range meaning.
     */
    @Nullable
    private static String mapLiteralOwnerId(String literal, boolean inList,
                                            long shift) {
        long value = parseClampedLong(literal);
        if (value == Long.MAX_VALUE || value == Long.MIN_VALUE) {
            return String.valueOf(value);
        }
        long effective = value - shift;
        if (effective >= REAL_ID_OFFSET
                && effective < REAL_ID_OFFSET + MAX_RAW_REAL_ID) {
            return String.valueOf(value - REAL_ID_OFFSET);
        }
        if (effective > 0 && effective < REAL_ID_OFFSET) {
            return inList ? null : String.valueOf(-1L + shift);
        }
        return String.valueOf(value);
    }

    private static final class SelectionEdit {
        final int start;
        final int end;
        final String text;

        SelectionEdit(int start, int end, String text) {
            this.start = start;
            this.end = end;
            this.text = text;
        }
    }

    /**
     * Rewrite literal thumbnail-owner conditions so a virtual owner
     * can never match the real thumbnail sharing its numeric id:
     * image_id=5 becomes image_id=-1, image_id=1000000005 becomes
     * image_id=5, IN lists keep only offset entries (rewritten raw)
     * and drop virtual ones (placeholder or literal), BETWEEN bounds
     * map the same way. Placeholder comparisons are handled by the
     * caller. Quoted strings are masked out before matching.
     */
    private static OwnerSelection sanitizeThumbnailOwnerSelection(
            @Nullable String selection, @Nullable String[] selectionArgs) {
        return sanitizeLiteralSelection(selection, selectionArgs,
                OWNER_IN_LITERAL, OWNER_BETWEEN_LITERAL,
                OWNER_COMPARE_LITERAL, OWNER_COMPARE_LITERAL_REVERSED);
    }

    /**
     * 1.13: literal _id conditions rewritten for the real provider:
     * offset ids become raw, virtual ids become -1 / drop from IN
     * lists, so a guest literal can neither miss its real row nor
     * match the real row sharing a virtual numeric id.
     */
    private static OwnerSelection rewriteLiteralIdSelection(
            @Nullable String selection, @Nullable String[] selectionArgs) {
        return sanitizeLiteralSelection(selection, selectionArgs,
                ID_IN_LITERAL, ID_BETWEEN_LITERAL,
                ID_COMPARE_LITERAL, ID_COMPARE_LITERAL_REVERSED);
    }

    private static OwnerSelection sanitizeLiteralSelection(
            @Nullable String selection, @Nullable String[] selectionArgs,
            Pattern inPattern, Pattern betweenPattern,
            Pattern comparePattern, Pattern reversedPattern) {
        if (selection == null) {
            return new OwnerSelection(null, selectionArgs);
        }
        String masked = maskQuotedStrings(selection);
        List<SelectionEdit> edits = new ArrayList<>();
        Set<Integer> droppedArgs = new HashSet<>();

        Matcher inMatcher = inPattern.matcher(masked);
        while (inMatcher.find()) {
            long shift = extractIdShift(inMatcher.group(1));
            String content = inMatcher.group(3);
            int contentStart = inMatcher.start(3);
            List<String> kept = new ArrayList<>();
            int elementStart = 0;
            for (int i = 0; i <= content.length(); i++) {
                if (i < content.length() && content.charAt(i) != ',') {
                    continue;
                }
                String element = content.substring(elementStart, i).trim();
                int absoluteStart = contentStart + elementStart;
                elementStart = i + 1;
                if (element.isEmpty()) {
                    continue;
                }
                Matcher castElement = Pattern.compile(
                        "(?is)^cast\\s*\\(\\s*(-?\\d+)\\s+as\\s+\\w+\\s*\\)$")
                        .matcher(element);
                if (element.matches("-?\\d+")) {
                    String mapped = mapLiteralOwnerId(element, true, shift);
                    if (mapped != null) {
                        kept.add(mapped);
                    }
                } else if (castElement.matches()) {
                    String mapped = mapLiteralOwnerId(
                            castElement.group(1), true, shift);
                    if (mapped != null) {
                        kept.add(mapped);
                    }
                } else if ("?".equals(element)) {
                    int argIndex = countChar(
                            masked.substring(0, absoluteStart), '?');
                    boolean drop = false;
                    if (selectionArgs != null && argIndex < selectionArgs.length
                            && selectionArgs[argIndex] != null) {
                        try {
                            long effective = parseClampedLong(
                                    selectionArgs[argIndex]) - shift;
                            drop = effective > 0
                                    && effective < REAL_ID_OFFSET;
                        } catch (NumberFormatException ignored) {
                            // Keep; caller forwards non-numeric as-is.
                        }
                    }
                    if (drop) {
                        droppedArgs.add(argIndex);
                    } else {
                        kept.add("?");
                    }
                } else {
                    kept.add(element);
                }
            }
            String replacement = kept.isEmpty()
                    ? (inMatcher.group(2) != null ? "-1" : "NULL")
                    : joinComma(kept);
            edits.add(new SelectionEdit(contentStart,
                    contentStart + content.length(), replacement));
        }

        Matcher betweenMatcher = betweenPattern.matcher(masked);
        while (betweenMatcher.find()) {
            edits.add(new SelectionEdit(betweenMatcher.start(1),
                    betweenMatcher.end(),
                    betweenMatcher.group(1)
                            + mapLiteralOwnerId(betweenMatcher.group(2), false,
                                    extractIdShift(betweenMatcher.group(1)))
                            + betweenMatcher.group(3)
                            + mapLiteralOwnerId(betweenMatcher.group(4), false,
                                    extractIdShift(betweenMatcher.group(1)))));
        }

        Matcher compareMatcher = comparePattern.matcher(masked);
        while (compareMatcher.find()) {
            String operator = compareMatcher.group(2);
            long shift = extractIdShift(compareMatcher.group(1));
            String mapped = mapLiteralOwnerId(compareMatcher.group(4), false, shift);
            // image_id < virtual / <= virtual covers virtual owners
            // only; mapping the value to -1 would invert that, so
            // pin it to the impossible owner instead.
            if (String.valueOf(-1L + shift).equals(mapped)
                    && ("<".equals(operator) || "<=".equals(operator))) {
                operator = "=";
            }
            edits.add(new SelectionEdit(compareMatcher.start(1),
                    compareMatcher.end(),
                    compareMatcher.group(1) + operator
                            + compareMatcher.group(3) + mapped));
        }

        Matcher reversedMatcher = reversedPattern.matcher(masked);
        while (reversedMatcher.find()) {
            String operator = reversedMatcher.group(3);
            long shift = extractIdShift(reversedMatcher.group(4));
            String mapped = mapLiteralOwnerId(reversedMatcher.group(1), false, shift);
            String replacement;
            if (String.valueOf(-1L + shift).equals(mapped)
                    && (">".equals(operator) || ">=".equals(operator))) {
                // virtual > image_id: virtual owners only, i.e. none.
                replacement = String.valueOf(-1L + shift) + " ="
                        + reversedMatcher.group(4);
            } else {
                replacement = mapped + reversedMatcher.group(2)
                        + operator + reversedMatcher.group(4);
            }
            edits.add(new SelectionEdit(reversedMatcher.start(),
                    reversedMatcher.end(), replacement));
        }

        if (edits.isEmpty() && droppedArgs.isEmpty()) {
            return new OwnerSelection(selection, selectionArgs);
        }
        Collections.sort(edits, new Comparator<SelectionEdit>() {
            @Override
            public int compare(SelectionEdit left, SelectionEdit right) {
                return Integer.compare(right.start, left.start);
            }
        });
        StringBuilder rebuilt = new StringBuilder(selection);
        int appliedFrom = Integer.MAX_VALUE;
        for (SelectionEdit edit : edits) {
            if (edit.end > appliedFrom) {
                continue;
            }
            rebuilt.replace(edit.start, edit.end, edit.text);
            appliedFrom = edit.start;
        }
        String[] args = selectionArgs;
        if (!droppedArgs.isEmpty() && selectionArgs != null) {
            List<String> keptArgs = new ArrayList<>();
            for (int i = 0; i < selectionArgs.length; i++) {
                if (!droppedArgs.contains(i)) {
                    keptArgs.add(selectionArgs[i]);
                }
            }
            args = keptArgs.toArray(new String[0]);
        }
        return new OwnerSelection(rebuilt.toString(), args);
    }

    private static String joinComma(List<String> parts) {
        StringBuilder builder = new StringBuilder();
        for (String part : parts) {
            if (builder.length() > 0) {
                builder.append(", ");
            }
            builder.append(part);
        }
        return builder.toString();
    }

    /**
     * Operator governing the i-th placeholder when it is compared to
     * image_id/video_id ("=", "!=", ...), "r"-prefixed when reversed
     * ("? = image_id"), or null for IN-list/other contexts.
     */
    @Nullable
    private static String ownerPlaceholderOperator(String selection, int argIndex) {
        String[] parts = maskQuotedStrings(selection).split("\\?", -1);
        if (argIndex >= parts.length - 1) {
            return null;
        }
        Matcher before = Pattern.compile(
                "(?is)(?:^|[^\\w.])" + idColumnExpr(OWNER_ID_COLUMNS)
                        + "\\s*(=|!=|<>|<=|>=|<|>)\\s*(?:\\(?\\s*|cast\\s*\\(\\s*)$")
                .matcher(parts[argIndex]);
        if (before.find()) {
            return before.group(1);
        }
        Matcher after = Pattern.compile(
                "(?is)^\\s*(=|!=|<>|<=|>=|<|>)\\s*"
                        + idColumnExpr(OWNER_ID_COLUMNS) + "(?:$|[^\\w])")
                .matcher(parts[argIndex + 1]);
        if (after.find()) {
            return "r" + after.group(1);
        }
        return null;
    }

    /**
     * Thumbnails collection: forward to the real provider with offset
     * ids stripped from image_id/video_id/_id args, then offset _id and
     * image_id/video_id back on the way out (materialize does both).
     * _data becomes the mirror copy of the thumbnail file, or stays
     * null when copying fails. There is no virtual thumbnails table, so
     * a query for a virtual (non-offset) owner id returns empty instead
     * of the real thumbnail that happens to share the numeric id.
     */
    // --- 1.13 thumbnails: kind stripping + synthesized fallback row ---

    private static final Pattern KIND_COMPARE = Pattern.compile(
            "(?is)(?:^|[^\\w.])(" + idColumnExpr("(?:kind)") + "\\s*)"
                    + "(=|!=|<>|<=|>=|<|>)(\\s*\\(?\\s*)(\\?|-?\\d+)");
    private static final Pattern KIND_COMPARE_REVERSED = Pattern.compile(
            "(?is)(?<![\\w.])(\\?|-?\\d+)(\\s*)(=|!=|<>|<=|>=|<|>)"
                    + "(\\s*" + idColumnExpr("(?:kind)") + ")(?![\\w])");
    private static final Pattern KIND_IN = Pattern.compile(
            "(?is)(?:^|[^\\w.])(" + idColumnExpr("(?:kind)")
                    + "\\s+(?:not\\s+)?in\\s*)\\(((?:[^()]|\\([^()]*\\))*)\\)");

    private static final class KindStrip {
        final String selection;
        final String[] args;
        final long kindValue;

        KindStrip(String selection, String[] args, long kindValue) {
            this.selection = selection;
            this.args = args;
            this.kindValue = kindValue;
        }
    }

    /**
     * Remove kind conditions before forwarding (newer real providers
     * reject the column or return empty for it), replacing each term
     * with 1=1 so AND/OR structure survives, dropping its placeholder
     * args, and remembering an equality kind value for synthesis.
     */
    private static KindStrip stripKindSelection(@Nullable String selection,
                                                @Nullable String[] selectionArgs) {
        if (selection == null) {
            return new KindStrip(null, selectionArgs, -1);
        }
        String masked = maskQuotedStrings(selection);
        List<SelectionEdit> edits = new ArrayList<>();
        Set<Integer> droppedArgs = new HashSet<>();
        long kindValue = -1;
        Matcher inMatcher = KIND_IN.matcher(masked);
        while (inMatcher.find()) {
            edits.add(new SelectionEdit(inMatcher.start(1), inMatcher.end(), "1=1"));
            String content = inMatcher.group(2);
            int contentStart = inMatcher.start(2);
            for (int i = 0; i < content.length(); i++) {
                if (content.charAt(i) == '?') {
                    droppedArgs.add(countChar(
                            masked.substring(0, contentStart + i), '?'));
                }
            }
        }
        Matcher compareMatcher = KIND_COMPARE.matcher(masked);
        while (compareMatcher.find()) {
            edits.add(new SelectionEdit(compareMatcher.start(1),
                    compareMatcher.end(), "1=1"));
            String value = compareMatcher.group(4);
            if ("?".equals(value)) {
                int argIndex = countChar(
                        masked.substring(0, compareMatcher.start(4)), '?');
                droppedArgs.add(argIndex);
                if ("=".equals(compareMatcher.group(2)) && selectionArgs != null
                        && argIndex < selectionArgs.length
                        && selectionArgs[argIndex] != null) {
                    try {
                        kindValue = parseClampedLong(selectionArgs[argIndex])
                                - extractIdShift(compareMatcher.group(1));
                    } catch (NumberFormatException ignored) {
                    }
                }
            } else if ("=".equals(compareMatcher.group(2))) {
                try {
                    kindValue = parseClampedLong(value)
                            - extractIdShift(compareMatcher.group(1));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        Matcher reversedMatcher = KIND_COMPARE_REVERSED.matcher(masked);
        while (reversedMatcher.find()) {
            edits.add(new SelectionEdit(reversedMatcher.start(),
                    reversedMatcher.end(), "1=1"));
            if ("?".equals(reversedMatcher.group(1))) {
                droppedArgs.add(countChar(
                        masked.substring(0, reversedMatcher.start(1)), '?'));
            }
        }
        if (edits.isEmpty()) {
            return new KindStrip(selection, selectionArgs, kindValue);
        }
        Collections.sort(edits, new Comparator<SelectionEdit>() {
            @Override
            public int compare(SelectionEdit left, SelectionEdit right) {
                return Integer.compare(right.start, left.start);
            }
        });
        StringBuilder rebuilt = new StringBuilder(selection);
        int appliedFrom = Integer.MAX_VALUE;
        for (SelectionEdit edit : edits) {
            if (edit.end > appliedFrom) {
                continue;
            }
            rebuilt.replace(edit.start, edit.end, edit.text);
            appliedFrom = edit.start;
        }
        String[] args = selectionArgs;
        if (!droppedArgs.isEmpty() && selectionArgs != null) {
            List<String> keptArgs = new ArrayList<>();
            for (int i = 0; i < selectionArgs.length; i++) {
                if (!droppedArgs.contains(i)) {
                    keptArgs.add(selectionArgs[i]);
                }
            }
            args = keptArgs.toArray(new String[0]);
        }
        return new KindStrip(rebuilt.toString(), args, kindValue);
    }

    /**
     * Raw owner id when the selection pins exactly one real owner
     * (equality / single-entry IN, literal or placeholder) and nothing
     * else besides kind terms; -1 otherwise. Only then may an empty
     * real thumbnails result be synthesized without violating filters.
     */
    private static long parseUniqueThumbnailOwner(Uri uri,
                                                  @Nullable String selection,
                                                  @Nullable String[] selectionArgs) {
        if (selection == null) {
            return -1;
        }
        String ownerColumn = thumbnailOwnerColumn(uri);
        String masked = maskQuotedStrings(selection);
        Set<Long> owners = new HashSet<>();
        List<SelectionEdit> edits = new ArrayList<>();
        Pattern inPattern = inLiteralPattern("(?:"
                + ownerColumn + ")");
        Matcher inMatcher = inPattern.matcher(masked);
        while (inMatcher.find()) {
            if (inMatcher.group(2) != null) {
                return -1;
            }
            edits.add(new SelectionEdit(inMatcher.start(1), inMatcher.end(), "1=1"));
            String content = inMatcher.group(3);
            int contentStart = inMatcher.start(3);
            int elementStart = 0;
            for (int i = 0; i <= content.length(); i++) {
                if (i < content.length() && content.charAt(i) != ',') {
                    continue;
                }
                String element = content.substring(elementStart, i).trim();
                int absoluteStart = contentStart + elementStart;
                elementStart = i + 1;
                if (element.isEmpty()) {
                    continue;
                }
                Long value = null;
                long shift = extractIdShift(inMatcher.group(1));
                Matcher castElement = Pattern.compile(
                        "(?is)^cast\\s*\\(\\s*(-?\\d+)\\s+as\\s+\\w+\\s*\\)$")
                        .matcher(element);
                if (element.matches("-?\\d+")) {
                    value = parseClampedLong(element) - shift;
                } else if (castElement.matches()) {
                    value = parseClampedLong(castElement.group(1)) - shift;
                } else if ("?".equals(element) && selectionArgs != null) {
                    int argIndex = countChar(
                            masked.substring(0, absoluteStart), '?');
                    if (argIndex < selectionArgs.length
                            && selectionArgs[argIndex] != null) {
                        try {
                            value = parseClampedLong(
                                    selectionArgs[argIndex]) - shift;
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                if (value == null || !addMappedOwner(owners, value)) {
                    return -1;
                }
            }
        }
        Pattern comparePattern = Pattern.compile(
                "(?is)(?:^|[^\\w.])(" + idColumnExpr("(?:"
                        + ownerColumn + ")") + "\\s*)(=)(\\s*\\(?\\s*)"
                        + "(?:cast\\s*\\(\\s*)?(\\?|-?\\d+)"
                        + "(?:\\s+as\\s+\\w+\\s*\\))?");
        Matcher compareMatcher = comparePattern.matcher(masked);
        while (compareMatcher.find()) {
            edits.add(new SelectionEdit(compareMatcher.start(1),
                    compareMatcher.end(), "1=1"));
            String element = compareMatcher.group(4);
            Long value = null;
            if ("?".equals(element)) {
                int argIndex = countChar(
                        masked.substring(0, compareMatcher.start(4)), '?');
                if (selectionArgs != null && argIndex < selectionArgs.length
                        && selectionArgs[argIndex] != null) {
                    try {
                        value = parseClampedLong(selectionArgs[argIndex]);
                    } catch (NumberFormatException ignored) {
                    }
                }
            } else {
                value = parseClampedLong(element);
            }
            if (value != null) {
                value -= extractIdShift(compareMatcher.group(1));
            }
            if (value == null || !addMappedOwner(owners, value)) {
                return -1;
            }
        }
        Pattern reversedPattern = Pattern.compile(
                "(?is)(?<![\\w.])(?:cast\\s*\\(\\s*)?(\\?|-?\\d+)"
                        + "(?:\\s+as\\s+\\w+\\s*\\))?(\\s*)(=)"
                        + "(\\s*" + idColumnExpr("(?:"
                        + ownerColumn + ")") + ")(?![\\w])");
        Matcher reversedMatcher = reversedPattern.matcher(masked);
        while (reversedMatcher.find()) {
            edits.add(new SelectionEdit(reversedMatcher.start(),
                    reversedMatcher.end(), "1=1"));
            String element = reversedMatcher.group(1);
            Long value = null;
            if ("?".equals(element)) {
                int argIndex = countChar(
                        masked.substring(0, reversedMatcher.start(1)), '?');
                if (selectionArgs != null && argIndex < selectionArgs.length
                        && selectionArgs[argIndex] != null) {
                    try {
                        value = parseClampedLong(selectionArgs[argIndex]);
                    } catch (NumberFormatException ignored) {
                    }
                }
            } else {
                value = parseClampedLong(element);
            }
            if (value != null) {
                value -= extractIdShift(reversedMatcher.group(4));
            }
            if (value == null || !addMappedOwner(owners, value)) {
                return -1;
            }
        }
        if (owners.size() != 1) {
            return -1;
        }
        // Residual must be only the replaced terms, kind terms and
        // boolean glue -- any other filter disqualifies synthesis.
        String residual = stripKindSelection(selection, selectionArgs).selection;
        if (residual == null) {
            return -1;
        }
        String maskedResidual = maskQuotedStrings(residual);
        // Recompute edits on the kind-stripped text by blanking owner
        // terms again with the same patterns.
        maskedResidual = inPattern.matcher(maskedResidual).replaceAll(" 1=1 ");
        maskedResidual = comparePattern.matcher(maskedResidual).replaceAll(" 1=1 ");
        maskedResidual = reversedPattern.matcher(maskedResidual).replaceAll(" 1=1 ");
        String glue = maskedResidual
                .replaceAll("(?i)\\b(and|or)\\b", " ")
                .replace("1=1", " ")
                .replaceAll("[\\s()]", "");
        if (!glue.isEmpty()) {
            return -1;
        }
        return owners.iterator().next();
    }

    /** Map a guest owner id to raw; false for virtual/invalid owners. */
    private static boolean addMappedOwner(Set<Long> owners, long guestId) {
        if (guestId >= REAL_ID_OFFSET && guestId < REAL_ID_OFFSET + MAX_RAW_REAL_ID) {
            owners.add(guestId - REAL_ID_OFFSET);
            return true;
        }
        return false;
    }

    /**
     * Synthesized thumbnail row for one real owner whose thumbnail the
     * real provider did not return: _data becomes a mirror copy of the
     * owner item itself (full-size), width/height are the owner's.
     */
    @Nullable
    private Row synthesizeThumbnailRow(Uri uri, String[] columns, long ownerRaw,
                                       long kindValue) {
        boolean video = "video".equals(uri.getPathSegments().get(1));
        String volume = BlackBoxMediaContract.volumeOf(uri);
        if (volume == null) {
            volume = BlackBoxMediaContract.EXTERNAL_VOLUME;
        }
        Uri ownerUri = new Uri.Builder()
                .scheme("content")
                .authority(BlackBoxMediaContract.PUBLIC_AUTHORITY)
                .appendPath(volume)
                .appendPath(video ? "video" : "images")
                .appendPath("media")
                .appendPath(String.valueOf(ownerRaw))
                .build();
        Cursor ownerCursor = queryRealMediaStore(ownerUri, new String[]{
                BlackBoxMediaContract.COL_ID,
                BlackBoxMediaContract.COL_SIZE,
                BlackBoxMediaContract.COL_DATE_MODIFIED,
                BlackBoxMediaContract.COL_DATE_ADDED,
                BlackBoxMediaContract.COL_DATE_TAKEN,
                BlackBoxMediaContract.COL_DISPLAY_NAME,
                BlackBoxMediaContract.COL_MIME_TYPE,
                BlackBoxMediaContract.COL_WIDTH,
                BlackBoxMediaContract.COL_HEIGHT
        }, null, null, null);
        if (ownerCursor == null) {
            return null;
        }
        try {
            if (!ownerCursor.moveToFirst()) {
                return null;
            }
            long size = longColumn(ownerCursor, BlackBoxMediaContract.COL_SIZE);
            long dateModified = longColumn(ownerCursor,
                    BlackBoxMediaContract.COL_DATE_MODIFIED);
            long dateAdded = longColumn(ownerCursor,
                    BlackBoxMediaContract.COL_DATE_ADDED);
            long dateTaken = longColumn(ownerCursor,
                    BlackBoxMediaContract.COL_DATE_TAKEN);
            long width = longColumn(ownerCursor, BlackBoxMediaContract.COL_WIDTH);
            long height = longColumn(ownerCursor, BlackBoxMediaContract.COL_HEIGHT);
            String displayName = stringColumn(ownerCursor,
                    BlackBoxMediaContract.COL_DISPLAY_NAME);
            String mimeType = stringColumn(ownerCursor,
                    BlackBoxMediaContract.COL_MIME_TYPE);
            long guestId = ownerRaw + REAL_ID_OFFSET;
            // Own id band, distinct from the owner item id and from
            // every real thumbnail guest id (see SYNTH_THUMB_ID_OFFSET).
            long synthId = ownerRaw < REAL_ID_OFFSET - SYNTH_THUMB_ID_OFFSET
                    ? SYNTH_THUMB_ID_OFFSET + ownerRaw : guestId;
            Object[] values = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                String base = baseColumnName(columns[i]);
                if (referencesSensitiveColumn(columns[i])
                        && !"kind".equalsIgnoreCase(base)) {
                    values[i] = null;
                } else if (isPathNameExpression(columns[i])) {
                    values[i] = null;
                } else if (isOffsetableIdExpr(columns[i])) {
                    long shift = extractIdShift(columns[i]);
                    values[i] = (BlackBoxMediaContract.COL_ID.equalsIgnoreCase(
                            idColumnNameOf(columns[i])) ? synthId : guestId)
                            + shift;
                } else if (referencesIdColumn(columns[i])
                        && !isCountColumn(columns[i])) {
                    values[i] = null;
                } else if ("kind".equalsIgnoreCase(base)) {
                    values[i] = kindValue > 0 ? kindValue : 1;
                } else if (BlackBoxMediaContract.COL_WIDTH.equalsIgnoreCase(base)) {
                    values[i] = width;
                } else if (BlackBoxMediaContract.COL_HEIGHT.equalsIgnoreCase(base)) {
                    values[i] = height;
                } else if (BlackBoxMediaContract.COL_SIZE.equalsIgnoreCase(base)) {
                    values[i] = size;
                } else if (BlackBoxMediaContract.COL_DATE_MODIFIED.equalsIgnoreCase(base)) {
                    values[i] = dateModified;
                } else if (BlackBoxMediaContract.COL_DATE_ADDED.equalsIgnoreCase(base)) {
                    values[i] = dateAdded;
                } else if (BlackBoxMediaContract.COL_DATE_TAKEN.equalsIgnoreCase(base)) {
                    values[i] = dateTaken;
                } else if (BlackBoxMediaContract.COL_DISPLAY_NAME.equalsIgnoreCase(base)) {
                    values[i] = displayName;
                } else if (BlackBoxMediaContract.COL_MIME_TYPE.equalsIgnoreCase(base)) {
                    values[i] = mimeType;
                } else if ("volume_name".equalsIgnoreCase(base)) {
                    values[i] = volume;
                } else {
                    values[i] = defaultValueFor(base);
                }
            }
            Row row = new Row(values, dateModified > 0 ? dateModified : dateAdded);
            row.idValue = synthId;
            row.dateModified = dateModified;
            row.dateAdded = dateAdded;
            row.dateTaken = dateTaken;
            row.sizeValue = size;
            row.displayName = displayName;
            row.real = true;
            row.realId = ownerRaw;
            row.ownerId = ownerRaw;
            row.mirrorNamespace = video ? "thumb-vid" : "thumb-img";
            row.mirrorDateModified = dateModified;
            row.mirrorSize = size;
            row.mimeType = mimeType;
            row.mirrorSourceUri = ownerUri;
            row.dataIndexes = indexesOfColumn(columns,
                    BlackBoxMediaContract.COL_DATA);
            row.relativePathIndexes = indexesOfColumn(columns,
                    BlackBoxMediaContract.COL_RELATIVE_PATH);
            row.displayNameIndexes = indexesOfColumn(columns,
                    BlackBoxMediaContract.COL_DISPLAY_NAME);
            row.bucketDisplayNameIndexes = indexesOfColumn(columns,
                    BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME);
            return row;
        } finally {
            ownerCursor.close();
        }
    }

    private static long longColumn(Cursor cursor, String name) {
        int index = cursor.getColumnIndex(name);
        return index >= 0 && !cursor.isNull(index) ? cursor.getLong(index) : 0;
    }

    @Nullable
    private static String stringColumn(Cursor cursor, String name) {
        int index = cursor.getColumnIndex(name);
        return index >= 0 ? cursor.getString(index) : null;
    }

    /**
     * Raw owner id when the selection pins exactly one synthesized
     * thumbnail _id (equality / single-entry IN, literal or
     * placeholder, any column spelling) and nothing else besides
     * kind terms; -1 otherwise.
     */
    private static long parseUniqueSynthThumbOwner(
            @Nullable String selection, @Nullable String[] selectionArgs) {
        if (selection == null) {
            return -1;
        }
        String masked = maskQuotedStrings(selection);
        Set<Long> owners = new HashSet<>();
        Pattern inPattern = inLiteralPattern("(?:_id)");
        Matcher inMatcher = inPattern.matcher(masked);
        while (inMatcher.find()) {
            if (inMatcher.group(2) != null) {
                return -1;
            }
            long shift = extractIdShift(inMatcher.group(1));
            String content = inMatcher.group(3);
            int contentStart = inMatcher.start(3);
            int elementStart = 0;
            for (int i = 0; i <= content.length(); i++) {
                if (i < content.length() && content.charAt(i) != ',') {
                    continue;
                }
                String element = content.substring(elementStart, i).trim();
                int absoluteStart = contentStart + elementStart;
                elementStart = i + 1;
                if (element.isEmpty()) {
                    continue;
                }
                Long value = synthValueOf(element, masked, absoluteStart,
                        selectionArgs, shift);
                if (value == null || !isSynthThumbId(value)) {
                    return -1;
                }
                owners.add(value - SYNTH_THUMB_ID_OFFSET);
            }
        }
        Pattern comparePattern = Pattern.compile(
                "(?is)(?:^|[^\\w.])(" + idColumnExpr("(?:_id)") + "\\s*)"
                        + "(=)(\\s*\\(?\\s*)(?:cast\\s*\\(\\s*)?(\\?|-?\\d+)"
                        + "(?:\\s+as\\s+\\w+\\s*\\))?");
        Matcher compareMatcher = comparePattern.matcher(masked);
        while (compareMatcher.find()) {
            Long value = synthValueOf(compareMatcher.group(4), masked,
                    compareMatcher.start(4), selectionArgs,
                    extractIdShift(compareMatcher.group(1)));
            if (value == null || !isSynthThumbId(value)) {
                return -1;
            }
            owners.add(value - SYNTH_THUMB_ID_OFFSET);
        }
        Pattern reversedPattern = Pattern.compile(
                "(?is)(?<![\\w.])(?:cast\\s*\\(\\s*)?(\\?|-?\\d+)"
                        + "(?:\\s+as\\s+\\w+\\s*\\))?(\\s*)(=)"
                        + "(\\s*" + idColumnExpr("(?:_id)") + ")(?![\\w])");
        Matcher reversedMatcher = reversedPattern.matcher(masked);
        while (reversedMatcher.find()) {
            Long value = synthValueOf(reversedMatcher.group(1), masked,
                    reversedMatcher.start(1), selectionArgs,
                    extractIdShift(reversedMatcher.group(4)));
            if (value == null || !isSynthThumbId(value)) {
                return -1;
            }
            owners.add(value - SYNTH_THUMB_ID_OFFSET);
        }
        if (owners.size() != 1) {
            return -1;
        }
        String residual = stripKindSelection(selection, selectionArgs).selection;
        if (residual == null) {
            return -1;
        }
        String maskedResidual = maskQuotedStrings(residual);
        maskedResidual = inPattern.matcher(maskedResidual).replaceAll(" 1=1 ");
        maskedResidual = comparePattern.matcher(maskedResidual)
                .replaceAll(" 1=1 ");
        maskedResidual = reversedPattern.matcher(maskedResidual)
                .replaceAll(" 1=1 ");
        String glue = maskedResidual
                .replaceAll("(?i)\\b(and|or)\\b", " ")
                .replace("1=1", " ")
                .replaceAll("[\\s()]", "");
        return glue.isEmpty() ? owners.iterator().next() : -1;
    }

    /** Effective guest id of a literal/placeholder element, or null. */
    @Nullable
    private static Long synthValueOf(String element, String masked,
                                     int absoluteStart,
                                     @Nullable String[] selectionArgs,
                                     long shift) {
        Matcher castElement = Pattern.compile(
                "(?is)^cast\\s*\\(\\s*(-?\\d+)\\s+as\\s+\\w+\\s*\\)$")
                .matcher(element);
        if (element.matches("-?\\d+")) {
            return parseClampedLong(element) - shift;
        }
        if (castElement.matches()) {
            return parseClampedLong(castElement.group(1)) - shift;
        }
        if ("?".equals(element) && selectionArgs != null) {
            int argIndex = countChar(masked.substring(0, absoluteStart), '?');
            if (argIndex < selectionArgs.length
                    && selectionArgs[argIndex] != null) {
                try {
                    return parseClampedLong(selectionArgs[argIndex]) - shift;
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private Cursor queryRealThumbnails(Uri uri, String[] projection, String selection,
                                       String[] selectionArgs, String sortOrder, int userId) {
        String[] columns = ensureDataColumn(thumbnailColumns(uri, projection));
        // Captured before rewriting: synthesis eligibility + kind value
        // come from the guest's own selection.
        long uniqueOwnerRaw = parseUniqueThumbnailOwner(uri, selection, selectionArgs);
        long guestKind = stripKindSelection(selection, selectionArgs).kindValue;
        long synthOwnerRaw = parseUniqueSynthThumbOwner(selection, selectionArgs);
        if (synthOwnerRaw >= 0) {
            // Re-query by a synthesized thumbnail _id: serve the
            // owner-backed row again instead of mapping the band id
            // to -1 on the real thumbnails table.
            List<Row> rows = new ArrayList<>();
            Row synthesized = synthesizeThumbnailRow(uri, columns,
                    synthOwnerRaw, guestKind);
            if (synthesized != null) {
                rows.add(synthesized);
            }
            return finishMerged(rows, columns, sortOrder, uri, userId, false);
        }
        // Literal owner ids (image_id=5) and mixed virtual/offset IN
        // lists are rewritten first; placeholder owner args below.
        OwnerSelection sanitized = sanitizeThumbnailOwnerSelection(selection, selectionArgs);
        selection = sanitized.selection;
        selectionArgs = sanitized.args;
        // Literal thumbnail _id likewise (offset -> raw, virtual -> -1).
        OwnerSelection idSanitized = rewriteLiteralIdSelection(selection, selectionArgs);
        selection = idSanitized.selection;
        selectionArgs = idSanitized.args;
        // kind never reaches the real provider (selection or projection).
        KindStrip kindStripped = stripKindSelection(selection, selectionArgs);
        selection = kindStripped.selection;
        selectionArgs = kindStripped.args;
        long[] governedShifts = ownerGovernedShifts(selection, selectionArgs);
        if (selectionArgs != null) {
            selectionArgs = selectionArgs.clone();
        }
        for (int i = 0; i < governedShifts.length; i++) {
            if (governedShifts[i] == NOT_GOVERNED || selectionArgs[i] == null) {
                continue;
            }
            long value;
            try {
                value = parseClampedLong(selectionArgs[i]);
            } catch (NumberFormatException ignored) {
                continue;
            }
            long effective = value - governedShifts[i];
            if (effective <= 0 || effective >= REAL_ID_OFFSET) {
                continue;
            }
            // Virtual owner: no virtual thumbnails exist, and the
            // real thumbnail with this numeric owner must not leak.
            // The -1 sentinel (shifted back) preserves every
            // operator's meaning, BETWEEN and IN included.
            selectionArgs[i] = String.valueOf(-1L + governedShifts[i]);
        }
        Cursor realCursor = queryRealMediaStore(uri,
                sanitizeProjection(sourceProjection(uri, columns)),
                selection, adjustOffsetArgs(selection, selectionArgs),
                sourceSortOrder(sortOrder));
        List<Row> rows = new ArrayList<>();
        if (realCursor != null) {
            try {
                rows = materialize(realCursor, columns, true, userId, uri, null);
            } finally {
                realCursor.close();
            }
        } else {
            Slog.w(TAG, "query: real thumbnails unavailable band=" + idBand(uri));
        }
        if (rows.isEmpty() && uniqueOwnerRaw > 0) {
            // 1.13 fallback: real provider has no thumbnail row for
            // this owner (common on newer Android) -- synthesize one
            // backed by a mirror copy of the owner item.
            Row synthesized = synthesizeThumbnailRow(uri, columns,
                    uniqueOwnerRaw, guestKind);
            if (synthesized != null) {
                rows.add(synthesized);
                Slog.i(DIAG_TAG, "thumbnails synthesized owner row volume="
                        + BlackBoxMediaContract.volumeOf(uri));
            }
        }
        return finishMerged(rows, columns, sortOrder, uri, userId, false);
    }

    /**
     * Keep only the safe top-level AND clauses of a selection, slicing
     * selectionArgs by each clause's placeholder count. Returns null
     * when nothing was dropped (retry would be identical) or the
     * placeholder/arg counts do not line up.
     */
    @Nullable
    private static OwnerSelection stripUnsafeClauses(
            @Nullable String selection, @Nullable String[] selectionArgs) {
        if (selection == null) {
            return null;
        }
        List<String> clauses = new ArrayList<>();
        int depth = 0;
        boolean inQuote = false;
        int start = 0;
        for (int i = 0; i < selection.length(); i++) {
            char c = selection.charAt(i);
            if (c == '\'') {
                if (inQuote && i + 1 < selection.length()
                        && selection.charAt(i + 1) == '\'') {
                    i++;
                } else {
                    inQuote = !inQuote;
                }
            } else if (!inQuote && c == '(') {
                depth++;
            } else if (!inQuote && c == ')') {
                depth--;
            } else if (!inQuote && depth == 0
                    && (c == 'a' || c == 'A')
                    && selection.regionMatches(true, i, "and", 0, 3)
                    && (i == 0 || !Character.isLetterOrDigit(selection.charAt(i - 1)))
                    && (i + 3 >= selection.length()
                            || !Character.isLetterOrDigit(selection.charAt(i + 3)))) {
                clauses.add(selection.substring(start, i).trim());
                start = i + 3;
                i += 2;
            }
        }
        clauses.add(selection.substring(start).trim());
        List<String> kept = new ArrayList<>();
        List<String> keptArgs = new ArrayList<>();
        int argIndex = 0;
        boolean dropped = false;
        for (String clause : clauses) {
            if (clause.isEmpty()) {
                continue;
            }
            int placeholders = countPlaceholders(clause);
            if (selectionArgs == null
                    ? placeholders != 0
                    : argIndex + placeholders > selectionArgs.length) {
                return null;
            }
            if (BlackBoxMediaContract.isSafeSelection(clause)) {
                kept.add(clause);
                for (int i = 0; i < placeholders; i++) {
                    keptArgs.add(selectionArgs[argIndex + i]);
                }
            } else {
                dropped = true;
            }
            argIndex += placeholders;
        }
        if (!dropped) {
            return null;
        }
        String joined = kept.isEmpty() ? null : String.join(" AND ", kept);
        return new OwnerSelection(joined,
                keptArgs.toArray(new String[0]));
    }

    private Cursor queryMergedCollection(Uri uri, String[] projection, String selection,
                                         String[] selectionArgs, String sortOrder,
                                         int userId, boolean includeVirtual) {
        String[] columns = ensurePickerColumns(ensureDataColumn(columnsOf(projection)));
        String[] augmented = augmentedProjection(columns, uri);
        // Sources get LIMIT (limit + offset) with no OFFSET; the real
        // LIMIT/OFFSET is applied once on the merged rows in finishMerged.
        // Passing the guest's pagination to each source as well made
        // page 2+ skip rows twice (once per source, once after merging).
        String sourceSort = sourceSortOrder(sortOrder, true);
        OwnerSelection realSel = rewriteLiteralIdSelection(selection, selectionArgs);
        Cursor realCursor = queryRealMediaStore(uri, sanitizeProjection(augmented),
                realSel.selection,
                adjustOffsetArgs(realSel.selection, realSel.args), sourceSort);
        if (realCursor == null && selection != null) {
            // 1.26: a selection naming one non-whitelisted column
            // (e.g. _data LIKE, parent=?) used to null the whole real
            // query, so the guest grid fell back to the empty virtual
            // library while the album list (different query) showed
            // real thumbnails -- Facebook Lite Photo on device 21/12.
            // Retry keeping only the safe top-level AND clauses; the
            // dropped clause can only widen the set the guest could
            // already enumerate unfiltered, never leak paths (the
            // _data values served are mirror paths).
            OwnerSelection stripped = stripUnsafeClauses(
                    realSel.selection, realSel.args);
            if (stripped != null) {
                Slog.w(TAG, "query: retrying real collection with safe "
                        + "clauses only band=" + idBand(uri));
                if (top.niunaijun.blackbox.fake.PickerIntentRouter.isDiagGuest()) {
                    top.niunaijun.blackbox.fake.PickerIntentRouter.diag(
                            "Ảnh lọc bị chặn, thử lại lọc an toàn: "
                                    + stripped.selection);
                }
                realCursor = queryRealMediaStore(uri,
                        sanitizeProjection(augmented), stripped.selection,
                        adjustOffsetArgs(stripped.selection, stripped.args),
                        sourceSort);
            }
        }
        if (realCursor == null && selection != null) {
            // 1.28: stripUnsafeClauses can also fail outright
            // (placeholder/arg mismatch, unsafe clause spanning a
            // top-level OR, unknown column the real provider
            // rejects). Falling back to the empty virtual library
            // is what leaves the guest grid white while albums
            // show real covers. The guest already holds (fake)
            // media permission and could enumerate this collection
            // unfiltered, and _data served is only ever a mirror
            // path, so retry with just the media-type filter for
            // Files (none for Images/Video) before giving up.
            String fallbackSelection = BlackBoxMediaContract.isFilesUri(uri)
                    ? "media_type IN (1, 3)" : null;
            Slog.w(TAG, "query: retrying real collection unfiltered "
                    + "after selection rejection band=" + idBand(uri));
            if (top.niunaijun.blackbox.fake.PickerIntentRouter.isDiagGuest()) {
                top.niunaijun.blackbox.fake.PickerIntentRouter.diag(
                        "Ảnh lọc bị chặn hết, thử lại không lọc");
            }
            realCursor = queryRealMediaStore(uri,
                    sanitizeProjection(augmented), fallbackSelection,
                    null, sourceSort);
        }
        if (realCursor == null) {
            // Host lacks media permission or the real provider rejected the
            // query: keep the pre-1.11 virtual-only behavior rather than
            // failing the guest's query outright.
            Slog.w(TAG, "query: real collection unavailable band=" + idBand(uri)
                    + ", serving virtual library only");
            return BlackBoxMediaStore.query(userId, uri, columns, selection,
                    selectionArgs, sortOrder);
        }
        List<Row> rows;
        try {
            if (!includeVirtual && realCursor.getCount() == 0) {
                return BlackBoxMediaStore.query(userId, uri, columns, selection,
                        selectionArgs, sortOrder);
            }
            rows = materialize(realCursor, columns, true, userId, uri, null);
        } finally {
            realCursor.close();
        }
        if (includeVirtual) {
            Cursor virtualCursor = BlackBoxMediaStore.query(userId, uri, augmented,
                    selection, selectionArgs, sourceSort);
            try {
                rows.addAll(materialize(virtualCursor, columns, false, userId, uri, null));
            } finally {
                if (virtualCursor != null) {
                    virtualCursor.close();
                }
            }
        }
        return finishMerged(rows, columns, sortOrder, uri, userId, false);
    }

    /**
     * Album/bucket rows: real rows come grouped from the real provider when
     * it accepts the grouping, otherwise real items are aggregated here;
     * virtual items are always aggregated here. Both sides merge by
     * bucket_id (counts summed when a bucket exists on both sides).
     */
    private Cursor mergeBucketRows(@Nullable Cursor realCursor, int userId, Uri uri,
                                   @Nullable String[] projection, @Nullable String sortOrder,
                                   @Nullable String selection, @Nullable String[] selectionArgs) {
        String[] columns = ensureDataColumn(columnsOf(projection));
        List<Row> rows = new ArrayList<>();
        if (realCursor != null) {
            try {
                int countIndex = firstCountIndex(columns);
                if (countIndex >= 0
                        && findColumnIndex(realCursor, columns[countIndex]) < 0) {
                    // The degraded-projection retry in queryRealMediaStore
                    // dropped the aggregate: these are item rows, not bucket
                    // rows. Aggregate them instead of showing one album per
                    // photo with a null count.
                    rows.addAll(aggregateBucketCursor(realCursor, columns, true));
                } else {
                    rows.addAll(materialize(realCursor, columns, true, userId, uri, "bucket"));
                }
            } finally {
                realCursor.close();
            }
        } else {
            // Newer MediaProviders reject the old "1) GROUP BY (...)" hack
            // and aggregate projections: fetch real items (grouping clause
            // stripped) and aggregate them ourselves instead of showing
            // no albums at all.
            Slog.w(TAG, "bucket query: grouped real query unavailable band=" + idBand(uri)
                    + ", aggregating real items locally");
            String stripped = stripGroupBy(selection);
            // No unfiltered retry here either: if the stripped selection
            // is rejected, empty real albums beat albums built from the
            // wrong (unfiltered) set.
            OwnerSelection realSel = rewriteLiteralIdSelection(stripped, selectionArgs);
            Cursor items = queryRealMediaStore(uri, bucketItemProjection(),
                    realSel.selection,
                    trimArgsToPlaceholders(realSel.selection,
                            adjustOffsetArgs(realSel.selection, realSel.args)), null);
            rows.addAll(aggregateBucketCursor(items, columns, true));
        }
        Cursor virtualItems = BlackBoxMediaStore.query(userId, uri, bucketItemProjection(),
                null, null, BlackBoxMediaContract.COL_DATE_MODIFIED + " DESC");
        rows.addAll(aggregateBucketCursor(virtualItems, columns, false));

        int bucketIndex = indexOfColumn(columns, BlackBoxMediaContract.COL_BUCKET_ID);
        if (bucketIndex >= 0) {
            Map<String, Row> byBucket = new LinkedHashMap<>();
            for (Row row : rows) {
                Object bucket = row.values[bucketIndex];
                String key = bucket == null ? "" : String.valueOf(bucket);
                Row existing = byBucket.get(key);
                if (existing == null) {
                    byBucket.put(key, row);
                } else {
                    for (int i = 0; i < columns.length; i++) {
                        if (isCountColumn(columns[i])
                                && existing.values[i] instanceof Number
                                && row.values[i] instanceof Number) {
                            existing.values[i] = ((Number) existing.values[i]).longValue()
                                    + ((Number) row.values[i]).longValue();
                        }
                    }
                    existing.sortKey = Math.max(existing.sortKey, row.sortKey);
                    existing.dateModified = Math.max(existing.dateModified, row.dateModified);
                    existing.dateAdded = Math.max(existing.dateAdded, row.dateAdded);
                    existing.dateTaken = Math.max(existing.dateTaken, row.dateTaken);
                }
            }
            rows = new ArrayList<>(byBucket.values());
        }
        return finishMerged(rows, columns, sortOrder, uri, userId, false);
    }

    private static String[] bucketItemProjection() {
        // Cover fields (_size/mime/display_name/_data) let the album
        // row mirror its cover like a normal real row; _data is only
        // ever surfaced for virtual covers, never for real ones.
        return new String[]{
                BlackBoxMediaContract.COL_ID,
                BlackBoxMediaContract.COL_BUCKET_ID,
                BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME,
                BlackBoxMediaContract.COL_DATE_MODIFIED,
                BlackBoxMediaContract.COL_MEDIA_TYPE,
                BlackBoxMediaContract.COL_SIZE,
                BlackBoxMediaContract.COL_MIME_TYPE,
                BlackBoxMediaContract.COL_DISPLAY_NAME,
                BlackBoxMediaContract.COL_DATA
        };
    }

    /** "media_type IN (1,3)) GROUP BY (bucket_id" -> "media_type IN (1,3)". */
    @Nullable
    private static String stripGroupBy(@Nullable String selection) {
        if (selection == null) {
            return null;
        }
        int groupIndex = selection.toUpperCase(Locale.ROOT).indexOf("GROUP BY");
        if (groupIndex < 0) {
            return selection;
        }
        String stripped = selection.substring(0, groupIndex).trim();
        while (stripped.endsWith(")")
                && countChar(stripped, ')') > countChar(stripped, '(')) {
            stripped = stripped.substring(0, stripped.length() - 1).trim();
        }
        return stripped.isEmpty() ? null : stripped;
    }

    private static int countChar(String text, char target) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == target) {
                count++;
            }
        }
        return count;
    }

    @Nullable
    private static String[] trimArgsToPlaceholders(@Nullable String selection,
                                                   @Nullable String[] selectionArgs) {
        if (selection == null || selectionArgs == null) {
            return selectionArgs;
        }
        int placeholders = countChar(selection, '?');
        if (selectionArgs.length <= placeholders) {
            return selectionArgs;
        }
        String[] trimmed = new String[placeholders];
        System.arraycopy(selectionArgs, 0, trimmed, 0, placeholders);
        return trimmed;
    }

    /** Aggregate item rows (bucketItemProjection shape) into bucket rows. */
    private static List<Row> aggregateBucketCursor(@Nullable Cursor cursor, String[] columns,
                                                   boolean real) {
        // Per bucket: count, newest item as cover, bucket max date.
        final class Bucket {
            long count;
            long coverRawId;
            long coverDate;
            long coverSize;
            long coverMediaType;
            long maxDate;
            String name;
            String coverName;
            String coverMime;
            String coverData;
        }
        Map<String, Bucket> buckets = new LinkedHashMap<>();
        try {
            if (cursor != null) {
                int idIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_ID);
                int bucketIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_BUCKET_ID);
                int nameIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME);
                int dateIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_DATE_MODIFIED);
                int typeIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_MEDIA_TYPE);
                int sizeIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_SIZE);
                int mimeIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_MIME_TYPE);
                int displayNameIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_DISPLAY_NAME);
                int dataIndex = cursor.getColumnIndex(BlackBoxMediaContract.COL_DATA);
                int scanned = 0;
                while (scanned < MAX_MERGED_ROWS && cursor.moveToNext()) {
                    scanned++;
                    long bucketId = bucketIndex >= 0 && !cursor.isNull(bucketIndex)
                            ? cursor.getLong(bucketIndex) : 0;
                    String key = String.valueOf(bucketId);
                    Bucket bucket = buckets.get(key);
                    if (bucket == null) {
                        bucket = new Bucket();
                        bucket.name = nameIndex >= 0 ? cursor.getString(nameIndex) : null;
                        buckets.put(key, bucket);
                    }
                    bucket.count++;
                    long date = dateIndex >= 0 && !cursor.isNull(dateIndex)
                            ? cursor.getLong(dateIndex) : 0;
                    bucket.maxDate = Math.max(bucket.maxDate, date);
                    if (bucket.coverRawId <= 0 || date > bucket.coverDate) {
                        bucket.coverRawId = idIndex >= 0 && !cursor.isNull(idIndex)
                                ? cursor.getLong(idIndex) : 0;
                        bucket.coverDate = date;
                        bucket.coverSize = sizeIndex >= 0 && !cursor.isNull(sizeIndex)
                                ? cursor.getLong(sizeIndex) : 0;
                        bucket.coverMediaType = typeIndex >= 0 && !cursor.isNull(typeIndex)
                                ? cursor.getLong(typeIndex) : 0;
                        bucket.coverName = displayNameIndex >= 0
                                ? cursor.getString(displayNameIndex) : null;
                        bucket.coverMime = mimeIndex >= 0
                                ? cursor.getString(mimeIndex) : null;
                        bucket.coverData = dataIndex >= 0
                                ? cursor.getString(dataIndex) : null;
                    }
                }
            }
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        List<Row> rows = new ArrayList<>();
        for (Map.Entry<String, Bucket> entry : buckets.entrySet()) {
            Bucket bucket = entry.getValue();
            long coverGuestId = bucket.coverRawId;
            if (real && coverGuestId > 0 && coverGuestId < REAL_ID_OFFSET) {
                coverGuestId += REAL_ID_OFFSET;
            }
            Object[] values = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                String base = baseColumnName(columns[i]);
                if (isCountColumn(columns[i])) {
                    values[i] = bucket.count;
                } else if (BlackBoxMediaContract.COL_BUCKET_ID.equalsIgnoreCase(base)) {
                    values[i] = Long.parseLong(entry.getKey());
                } else if (BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME.equalsIgnoreCase(base)) {
                    values[i] = bucket.name;
                } else if (BlackBoxMediaContract.COL_ID.equalsIgnoreCase(base)) {
                    values[i] = coverGuestId;
                } else if (BlackBoxMediaContract.COL_DATE_MODIFIED.equalsIgnoreCase(base)
                        || BlackBoxMediaContract.COL_DATE_ADDED.equalsIgnoreCase(base)) {
                    values[i] = bucket.maxDate;
                } else if (BlackBoxMediaContract.COL_DATE_TAKEN.equalsIgnoreCase(base)) {
                    values[i] = bucket.maxDate * 1000L;
                } else if (BlackBoxMediaContract.COL_MEDIA_TYPE.equalsIgnoreCase(base)) {
                    values[i] = bucket.coverMediaType;
                } else if (BlackBoxMediaContract.COL_SIZE.equalsIgnoreCase(base)) {
                    values[i] = bucket.coverSize;
                } else if (BlackBoxMediaContract.COL_MIME_TYPE.equalsIgnoreCase(base)) {
                    values[i] = bucket.coverMime;
                } else if (BlackBoxMediaContract.COL_DISPLAY_NAME.equalsIgnoreCase(base)) {
                    values[i] = bucket.coverName;
                } else if (isDataColumnExpr(columns[i])) {
                    // Real cover: null here, mirror copy fills it in
                    // finishMerged (MAX(_data) included -- never the
                    // real path). Virtual cover: its own path.
                    values[i] = real ? null : bucket.coverData;
                } else {
                    values[i] = defaultValueFor(base);
                }
            }
            Row row = new Row(values, bucket.maxDate);
            row.idValue = coverGuestId;
            row.dateModified = bucket.maxDate;
            row.dateAdded = bucket.maxDate;
            row.dateTaken = bucket.maxDate * 1000L;
            row.displayName = bucket.name;
            row.real = real;
            row.realId = real ? bucket.coverRawId : 0;
            row.mirrorNamespace = "bucket";
            row.mirrorDateModified = bucket.coverDate;
            row.mirrorSize = bucket.coverSize;
            row.mimeType = bucket.coverMime;
            row.dataIndexes = indexesOfColumn(columns, BlackBoxMediaContract.COL_DATA);
            row.relativePathIndexes = indexesOfColumn(columns,
                    BlackBoxMediaContract.COL_RELATIVE_PATH);
            row.displayNameIndexes = indexesOfColumn(columns,
                    BlackBoxMediaContract.COL_DISPLAY_NAME);
            row.bucketDisplayNameIndexes = indexesOfColumn(columns,
                    BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME);
            rows.add(row);
        }
        return rows;
    }

    private static boolean isCountColumn(String column) {
        return column != null
                && column.toLowerCase(Locale.ROOT).contains("count");
    }

    private static int indexOfColumn(String[] columns, String name) {
        for (int i = 0; i < columns.length; i++) {
            if (name.equalsIgnoreCase(baseColumnName(columns[i]))) {
                return i;
            }
        }
        return -1;
    }

    private static final Pattern LIMIT_PATTERN = Pattern.compile(
            "(?i)\\blimit\\s+(\\d+)(?:\\s*,\\s*(\\d+)|\\s+offset\\s+(\\d+))?");

    private static int clampToInt(long value) {
        return (int) Math.max(0L, Math.min(Integer.MAX_VALUE, value));
    }

    /**
     * Parse a LIMIT clause out of a sort order into {limit, offset}, or
     * null when there is none. Handles "LIMIT n", "LIMIT n OFFSET m" and
     * the MySQL-style "LIMIT m, n" (offset first).
     */
    @Nullable
    private static int[] parseLimitOffset(@Nullable String sortOrder) {
        if (sortOrder == null) {
            return null;
        }
        Matcher matcher = LIMIT_PATTERN.matcher(sortOrder);
        if (!matcher.find()) {
            return null;
        }
        // Clamp instead of overflowing: LIMIT 99999999999999 means
        // "everything", OFFSET likewise means "past the end" --
        // neither may wrap negative or drop the clause entirely.
        if (matcher.group(2) != null) {
            return new int[]{clampToInt(parseClampedLong(matcher.group(2))),
                    clampToInt(parseClampedLong(matcher.group(1)))};
        }
        int limit = clampToInt(parseClampedLong(matcher.group(1)));
        int offset = matcher.group(3) != null
                ? clampToInt(parseClampedLong(matcher.group(3))) : 0;
        return new int[]{limit, offset};
    }

    /**
     * Sort order to hand to a single source (real or virtual) of a merged
     * query: same ordering, but pagination rewritten to
     * "LIMIT (limit + offset)" with no OFFSET. Each source must be able
     * to contribute any of the first (limit + offset) merged rows; the
     * guest's exact page is then cut once in finishMerged. Passing the
     * guest's LIMIT/OFFSET through unchanged applied it twice and made
     * page 2+ jump over photos.
     */
    @Nullable
    private static String sourceSortOrder(@Nullable String sortOrder) {
        return sourceSortOrder(sortOrder, false);
    }

    /**
     * As above; with addTieBreak (plain collection queries, not bucket
     * aggregates) an "_id" tie-break in the same direction is appended so
     * each source returns a deterministic first (limit + offset) set and
     * merged pages neither repeat nor skip rows tied on the sort column.
     */
    @Nullable
    private static String sourceSortOrder(@Nullable String sortOrder, boolean addTieBreak) {
        int[] limitOffset = parseLimitOffset(sortOrder);
        String base;
        if (sortOrder == null || sortOrder.trim().isEmpty()) {
            base = "";
        } else if (!BlackBoxMediaContract.isSafeSortOrder(sortOrder)) {
            // Expression/subquery sort: never forward it. _id DESC
            // is valid on every MediaStore table; finishMerged
            // still applies the guest's page cut.
            base = BlackBoxMediaContract.COL_ID + " DESC";
        } else {
            base = LIMIT_PATTERN.matcher(sortOrder).replaceFirst("").trim();
        }
        if (addTieBreak) {
            if (base.isEmpty() && limitOffset != null) {
                base = BlackBoxMediaContract.COL_DATE_MODIFIED + " DESC, "
                        + BlackBoxMediaContract.COL_ID + " DESC";
            } else if (!base.isEmpty() && !base.contains("(")
                    && !base.toLowerCase(Locale.ROOT).matches("(?s).*\\b_id\\b.*")) {
                String[] term = parseSortTerm(sortOrder);
                boolean ascending = term != null && "asc".equals(term[1]);
                base = base + ", " + BlackBoxMediaContract.COL_ID
                        + (ascending ? " ASC" : " DESC");
            }
        }
        if (limitOffset == null) {
            return base.isEmpty() ? sortOrder : base;
        }
        long sourceLimit = Math.min(MAX_MERGED_ROWS,
                (long) limitOffset[0] + limitOffset[1]);
        return (base.isEmpty() ? "" : base + " ") + "LIMIT " + sourceLimit;
    }

    /**
     * First sort term as {column, "asc"/"desc"/null}, or null when the
     * sort order names no plain column. LIMIT clause is ignored.
     */
    @Nullable
    private static String[] parseSortTerm(@Nullable String sortOrder) {
        if (sortOrder == null) {
            return null;
        }
        String base = LIMIT_PATTERN.matcher(sortOrder).replaceFirst("").trim();
        if (base.isEmpty()) {
            return null;
        }
        String first = base.split(",")[0].trim().toLowerCase(Locale.ROOT);
        Matcher matcher = Pattern.compile("^(?:\\w+\\.)?(\\w+)(?:\\s+(asc|desc))?$")
                .matcher(first);
        if (!matcher.matches()) {
            return null;
        }
        return new String[]{matcher.group(1), matcher.group(2)};
    }

    /** Numeric sort key of a row for a plain column, or null if unknown. */
    @Nullable
    private static Long numericSortKey(Row row, String column) {
        switch (column) {
            case BlackBoxMediaContract.COL_DATE_TAKEN:
                // Rows with no datetaken sort by their modified time.
                return row.dateTaken > 0 ? row.dateTaken : row.sortKey * 1000L;
            case BlackBoxMediaContract.COL_DATE_MODIFIED:
                return row.dateModified > 0 ? row.dateModified : row.sortKey;
            case BlackBoxMediaContract.COL_DATE_ADDED:
                return row.dateAdded > 0 ? row.dateAdded : row.sortKey;
            case BlackBoxMediaContract.COL_ID:
                return row.idValue;
            case BlackBoxMediaContract.COL_SIZE:
                return row.sizeValue;
            default:
                return null;
        }
    }

    /**
     * Sort merged rows, apply any LIMIT/OFFSET, mirror-copy the real
     * rows on the returned page (only those -- never the whole merged
     * set), and wrap in a cursor. {@code forceMirror} (item queries)
     * bypasses the per-query row cap and the collection video-size cap.
     */
    private Cursor finishMerged(List<Row> rows, String[] columns,
                                @Nullable String sortOrder, Uri uri,
                                int userId, boolean forceMirror) {
        final String sort = sortOrder == null ? "" : sortOrder.toLowerCase(Locale.ROOT);
        final int countIndex = sort.contains("count") ? firstCountIndex(columns) : -1;
        final String[] term = countIndex >= 0 ? null : parseSortTerm(sortOrder);
        final String sortColumn = term != null ? term[0] : null;
        final boolean stringSort = BlackBoxMediaContract.COL_DISPLAY_NAME.equals(sortColumn)
                || BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME.equals(sortColumn);
        // No sort term: newest first (previous behavior). A named column
        // with no direction follows SQL semantics (ASC), matching sources.
        final boolean ascending = term != null
                ? !"desc".equals(term[1])
                : sort.contains("asc") && !sort.contains("desc");
        Collections.sort(rows, new Comparator<Row>() {
            @Override
            public int compare(Row left, Row right) {
                int result;
                if (countIndex >= 0) {
                    result = Long.compare(numericValue(left.values[countIndex]),
                            numericValue(right.values[countIndex]));
                } else if (stringSort) {
                    String leftName = left.displayName == null ? "" : left.displayName;
                    String rightName = right.displayName == null ? "" : right.displayName;
                    result = leftName.compareToIgnoreCase(rightName);
                } else {
                    Long leftKey = sortColumn != null
                            ? numericSortKey(left, sortColumn) : null;
                    Long rightKey = sortColumn != null
                            ? numericSortKey(right, sortColumn) : null;
                    result = Long.compare(leftKey != null ? leftKey : left.sortKey,
                            rightKey != null ? rightKey : right.sortKey);
                }
                if (result == 0) {
                    // Deterministic tie-break so pages are stable.
                    result = Long.compare(left.idValue, right.idValue);
                }
                return ascending ? result : -result;
            }
        });
        int offset = 0;
        int limit = -1;
        int[] limitOffset = parseLimitOffset(sort);
        if (limitOffset != null) {
            limit = limitOffset[0];
            offset = limitOffset[1];
        }
        int start = Math.min(offset, rows.size());
        // Long arithmetic: offset + limit can overflow int when both
        // were clamped from huge guest literals.
        int end = limit >= 0
                ? (int) Math.min(rows.size(), (long) offset + limit)
                : rows.size();
        if (limit < 0 && !forceMirror && isCollectionUri(uri)
                && end - start > 600) {
            // 1.28: a no-LIMIT grid query over the whole library
            // was materialized into one MatrixCursor; past the
            // Binder cursor window (~2MB) the guest gets a failed/
            // empty cursor and shows a white grid, while LIMIT 1
            // cover and few-row album queries work. The real
            // MediaStore cursor is windowed lazily; ours is not.
            // 600 newest rows (already sorted) beat an empty grid;
            // guests that page with LIMIT/OFFSET are unaffected.
            end = start + 600;
        }
        if (end < start) {
            end = start;
        }
        DiagStats stats = materializeMirrorCopies(
                rows.subList(start, end), uri, userId, forceMirror);
        stats.mergedRows = end - start;
        for (int i = start; i < end; i++) {
            if (rows.get(i).real) {
                stats.realRows++;
            } else {
                stats.virtualRows++;
            }
        }
        if (end > start) {
            Row first = rows.get(start);
            Object data = first.dataIndexes.length > 0
                    ? first.values[first.dataIndexes[0]] : null;
            if (data == null) {
                stats.firstDataKind = "null";
            } else if (String.valueOf(data).contains("BlackBoxMirror")) {
                stats.firstDataKind = "mirror";
            } else if (!first.real) {
                stats.firstDataKind = "virtual";
            } else {
                stats.firstDataKind = "other";
            }
            stats.firstDataExists = data != null
                    && new File(String.valueOf(data)).exists();
        }
        // 1.31: no null bucket_display_name ever reaches the guest
        // (real Downloads rows and virtual rows can carry null);
        // album grouping by name must not see a null key.
        for (int i = start; i < end; i++) {
            Row row = rows.get(i);
            for (int index : row.bucketDisplayNameIndexes) {
                if (row.values[index] == null
                        || String.valueOf(row.values[index]).isEmpty()) {
                    row.values[index] = "Gallery";
                }
            }
        }
        DIAG_STATS.set(stats);
        MatrixCursor cursor = new MatrixCursor(outputColumnNames(columns));
        for (int i = start; i < end; i++) {
            cursor.addRow(rows.get(i).values);
        }
        ContentResolver resolver = hostResolver();
        if (resolver != null) {
            // Wake guest observers when the real library changes.
            cursor.setNotificationUri(resolver, BlackBoxMediaContract.toPublicUri(uri));
        }
        return cursor;
    }

    // ------------------------------------------------------------------
    // Mirror copies (see constants at top of class)
    // ------------------------------------------------------------------

    /**
     * Fill every _data column of real rows on the returned page with
     * mirror-copy paths. Rows beyond the caps, or whose copy fails,
     * keep _data=null (content-URI opens still work); a copy failure
     * never fails the query. No _data column requested -> no copying.
     * {@code force} (item queries) bypasses the collection caps.
     */
    private DiagStats materializeMirrorCopies(List<Row> pageRows, Uri guestUri,
                                         int userId, boolean force) {
        DiagStats stats = new DiagStats();
        List<Row> eligible = new ArrayList<>();
        for (Row row : pageRows) {
            if (!row.real || row.realId <= 0) {
                continue;
            }
            if (row.dataIndexes.length == 0) {
                stats.miss("no-data-column");
                continue;
            }
            boolean alreadyFilled = false;
            for (int index : row.dataIndexes) {
                if (row.values[index] != null) {
                    alreadyFilled = true;
                    break;
                }
            }
            if (!alreadyFilled) {
                eligible.add(row);
            }
        }
        stats.eligible = eligible.size();
        if (eligible.isEmpty()) {
            nullNonMirroredRealNames(pageRows);
            return stats;
        }
        // 1.28 copy priority: page order, images before videos.
        // Newest-first (1.13) starved the first screenful whenever
        // the guest sorted oldest/name-first, and a few large
        // videos at the top exhausted the byte budget before any
        // photo got a mirror path -- rows with _data=null are
        // discarded by Facebook Lite's grid. Page order handed to
        // the guest is unchanged; only copy order moves.
        final Map<Row, Integer> pageOrder = new java.util.IdentityHashMap<>();
        for (int i = 0; i < eligible.size(); i++) {
            pageOrder.put(eligible.get(i), i);
        }
        Collections.sort(eligible, new Comparator<Row>() {
            @Override
            public int compare(Row left, Row right) {
                boolean leftVideo = left.mimeType != null
                        && left.mimeType.startsWith("video/");
                boolean rightVideo = right.mimeType != null
                        && right.mimeType.startsWith("video/");
                if (leftVideo != rightVideo) {
                    return leftVideo ? 1 : -1;
                }
                return Integer.compare(pageOrder.get(left), pageOrder.get(right));
            }
        });
        // One lock for the whole page: materialize + evict must not
        // interleave with another query handing out (or evicting)
        // copies from the same cache.
        synchronized (MIRROR_LOCK) {
            Set<String> protect = new HashSet<>();
            File dir = mirrorDir(userId);
            for (Row row : eligible) {
                protect.add(new File(dir, mirrorFileName(row)).getAbsolutePath());
            }
            // Evict before copying when over the ceiling (a full
            // cache is itself a copy-failure cause), and on every
            // page -- including all-cache-hit pages, which previously
            // never triggered eviction at all.
            evictMirrorCacheLocked(userId, protect, false);
            // 1.13: one directory listing per page for stale-sibling
            // cleanup (was a full listFiles+canonical scan per miss).
            File[] siblingSnapshot = dir.listFiles();
            int materialized = 0;
            long copiedBytes = 0;
            for (Row row : eligible) {
                // The 300-row cap counts new copies only: a cache
                // hit costs no copy and must not starve later rows
                // on the page of their mirror path.
                boolean allowNewCopy = force
                        || materialized < MAX_MIRROR_ROWS_PER_QUERY;
                long maxCopyBytes = force ? Long.MAX_VALUE
                        : Math.min(MAX_MIRROR_ITEM_BYTES_COLLECTION,
                                MAX_MIRROR_COPY_BYTES_PER_QUERY - copiedBytes);
                MirrorResult result = ensureMirrorCopyLocked(row, guestUri, userId,
                        force, maxCopyBytes, siblingSnapshot, allowNewCopy);
                if (result.path != null) {
                    for (int index : row.dataIndexes) {
                        row.values[index] = result.path;
                    }
                    // 1.13: guests that rebuild the path themselves
                    // (relative_path + _display_name) must land on the
                    // mirror copy, not the real location.
                    String mirrorName = new File(result.path).getName();
                    for (int index : row.relativePathIndexes) {
                        row.values[index] = MIRROR_RELATIVE_DIR + "/";
                    }
                    for (int index : row.displayNameIndexes) {
                        row.values[index] = mirrorName;
                    }
                    protect.add(result.path);
                    copiedBytes += result.copiedBytes;
                    if (result.cacheHit) {
                        stats.cacheHit++;
                    } else {
                        materialized++;
                        stats.copied++;
                    }
                } else {
                    stats.miss(result.reason != null ? result.reason : "unknown");
                }
            }
            if (copiedBytes > 0) {
                evictMirrorCacheLocked(userId, protect, true);
            }
        }
        nullNonMirroredRealNames(pageRows);
        return stats;
    }

    /**
     * Real rows that did not get a mirror copy must not hand out
     * the real relative_path / _display_name / bucket_display_name:
     * together they reconstruct the real location the mirror exists
     * to hide. Mirrored rows keep the rewritten mirror values (and
     * the bucket name, which album lists need).
     */
    private static void nullNonMirroredRealNames(List<Row> pageRows) {
        for (Row row : pageRows) {
            if (!row.real) {
                continue;
            }
            boolean mirrored = row.dataIndexes.length > 0;
            for (int index : row.dataIndexes) {
                if (row.values[index] == null) {
                    mirrored = false;
                    break;
                }
            }
            if (mirrored) {
                continue;
            }
            for (int index : row.relativePathIndexes) {
                row.values[index] = null;
            }
            for (int index : row.displayNameIndexes) {
                row.values[index] = null;
            }
            // 1.31: bucket_display_name is NOT nulled. 1.30 diag:
            // FB Lite's item query (bucket_display_name,_id,
            // media_type) returned 27 rows, 25 mirror-cache, 1
            // virtual, 1 miss (video too big) -- and the grid was
            // white. That one miss row had its bucket name nulled
            // here; FB groups items into albums by that name, so a
            // single null bucket can poison/drop the whole list.
            // Album name alone cannot reconstruct the real path
            // (relative_path/_display_name above stay nulled).
        }
    }

    /** Newest-first copy priority key, milliseconds. */
    private static long copyPriorityKey(Row row) {
        if (row.dateTaken > 0) {
            return row.dateTaken;
        }
        if (row.dateAdded > 0) {
            return row.dateAdded * 1000L;
        }
        return row.dateModified * 1000L;
    }

    private static final class MirrorResult {
        final String path;
        final long copiedBytes;
        final boolean cacheHit;
        /** Miss reason for diag; null on success. */
        final String reason;

        MirrorResult(String path, long copiedBytes) {
            this(path, copiedBytes, false, null);
        }

        MirrorResult(String path, long copiedBytes, boolean cacheHit, String reason) {
            this.path = path;
            this.copiedBytes = copiedBytes;
            this.cacheHit = cacheHit;
            this.reason = reason;
        }

        static MirrorResult miss(String reason) {
            return new MirrorResult(null, 0, false, reason);
        }

        static MirrorResult hit(String path) {
            return new MirrorResult(path, 0, true, null);
        }
    }

    private static final MirrorResult MIRROR_MISS = MirrorResult.miss("unknown");

    private static File mirrorDir(int userId) {
        // Inside the user's virtual external tree: the path contains
        // "/blackbox/", so guest filesystem hooks pass it through, and
        // it is outside the scanned DCIM/Movies BlackBoxGallery roots,
        // so copies never re-enter the virtual library as duplicates.
        return new File(BEnvironment.getExternalUserDir(userId), MIRROR_RELATIVE_DIR);
    }

    @Nullable
    private static String canonicalPath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException e) {
            return null;
        }
    }

    /** True for a symlink (or an existing file we cannot lstat). */
    private static boolean isSymlink(File file) {
        if (!file.exists()) {
            return false;
        }
        try {
            return OsConstants.S_ISLNK(Os.lstat(file.getAbsolutePath()).st_mode);
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Canonical mirror root this user is allowed: the canonical user
     * dir plus Pictures/BlackBoxMirror. Anything resolving elsewhere
     * (a guest-planted symlink at Pictures/ or BlackBoxMirror/) is
     * refused, so copies/deletes can never escape the virtual tree.
     */
    @Nullable
    private static String expectedMirrorRoot(int userId) {
        String userRoot = canonicalPath(BEnvironment.getExternalUserDir(userId));
        if (userRoot == null) {
            return null;
        }
        return userRoot + File.separator + "Pictures"
                + File.separator + "BlackBoxMirror";
    }

    /**
     * The mirror dir, only when it is a real directory whose
     * canonical path is exactly this user's mirror root. Creates it
     * when {@code create} and no component is a symlink.
     */
    @Nullable
    private static File validatedMirrorDir(int userId, boolean create, boolean logRefusal) {
        String expected = expectedMirrorRoot(userId);
        if (expected == null) {
            return null;
        }
        File dir = mirrorDir(userId);
        File pictures = dir.getParentFile();
        if (!create && !dir.exists()) {
            return null;
        }
        if (create && !dir.exists()) {
            if (pictures != null && pictures.exists() && isSymlink(pictures)) {
                if (logRefusal) {
                    Slog.w(TAG, "mirror: refusing symlinked pictures dir");
                }
                return null;
            }
            if (!dir.mkdirs() && !dir.isDirectory()) {
                if (logRefusal) {
                    Slog.w(TAG, "mirror: cannot create mirror dir");
                }
                return null;
            }
        }
        if (!dir.isDirectory() || isSymlink(dir)
                || (pictures != null && pictures.exists() && isSymlink(pictures))) {
            if (logRefusal) {
                Slog.w(TAG, "mirror: refusing non-directory/symlinked mirror dir");
            }
            return null;
        }
        if (!expected.equals(canonicalPath(dir))) {
            if (logRefusal) {
                Slog.w(TAG, "mirror: canonical dir escapes user root");
            }
            return null;
        }
        return dir;
    }

    /**
     * True only when {@code file} is a direct, non-symlink child of
     * this user's canonical mirror root. Checked before cache-hit
     * reuse, sibling deletion and eviction alike.
     */
    private static boolean isSafeMirrorChild(File file, int userId) {
        String expected = expectedMirrorRoot(userId);
        if (expected == null || isSymlink(file)) {
            return false;
        }
        String canonical = canonicalPath(file);
        return canonical != null
                && canonical.equals(expected + File.separator + file.getName());
    }

    private static String mirrorNamespace(Row row) {
        return row.mirrorNamespace != null ? row.mirrorNamespace : "file";
    }

    private static boolean isThumbnailNamespace(Row row) {
        return mirrorNamespace(row).startsWith("thumb-");
    }

    /** Sibling-deletion/cache-key prefix: namespace + id (+ owner). */
    private static String mirrorKeyPrefix(Row row) {
        String prefix = mirrorNamespace(row) + "_" + row.realId + "_";
        if (isThumbnailNamespace(row)) {
            prefix += row.ownerId + "_";
        }
        return prefix;
    }

    private static String mirrorCacheKey(Row row) {
        return mirrorKeyPrefix(row) + row.mirrorDateModified + "_" + row.mirrorSize;
    }

    private static final Pattern MIRROR_FILE_NAME = Pattern.compile(
            "^(?:img|vid|file|downloads|thumb-img|thumb-vid|bucket)_\\d+_.*");

    /** True for a file name this class itself creates in the cache. */
    private static boolean isMirrorFileName(String name) {
        return name != null && MIRROR_FILE_NAME.matcher(name).matches();
    }

    /**
     * Cache file name encodes the validation key (namespace + realId
     * + thumbnail owner + date_modified + _size), so the same raw id
     * in different MediaStore tables never collides and a changed
     * real file maps to a new name; mtime stays free for LRU touches.
     */
    private static String mirrorFileName(Row row) {
        String name = row.displayName;
        if (name == null || name.trim().isEmpty()) {
            name = isThumbnailNamespace(row) ? "thumbnail.jpg" : "media";
        }
        String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
        while (safe.startsWith(".")) {
            safe = safe.substring(1);
        }
        if (safe.isEmpty()) {
            safe = "media";
        }
        if (safe.lastIndexOf('.') <= 0 && row.mimeType != null) {
            // Album covers carry the bucket name, not a file name:
            // path-based loaders need a real extension.
            String ext = android.webkit.MimeTypeMap.getSingleton()
                    .getExtensionFromMimeType(row.mimeType);
            if (ext != null && !ext.isEmpty()) {
                safe = safe + "." + ext;
            }
        }
        if (safe.length() > 100) {
            int dot = safe.lastIndexOf('.');
            String ext = dot > 0 ? safe.substring(dot) : "";
            safe = safe.substring(0, Math.max(1, 100 - ext.length())) + ext;
        }
        return mirrorKeyPrefix(row) + row.mirrorDateModified + "_"
                + row.mirrorSize + "_" + safe;
    }

    private static void recordMirrorFailure(String key) {
        long now = System.currentTimeMillis();
        MIRROR_FAILURES.put(key, now);
        if (MIRROR_FAILURES.size() > 512) {
            java.util.Iterator<Map.Entry<String, Long>> iterator =
                    MIRROR_FAILURES.entrySet().iterator();
            while (iterator.hasNext()) {
                if (now - iterator.next().getValue() > MIRROR_FAIL_RETRY_MS) {
                    iterator.remove();
                }
            }
        }
    }

    /** Public owner-item URI for a thumbnails guest URI + raw owner id. */
    private static Uri ownerItemUri(Uri thumbnailsUri, long ownerRaw) {
        String volume = BlackBoxMediaContract.volumeOf(thumbnailsUri);
        if (volume == null) {
            volume = BlackBoxMediaContract.EXTERNAL_VOLUME;
        }
        boolean video = thumbnailsUri.getPathSegments().size() >= 2
                && "video".equals(thumbnailsUri.getPathSegments().get(1));
        return new Uri.Builder()
                .scheme("content")
                .authority(BlackBoxMediaContract.PUBLIC_AUTHORITY)
                .appendPath(volume)
                .appendPath(video ? "video" : "images")
                .appendPath("media")
                .appendPath(String.valueOf(ownerRaw))
                .build();
    }

    /**
     * Return the mirror-copy path for one real row, copying on demand.
     * Caller holds MIRROR_LOCK. Full file, no downscale, no fsync
     * (a lost copy is just re-copied; rename keeps it atomic).
     * Collection caps arrive as {@code maxCopyBytes}; cache hits are
     * exempt. Any failure returns MIRROR_MISS (_data stays null).
     */
    private MirrorResult ensureMirrorCopyLocked(Row row, Uri guestUri, int userId,
                                                boolean force, long maxCopyBytes,
                                                File[] siblingSnapshot,
                                                boolean allowNewCopy) {
        String key = mirrorCacheKey(row);
        ContentResolver resolver = hostResolver();
        if (resolver == null) {
            recordMirrorFailure(key);
            return MirrorResult.miss("no-resolver");
        }
        String fileName = mirrorFileName(row);
        File target = new File(mirrorDir(userId), fileName);
        boolean safeTarget = isSafeMirrorChild(target, userId);
        if (safeTarget && target.isFile() && target.length() > 0
                && (row.mirrorSize <= 0 || target.length() == row.mirrorSize
                        // Thumbnail rows may hold a full-size owner copy
                        // (fallback), larger than the thumbnail _size.
                        || isThumbnailNamespace(row))) {
            // Cache hit: touch once the copy is older than half
            // the eviction grace window, so a copy handed out now
            // is always well inside grace and cannot be evicted
            // while the guest is still displaying it. (Touching
            // only after 1h left copies aged 30-60min unprotected.)
            if (System.currentTimeMillis() - target.lastModified()
                    > MIRROR_EVICT_GRACE_MS / 2) {
                target.setLastModified(System.currentTimeMillis());
            }
            MIRROR_FAILURES.remove(key);
            return MirrorResult.hit(target.getAbsolutePath());
        }
        if (!allowNewCopy) {
            return MirrorResult.miss("row-cap");
        }
        if (!force && (maxCopyBytes <= 0
                || (row.mirrorSize > 0 && row.mirrorSize > maxCopyBytes))) {
            // Per-item cap or per-query byte budget (any mime type).
            // Not a failure: a later query/item query may copy it.
            return MirrorResult.miss("item-too-big-or-budget");
        }
        Long lastFailure = MIRROR_FAILURES.get(key);
        if (lastFailure != null) {
            if (System.currentTimeMillis() - lastFailure <= MIRROR_FAIL_RETRY_MS) {
                return MirrorResult.miss("fail-cooldown");
            }
            MIRROR_FAILURES.remove(key);
        }
        if (!safeTarget) {
            Slog.w(TAG, "mirror: refusing unsafe target");
            recordMirrorFailure(key);
            return MirrorResult.miss("unsafe-target");
        }
        File dir = validatedMirrorDir(userId, true, true);
        if (dir == null || !isSafeMirrorChild(target, userId)) {
            recordMirrorFailure(key);
            return MirrorResult.miss("mirror-dir-invalid");
        }
        File tmp = null;
        try {
            // Drop stale versions of the same namespaced item only,
            // never a same-id file from another table, and never one
            // handed out within the grace window.
            String prefix = mirrorKeyPrefix(row);
            long graceCutoff = System.currentTimeMillis() - MIRROR_EVICT_GRACE_MS;
            File[] siblings = siblingSnapshot;
            if (siblings != null) {
                for (File sibling : siblings) {
                    if (sibling.isFile()
                            && sibling.getName().startsWith(prefix)
                            && !sibling.getName().equals(fileName)
                            && sibling.lastModified() <= graceCutoff
                            && isSafeMirrorChild(sibling, userId)) {
                        sibling.delete();
                    }
                }
            }
            Uri realUri = row.mirrorSourceUri != null
                    ? row.mirrorSourceUri : realItemUriFor(guestUri, row.realId);
            InputStream input = null;
            boolean ownerFallback = false;
            for (Uri candidate : candidateRealItemUris(realUri)) {
                try {
                    input = resolver.openInputStream(candidate);
                } catch (Exception openError) {
                    Slog.w(TAG, "mirror: open failed ns=" + mirrorNamespace(row)
                            + ": " + openError.getClass().getSimpleName());
                }
                if (input != null) break;
            }
            if (input == null && isThumbnailNamespace(row) && row.ownerId > 0
                    && row.mirrorSourceUri == null) {
                // 1.13: thumbnail file itself unreadable/absent --
                // copy the owner item instead (full-size beats grey).
                try {
                    input = resolver.openInputStream(
                            ownerItemUri(guestUri, row.ownerId));
                    ownerFallback = input != null;
                } catch (Exception openError) {
                    Slog.w(TAG, "mirror: owner fallback open failed: " + openError.getClass().getSimpleName());
                }
            }
            if (input == null) {
                recordMirrorFailure(key);
                return MirrorResult.miss("no-stream");
            }
            tmp = new File(dir, ".tmp-" + mirrorNamespace(row) + "-" + row.realId
                    + "-" + System.nanoTime());
            if (!isSafeMirrorChild(tmp, userId)) {
                input.close();
                recordMirrorFailure(key);
                return MirrorResult.miss("unsafe-tmp");
            }
            long written = 0;
            boolean overBudget = false;
            try (InputStream in = input;
                 FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    written += read;
                    if (!force && written > maxCopyBytes) {
                        // Unknown _size cannot bypass the caps.
                        overBudget = true;
                        break;
                    }
                    out.write(buffer, 0, read);
                }
                out.flush();
            }
            if (overBudget) {
                tmp.delete();
                return MirrorResult.miss("over-budget");
            }
            if (written <= 0
                    || (!ownerFallback && row.mirrorSize > 0
                            && written != row.mirrorSize)) {
                Slog.w(TAG, "mirror: size mismatch ns=" + mirrorNamespace(row)
                        + " wrote=" + written + " expected=" + row.mirrorSize);
                tmp.delete();
                recordMirrorFailure(key);
                return MirrorResult.miss("size-mismatch");
            }
            // Re-validate right before the rename narrows the window
            // for a guest swapping dir/target for a symlink mid-copy.
            if (validatedMirrorDir(userId, false, true) == null
                    || !isSafeMirrorChild(target, userId)
                    || !isSafeMirrorChild(tmp, userId)) {
                Slog.w(TAG, "mirror: dir/target changed during copy");
                tmp.delete();
                recordMirrorFailure(key);
                return MirrorResult.miss("dir-changed");
            }
            if (!tmp.renameTo(target)) {
                // Target appeared meanwhile: reuse it only if valid.
                tmp.delete();
                if (isSafeMirrorChild(target, userId) && target.isFile()
                        && target.length() > 0
                        && (row.mirrorSize <= 0
                        || target.length() == row.mirrorSize
                        || isThumbnailNamespace(row))) {
                    target.setLastModified(System.currentTimeMillis());
                    MIRROR_FAILURES.remove(key);
                    return MirrorResult.hit(target.getAbsolutePath());
                }
                Slog.w(TAG, "mirror: rename failed");
                recordMirrorFailure(key);
                return MirrorResult.miss("rename-failed");
            }
            tmp = null;
            target.setLastModified(System.currentTimeMillis());
            MIRROR_FAILURES.remove(key);
            return new MirrorResult(target.getAbsolutePath(), written);
        } catch (Exception e) {
            Slog.w(TAG, "mirror: copy failed ns=" + mirrorNamespace(row)
                    + ": " + e.getClass().getSimpleName());
            if (tmp != null) {
                tmp.delete();
            }
            recordMirrorFailure(key);
            return MirrorResult.miss("copy-ex:" + e.getClass().getSimpleName());
        }
    }

    /**
     * LRU ceiling per user: delete oldest-touched copies until the
     * cache fits, never deleting copies handed out by the current
     * query or touched within the grace window, and never touching
     * symlinks or anything resolving outside the mirror root.
     * Caller holds MIRROR_LOCK.
     */
    private void evictMirrorCacheLocked(int userId, Set<String> protectPaths,
                                        boolean force) {
        // 1.13 throttle: full listFiles+canonical scan at most every
        // 5 minutes per user, unless new bytes were just copied.
        long nowMs = System.currentTimeMillis();
        Long lastEvict = MIRROR_LAST_EVICT_MS.get(userId);
        if (!force && lastEvict != null
                && nowMs - lastEvict < MIRROR_EVICT_THROTTLE_MS) {
            return;
        }
        MIRROR_LAST_EVICT_MS.put(userId, nowMs);
        try {
            File dir = validatedMirrorDir(userId, false, false);
            if (dir == null) {
                return;
            }
            File[] files = dir.listFiles();
            if (files == null) {
                return;
            }
            long now = System.currentTimeMillis();
            List<File> copies = new ArrayList<>();
            long total = 0;
            for (File file : files) {
                if (!file.isFile() || !isSafeMirrorChild(file, userId)) {
                    continue;
                }
                // Only our own mirror copies count toward the
                // ceiling and may be evicted. Anything else in the
                // directory (guest-planted or another feature's
                // files) is neither counted nor deleted.
                if (!isMirrorFileName(file.getName())
                        && !file.getName().startsWith(".tmp-")) {
                    continue;
                }
                long length = file.length();
                total += length;
                if (file.getName().startsWith(".tmp-")) {
                    // Orphan temp (crash mid-copy); recent ones may
                    // belong to another process still copying.
                    if (now - file.lastModified() > MIRROR_EVICT_GRACE_MS
                            && file.delete()) {
                        total -= length;
                    }
                    continue;
                }
                copies.add(file);
            }
            if (total <= MAX_MIRROR_CACHE_BYTES) {
                return;
            }
            Collections.sort(copies, new Comparator<File>() {
                @Override
                public int compare(File left, File right) {
                    return Long.compare(left.lastModified(), right.lastModified());
                }
            });
            // Hard cap: past 1.5x the ceiling the grace window
            // shrinks to 5 minutes (touch-on-hit made the soft cap
            // grow without bound) but never to zero -- a copy handed
            // out moments ago may still be on screen. Current-query
            // files are always protected.
            boolean overHardCap = total > MAX_MIRROR_CACHE_BYTES * 3 / 2;
            long graceMs = overHardCap
                    ? 5L * 60 * 1000 : MIRROR_EVICT_GRACE_MS;
            for (File file : copies) {
                if (total <= MAX_MIRROR_CACHE_BYTES) {
                    break;
                }
                if (protectPaths.contains(file.getAbsolutePath())
                        || now - file.lastModified() <= graceMs) {
                    continue;
                }
                long length = file.length();
                if (file.delete()) {
                    total -= length;
                }
            }
        } catch (Exception e) {
            Slog.w(TAG, "mirror: eviction failed: " + e.getClass().getSimpleName());
        }
    }

    private static int firstCountIndex(String[] columns) {
        for (int i = 0; i < columns.length; i++) {
            if (isCountColumn(columns[i])) {
                return i;
            }
        }
        return -1;
    }

    private static long numericValue(@Nullable Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    private void notifyMediaChange(Uri privateUri) {
        if (getContext() == null) {
            return;
        }
        getContext().getContentResolver().notifyChange(privateUri, null);
        Uri publicUri = BlackBoxMediaContract.toPublicUri(privateUri);
        getContext().getContentResolver().notifyChange(publicUri, null);
        getContext().getContentResolver().notifyChange(MediaStore.Files.getContentUri("external"), null);
        getContext().getContentResolver().notifyChange(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, null);
        getContext().getContentResolver().notifyChange(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, null);
    }
}
