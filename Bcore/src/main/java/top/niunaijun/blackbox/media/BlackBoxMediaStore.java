package top.niunaijun.blackbox.media;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.SQLException;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import android.text.TextUtils;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.utils.BzFileUtils;
import top.niunaijun.blackbox.utils.Slog;

public final class BlackBoxMediaStore {
    private static final String TAG = "BlackBoxMediaStore";
    private static final String DATABASE_NAME = "media-index.db";
    private static final int DATABASE_VERSION = 1;

    private static final Object DB_LOCK = new Object();
    private static SQLiteDatabase sDatabase;

    private BlackBoxMediaStore() {
    }

    public static File getImagesRoot(int userId) {
        return new File(BEnvironment.getExternalUserDir(userId), BlackBoxMediaContract.ROOT_IMAGES);
    }

    public static File getVideosRoot(int userId) {
        return new File(BEnvironment.getExternalUserDir(userId), BlackBoxMediaContract.ROOT_VIDEOS);
    }

    public static List<BlackBoxMediaEntry> listMediaEntries(int userId) {
        ensureFresh(userId, MediaStore.Files.FileColumns.MEDIA_TYPE_NONE);
        synchronized (DB_LOCK) {
            return queryEntriesLocked(getDatabaseLocked(),
                    BlackBoxMediaContract.COL_USER_ID + "=?",
                    new String[]{String.valueOf(userId)},
                    BlackBoxMediaContract.COL_DATE_MODIFIED + " DESC, " + BlackBoxMediaContract.COL_ID + " DESC");
        }
    }

    public static BlackBoxMediaEntry getEntry(int userId, long id) {
        ensureFresh(userId, MediaStore.Files.FileColumns.MEDIA_TYPE_NONE);
        synchronized (DB_LOCK) {
            List<BlackBoxMediaEntry> entries = queryEntriesLocked(
                    getDatabaseLocked(),
                    BlackBoxMediaContract.COL_USER_ID + "=? AND " + BlackBoxMediaContract.COL_ID + "=?",
                    new String[]{String.valueOf(userId), String.valueOf(id)},
                    null
            );
            return entries.isEmpty() ? null : entries.get(0);
        }
    }

    public static BlackBoxMediaEntry importMedia(Context context, int userId, Uri sourceUri, String mimeHint) throws IOException {
        if (sourceUri == null) {
            throw new IOException("Missing source URI");
        }
        ensureRoots(userId);
        String resolvedMime = context.getContentResolver().getType(sourceUri);
        if (TextUtils.isEmpty(resolvedMime)) {
            resolvedMime = mimeHint;
        }
        String displayName = queryDisplayName(context, sourceUri);
        if (TextUtils.isEmpty(displayName)) {
            displayName = "shared_" + System.currentTimeMillis();
        }
        if (TextUtils.isEmpty(resolvedMime)) {
            resolvedMime = guessMimeFromName(displayName);
        }
        int mediaType = BlackBoxMediaContract.mediaTypeForMime(resolvedMime);
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
            throw new IOException("Only images and videos are supported");
        }

        File targetDir = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                ? getVideosRoot(userId)
                : getImagesRoot(userId);
        if (!targetDir.exists()) {
            BzFileUtils.mkdirs(targetDir);
        }

        String safeName = buildSafeDisplayName(displayName, resolvedMime, mediaType);
        File target = uniqueFile(targetDir, safeName);
        InputStream inputStream = context.getContentResolver().openInputStream(sourceUri);
        if (inputStream == null) {
            throw new IOException("Unable to open source URI");
        }
        BzFileUtils.copyFile(inputStream, target);
        BlackBoxMediaEntry entry = upsertFile(userId, target, mediaType, resolvedMime);
        refreshStoredState(userId, entry.getMediaType());
        return entry;
    }

    public static void rescanUser(int userId) {
        ensureRoots(userId);
        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            scanRootLocked(database, userId, MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE, getImagesRoot(userId));
            scanRootLocked(database, userId, MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO, getVideosRoot(userId));
        }
    }

    public static Cursor query(int userId, Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        int mediaType = resolveMediaType(uri);
        ensureFresh(userId, mediaType);
        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            String finalSelection = buildSelection(uri, userId, mediaType, selection, selectionArgs);
            String[] finalSelectionArgs = buildSelectionArgs(selection, selectionArgs);
            String orderBy = TextUtils.isEmpty(sortOrder)
                    || !BlackBoxMediaContract.isSafeSortOrder(sortOrder)
                    ? BlackBoxMediaContract.COL_DATE_MODIFIED + " DESC, " + BlackBoxMediaContract.COL_ID + " DESC"
                    : BlackBoxMediaContract.clampSortLimit(sortOrder);
            String[] normalized = normalizeProjection(projection);
            if (normalized == null) {
                // Projection names an expression or a column the
                // virtual table does not expose (canonical_path,
                // root_path, latitude, ...). Serve a cursor shaped
                // like the request with nulls for those columns --
                // never a null projection, which would hand back
                // every stored column including internal paths.
                try {
                    List<BlackBoxMediaEntry> entries = queryEntriesLocked(
                            database, finalSelection, finalSelectionArgs, orderBy);
                    return buildCompatCursor(projection, entries);
                } catch (Throwable error) {
                    Slog.w(TAG, "Media query failed, returning empty: "
                            + error.getClass().getSimpleName());
                    return buildCompatCursor(projection, new ArrayList<BlackBoxMediaEntry>());
                }
            }
            try {
                return database.query(
                        BlackBoxMediaContract.TABLE_MEDIA,
                        normalized,
                        finalSelection,
                        finalSelectionArgs,
                        null,
                        null,
                        orderBy
                );
            } catch (Throwable firstError) {
                Slog.w(TAG, "Media query fallback for projection/selection: "
                        + firstError.getClass().getSimpleName());
                try {
                    List<BlackBoxMediaEntry> entries = queryEntriesLocked(database, finalSelection, finalSelectionArgs, null);
                    return buildCompatCursor(projection, entries);
                } catch (Throwable secondError) {
                    // No broad unfiltered fallback: an empty result beats
                    // returning rows the selection excluded.
                    Slog.w(TAG, "Media query failed, returning empty: "
                            + secondError.getClass().getSimpleName());
                    return buildCompatCursor(projection, new ArrayList<BlackBoxMediaEntry>());
                }
            }
        }
    }

    /**
     * The projection to send to SQLite, or null when it names any
     * column/expression the guest may not read directly (the caller
     * then builds a compat cursor). An empty request gets the
     * default column set, never every stored column.
     */
    private static String[] normalizeProjection(String[] projection) {
        if (projection == null || projection.length == 0) {
            return defaultProjection();
        }
        for (String column : projection) {
            if (!isStoredColumn(column)) {
                return null;
            }
        }
        return projection;
    }

    private static boolean isStoredColumn(String column) {
        if (TextUtils.isEmpty(column)) {
            return false;
        }
        return BlackBoxMediaContract.COL_ID.equals(column)
                || BlackBoxMediaContract.COL_USER_ID.equals(column)
                || BlackBoxMediaContract.COL_MEDIA_TYPE.equals(column)
                || BlackBoxMediaContract.COL_DISPLAY_NAME.equals(column)
                || BlackBoxMediaContract.COL_TITLE.equals(column)
                || BlackBoxMediaContract.COL_MIME_TYPE.equals(column)
                || BlackBoxMediaContract.COL_SIZE.equals(column)
                || BlackBoxMediaContract.COL_DATE_ADDED.equals(column)
                || BlackBoxMediaContract.COL_DATE_MODIFIED.equals(column)
                || BlackBoxMediaContract.COL_DATE_TAKEN.equals(column)
                || BlackBoxMediaContract.COL_RELATIVE_PATH.equals(column)
                || BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME.equals(column)
                || BlackBoxMediaContract.COL_BUCKET_ID.equals(column)
                || BlackBoxMediaContract.COL_WIDTH.equals(column)
                || BlackBoxMediaContract.COL_HEIGHT.equals(column)
                || BlackBoxMediaContract.COL_DURATION.equals(column)
                || BlackBoxMediaContract.COL_IS_PENDING.equals(column)
                || BlackBoxMediaContract.COL_DATA.equals(column);
        // canonical_path / root_path are internal bookkeeping and
        // are never guest-readable, even by name.
    }

    /** "COUNT(*) AS count" -> "count"; "media._id" -> "_id". */
    private static String outputColumnName(String column) {
        if (column == null) {
            return "";
        }
        int asIndex = column.toUpperCase(Locale.ROOT).indexOf(" AS ");
        if (asIndex >= 0) {
            return column.substring(asIndex + 4).trim();
        }
        if (column.contains("(")) {
            return column.trim();
        }
        int dotIndex = column.lastIndexOf('.');
        return dotIndex >= 0 ? column.substring(dotIndex + 1) : column.trim();
    }

    private static Cursor buildCompatCursor(String[] projection, List<BlackBoxMediaEntry> entries) {
        String[] columns = projection != null && projection.length > 0 ? projection : defaultProjection();
        String[] names = new String[columns.length];
        for (int i = 0; i < columns.length; i++) {
            names[i] = outputColumnName(columns[i]);
        }
        MatrixCursor cursor = new MatrixCursor(names);
        if (entries == null) {
            return cursor;
        }
        for (BlackBoxMediaEntry entry : entries) {
            Object[] row = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                row[i] = valueForColumn(entry, names[i]);
            }
            cursor.addRow(row);
        }
        return cursor;
    }

    private static String[] defaultProjection() {
        return new String[]{
                BlackBoxMediaContract.COL_ID,
                BlackBoxMediaContract.COL_MEDIA_TYPE,
                BlackBoxMediaContract.COL_DISPLAY_NAME,
                BlackBoxMediaContract.COL_MIME_TYPE,
                BlackBoxMediaContract.COL_SIZE,
                BlackBoxMediaContract.COL_DATE_MODIFIED,
                BlackBoxMediaContract.COL_DATA
        };
    }

    private static Object valueForColumn(BlackBoxMediaEntry entry, String column) {
        if (entry == null || column == null) return null;
        switch (column) {
            case BlackBoxMediaContract.COL_ID:
                return entry.getId();
            case BlackBoxMediaContract.COL_USER_ID:
                return entry.getUserId();
            case BlackBoxMediaContract.COL_MEDIA_TYPE:
                return entry.getMediaType();
            case BlackBoxMediaContract.COL_DISPLAY_NAME:
                return entry.getDisplayName();
            case BlackBoxMediaContract.COL_TITLE:
                return entry.getTitle();
            case BlackBoxMediaContract.COL_MIME_TYPE:
                return entry.getMimeType();
            case BlackBoxMediaContract.COL_SIZE:
                return entry.getSize();
            case BlackBoxMediaContract.COL_DATE_ADDED:
                return entry.getDateAdded();
            case BlackBoxMediaContract.COL_DATE_MODIFIED:
                return entry.getDateModified();
            case BlackBoxMediaContract.COL_DATE_TAKEN:
                return entry.getDateTaken();
            case BlackBoxMediaContract.COL_RELATIVE_PATH:
                return entry.getRelativePath();
            case BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME:
                return entry.getBucketDisplayName();
            case BlackBoxMediaContract.COL_BUCKET_ID:
                return entry.getBucketId();
            case BlackBoxMediaContract.COL_WIDTH:
                return entry.getWidth();
            case BlackBoxMediaContract.COL_HEIGHT:
                return entry.getHeight();
            case BlackBoxMediaContract.COL_DURATION:
                return entry.getDuration();
            case BlackBoxMediaContract.COL_IS_PENDING:
                return entry.getIsPending();
            case BlackBoxMediaContract.COL_DATA:
                return entry.getFilePath();
            case BlackBoxMediaContract.COL_CANONICAL_PATH:
            case BlackBoxMediaContract.COL_ROOT_PATH:
                // Internal paths never reach the guest.
                return null;
            case "orientation":
            case "is_favorite":
            case "is_trashed":
                return 0;
            case "volume_name":
                return BlackBoxMediaContract.EXTERNAL_VOLUME;
            case "owner_package_name":
                return "";
            default:
                return null;
        }
    }

    public static Uri insert(int userId, Uri uri, ContentValues values) throws IOException {
        int mediaType = resolveMediaType(uri);
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
            mediaType = values.getAsInteger(BlackBoxMediaContract.COL_MEDIA_TYPE) != null
                    ? values.getAsInteger(BlackBoxMediaContract.COL_MEDIA_TYPE)
                    : BlackBoxMediaContract.mediaTypeForMime(values.getAsString(BlackBoxMediaContract.COL_MIME_TYPE));
        }
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
            throw new IOException("Unsupported media type");
        }
        ensureRoots(userId);

        String displayName = values.getAsString(BlackBoxMediaContract.COL_DISPLAY_NAME);
        if (TextUtils.isEmpty(displayName)) {
            displayName = "media_" + System.currentTimeMillis();
        }
        String mimeType = values.getAsString(BlackBoxMediaContract.COL_MIME_TYPE);
        if (TextUtils.isEmpty(mimeType)) {
            mimeType = guessMimeFromName(displayName);
        }
        String safeName = buildSafeDisplayName(displayName, mimeType, mediaType);
        String relativePath = normalizeRelativePath(values.getAsString(BlackBoxMediaContract.COL_RELATIVE_PATH), mediaType);
        File targetDir = resolveTargetDir(userId, relativePath, mediaType);
        BzFileUtils.mkdirs(targetDir);
        File targetFile = uniqueFile(targetDir, safeName);
        if (!isInsideVirtualRoots(userId, targetFile.getAbsolutePath())) {
            throw new IOException("Insert target outside virtual roots");
        }
        if (!targetFile.exists() && !targetFile.createNewFile()) {
            throw new IOException("Failed to create media file");
        }

        long nowSeconds = System.currentTimeMillis() / 1000L;
        ContentValues rowValues = new ContentValues();
        rowValues.put(BlackBoxMediaContract.COL_USER_ID, userId);
        rowValues.put(BlackBoxMediaContract.COL_MEDIA_TYPE, mediaType);
        rowValues.put(BlackBoxMediaContract.COL_DISPLAY_NAME, targetFile.getName());
        rowValues.put(BlackBoxMediaContract.COL_TITLE, titleFromDisplayName(targetFile.getName()));
        rowValues.put(BlackBoxMediaContract.COL_MIME_TYPE, mimeType);
        rowValues.put(BlackBoxMediaContract.COL_SIZE, targetFile.length());
        rowValues.put(BlackBoxMediaContract.COL_DATE_ADDED, values.getAsLong(BlackBoxMediaContract.COL_DATE_ADDED) != null
                ? values.getAsLong(BlackBoxMediaContract.COL_DATE_ADDED)
                : nowSeconds);
        rowValues.put(BlackBoxMediaContract.COL_DATE_MODIFIED, values.getAsLong(BlackBoxMediaContract.COL_DATE_MODIFIED) != null
                ? values.getAsLong(BlackBoxMediaContract.COL_DATE_MODIFIED)
                : nowSeconds);
        rowValues.put(BlackBoxMediaContract.COL_DATE_TAKEN, values.getAsLong(BlackBoxMediaContract.COL_DATE_TAKEN) != null
                ? values.getAsLong(BlackBoxMediaContract.COL_DATE_TAKEN)
                : targetFile.lastModified());
        rowValues.put(BlackBoxMediaContract.COL_RELATIVE_PATH, relativePath);
        rowValues.put(BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME, bucketDisplayName(relativePath));
        rowValues.put(BlackBoxMediaContract.COL_BUCKET_ID, bucketId(relativePath));
        rowValues.put(BlackBoxMediaContract.COL_WIDTH, values.getAsInteger(BlackBoxMediaContract.COL_WIDTH) != null
                ? values.getAsInteger(BlackBoxMediaContract.COL_WIDTH)
                : 0);
        rowValues.put(BlackBoxMediaContract.COL_HEIGHT, values.getAsInteger(BlackBoxMediaContract.COL_HEIGHT) != null
                ? values.getAsInteger(BlackBoxMediaContract.COL_HEIGHT)
                : 0);
        rowValues.put(BlackBoxMediaContract.COL_DURATION, values.getAsLong(BlackBoxMediaContract.COL_DURATION) != null
                ? values.getAsLong(BlackBoxMediaContract.COL_DURATION)
                : 0L);
        rowValues.put(BlackBoxMediaContract.COL_IS_PENDING, values.getAsInteger(BlackBoxMediaContract.COL_IS_PENDING) != null
                ? values.getAsInteger(BlackBoxMediaContract.COL_IS_PENDING)
                : 0);
        rowValues.put(BlackBoxMediaContract.COL_DATA, targetFile.getAbsolutePath());
        rowValues.put(BlackBoxMediaContract.COL_CANONICAL_PATH, canonicalPath(targetFile));
        rowValues.put(BlackBoxMediaContract.COL_ROOT_PATH, mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                ? getVideosRoot(userId).getAbsolutePath()
                : getImagesRoot(userId).getAbsolutePath());

        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            long rowId = database.insertOrThrow(BlackBoxMediaContract.TABLE_MEDIA, null, rowValues);
            refreshStoredState(userId, mediaType);
            return BlackBoxMediaContract.buildPrivateItemUri(mediaType, rowId, userId);
        }
    }

    /**
     * Columns a guest may update. Identity/path columns (_id, user_id,
     * _data, canonical_path, root_path) are deliberately absent: letting
     * the guest rewrite _data to a real file path (derivable from the
     * merged cursor's relative_path + display_name) and then delete or
     * open "w" would destroy the user's real photo.
     */
    private static final Set<String> UPDATABLE_COLUMNS = new HashSet<>();
    static {
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_MEDIA_TYPE);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_DISPLAY_NAME);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_TITLE);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_MIME_TYPE);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_SIZE);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_DATE_ADDED);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_DATE_MODIFIED);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_DATE_TAKEN);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_RELATIVE_PATH);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_BUCKET_ID);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_WIDTH);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_HEIGHT);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_DURATION);
        UPDATABLE_COLUMNS.add(BlackBoxMediaContract.COL_IS_PENDING);
    }

    private static ContentValues sanitizeUpdateValues(ContentValues values) {
        ContentValues sanitized = new ContentValues();
        if (values == null) {
            return sanitized;
        }
        for (String key : values.keySet()) {
            if (key != null && UPDATABLE_COLUMNS.contains(key.toLowerCase(Locale.ROOT))) {
                // ContentValues has no generic copy; round-trip via the
                // typed getters MediaStore guests actually use.
                Object value = values.get(key);
                if (value instanceof String) {
                    sanitized.put(key, (String) value);
                } else if (value instanceof Long) {
                    sanitized.put(key, (Long) value);
                } else if (value instanceof Integer) {
                    sanitized.put(key, (Integer) value);
                } else if (value instanceof Double) {
                    sanitized.put(key, (Double) value);
                } else if (value instanceof Float) {
                    sanitized.put(key, (Float) value);
                } else if (value instanceof byte[]) {
                    sanitized.put(key, (byte[]) value);
                } else if (value == null) {
                    sanitized.putNull(key);
                }
            } else {
                Slog.w(TAG, "update: dropping non-whitelisted column");
            }
        }
        return sanitized;
    }

    /**
     * True only when the canonical path lies inside this user's virtual
     * image/video roots. Hard gate before deleting or opening a file
     * whose path came from a database row.
     */
    /**
     * Canonical path a virtual root must resolve to: the canonical
     * user dir plus the fixed relative root. Comparing against the
     * root's own canonical path instead would bless a guest-planted
     * symlink at DCIM/BlackBoxGallery pointing at the real library.
     */
    private static String expectedRootCanonical(int userId, String relativeRoot) {
        String userRoot = canonicalPath(BEnvironment.getExternalUserDir(userId));
        String relative = relativeRoot.endsWith("/")
                ? relativeRoot.substring(0, relativeRoot.length() - 1)
                : relativeRoot;
        return userRoot + File.separator
                + relative.replace('/', File.separatorChar);
    }

    private static boolean isInsideVirtualRoots(int userId, String filePath) {
        if (TextUtils.isEmpty(filePath)) {
            return false;
        }
        String canonical = canonicalPath(new File(filePath));
        String imagesRoot = expectedRootCanonical(userId,
                BlackBoxMediaContract.ROOT_IMAGES);
        String videosRoot = expectedRootCanonical(userId,
                BlackBoxMediaContract.ROOT_VIDEOS);
        return canonical.startsWith(imagesRoot + File.separator)
                || canonical.startsWith(videosRoot + File.separator);
    }

    public static int update(int userId, Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        int mediaType = resolveMediaType(uri);
        ContentValues sanitized = sanitizeUpdateValues(values);
        if (sanitized.size() == 0) {
            return 0;
        }
        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            String finalSelection = buildSelection(uri, userId, mediaType, selection, selectionArgs);
            String[] finalSelectionArgs = buildSelectionArgs(selection, selectionArgs);
            int updated = database.update(BlackBoxMediaContract.TABLE_MEDIA, sanitized, finalSelection, finalSelectionArgs);
            if (updated > 0) {
                refreshStoredState(userId, mediaType);
            }
            return updated;
        }
    }

    public static int delete(int userId, Uri uri, String selection, String[] selectionArgs) {
        int mediaType = resolveMediaType(uri);
        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            String finalSelection = buildSelection(uri, userId, mediaType, selection, selectionArgs);
            String[] finalSelectionArgs = buildSelectionArgs(selection, selectionArgs);
            List<BlackBoxMediaEntry> entries = queryEntriesLocked(database, finalSelection, finalSelectionArgs, null);
            for (BlackBoxMediaEntry entry : entries) {
                // Never delete outside the virtual roots, whatever _data
                // says (defense in depth behind the update whitelist).
                if (isInsideVirtualRoots(userId, entry.getFilePath())) {
                    BzFileUtils.deleteDir(entry.getFilePath());
                } else {
                    Slog.w(TAG, "delete: refusing to delete file outside virtual roots");
                }
            }
            int deleted = database.delete(BlackBoxMediaContract.TABLE_MEDIA, finalSelection, finalSelectionArgs);
            if (deleted > 0) {
                refreshStoredState(userId, mediaType);
            }
            return deleted;
        }
    }

    public static ParcelFileDescriptor openFile(int userId, Uri uri, String mode) throws IOException {
        BlackBoxMediaEntry entry = getEntry(userId, BlackBoxMediaContract.getIdFromUri(uri));
        if (entry == null) {
            throw new IOException("Media entry not found");
        }
        // Hard gate for every mode (write especially): a row pointing
        // outside the virtual roots must never reach the real filesystem.
        if (!isInsideVirtualRoots(userId, entry.getFilePath())) {
            throw new IOException("Media file outside virtual roots");
        }
        File file = new File(entry.getFilePath());
        if (!file.exists()) {
            throw new IOException("Media file is missing");
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode));
    }

    public static String getType(int userId, Uri uri) {
        BlackBoxMediaEntry entry = getEntry(userId, BlackBoxMediaContract.getIdFromUri(uri));
        if (entry == null) {
            int mediaType = resolveMediaType(uri);
            if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE) {
                return "vnd.android.cursor.dir/image";
            }
            if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
                return "vnd.android.cursor.dir/video";
            }
            return "vnd.android.cursor.dir/file";
        }
        return entry.getMimeType();
    }

    /** 1.13: last freshness walk per user+type (picker speed). */
    private static final java.util.Map<String, Long> LAST_FRESH_CHECK_MS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void ensureFresh(int userId, int mediaType) {
        // Walking the DCIM/Movies tree on every picker query was a
        // scroll stall; 3s throttle keeps new captures near-instant.
        String key = userId + ":" + mediaType;
        long now = System.currentTimeMillis();
        Long last = LAST_FRESH_CHECK_MS.get(key);
        if (last != null && now - last < 3000L) {
            return;
        }
        LAST_FRESH_CHECK_MS.put(key, now);
        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE || mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
                maybeRescanRootLocked(database, userId, MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE, getImagesRoot(userId));
            }
            if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO || mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
                maybeRescanRootLocked(database, userId, MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO, getVideosRoot(userId));
            }
        }
    }

    private static void maybeRescanRootLocked(SQLiteDatabase database, int userId, int mediaType, File root) {
        ensureRootExists(root);
        RootState currentState = RootState.compute(userId, root, mediaType);
        RootState storedState = loadStoredStateLocked(database, userId, root.getAbsolutePath());
        if (!currentState.sameAs(storedState)) {
            scanRootLocked(database, userId, mediaType, root);
        }
    }

    private static void scanRootLocked(SQLiteDatabase database, int userId, int mediaType, File root) {
        ensureRootExists(root);
        List<File> files = collectMediaFiles(userId, root, mediaType);
        Set<String> seenCanonicalPaths = new HashSet<>();
        database.beginTransaction();
        try {
            for (File file : files) {
                BlackBoxMediaEntry entry = upsertFileLocked(database, userId, file, mediaType, null);
                seenCanonicalPaths.add(entry.getCanonicalPath());
            }
            cleanupMissingRowsLocked(database, userId, root.getAbsolutePath(), seenCanonicalPaths);
            saveRootStateLocked(database, userId, root.getAbsolutePath(),
                    RootState.compute(userId, root, mediaType));
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    private static void cleanupMissingRowsLocked(SQLiteDatabase database, int userId, String rootPath, Set<String> seenCanonicalPaths) {
        try (Cursor cursor = database.query(
                BlackBoxMediaContract.TABLE_MEDIA,
                new String[]{BlackBoxMediaContract.COL_ID, BlackBoxMediaContract.COL_CANONICAL_PATH},
                BlackBoxMediaContract.COL_USER_ID + "=? AND " + BlackBoxMediaContract.COL_ROOT_PATH + "=?",
                new String[]{String.valueOf(userId), rootPath},
                null,
                null,
                null
        )) {
            while (cursor.moveToNext()) {
                long rowId = cursor.getLong(0);
                String canonicalPath = cursor.getString(1);
                if (!seenCanonicalPaths.contains(canonicalPath)) {
                    database.delete(
                            BlackBoxMediaContract.TABLE_MEDIA,
                            BlackBoxMediaContract.COL_ID + "=?",
                            new String[]{String.valueOf(rowId)}
                    );
                }
            }
        }
    }

    private static BlackBoxMediaEntry upsertFile(int userId, File file, int mediaType, String forcedMimeType) {
        synchronized (DB_LOCK) {
            return upsertFileLocked(getDatabaseLocked(), userId, file, mediaType, forcedMimeType);
        }
    }

    private static BlackBoxMediaEntry upsertFileLocked(SQLiteDatabase database, int userId, File file, int mediaType, String forcedMimeType) {
        ensureRootExists(file.getParentFile());
        String canonicalPath = canonicalPath(file);
        String relativePath = buildRelativePath(userId, file, mediaType);
        MediaMetadata metadata = readMetadata(file, mediaType, forcedMimeType);
        long nowSeconds = Math.max(1L, file.lastModified() / 1000L);

        ContentValues values = new ContentValues();
        values.put(BlackBoxMediaContract.COL_USER_ID, userId);
        values.put(BlackBoxMediaContract.COL_MEDIA_TYPE, mediaType);
        values.put(BlackBoxMediaContract.COL_DISPLAY_NAME, file.getName());
        values.put(BlackBoxMediaContract.COL_TITLE, titleFromDisplayName(file.getName()));
        values.put(BlackBoxMediaContract.COL_MIME_TYPE, metadata.mimeType);
        values.put(BlackBoxMediaContract.COL_SIZE, file.length());
        values.put(BlackBoxMediaContract.COL_DATE_ADDED, nowSeconds);
        values.put(BlackBoxMediaContract.COL_DATE_MODIFIED, nowSeconds);
        values.put(BlackBoxMediaContract.COL_DATE_TAKEN, file.lastModified());
        values.put(BlackBoxMediaContract.COL_RELATIVE_PATH, relativePath);
        values.put(BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME, bucketDisplayName(relativePath));
        values.put(BlackBoxMediaContract.COL_BUCKET_ID, bucketId(relativePath));
        values.put(BlackBoxMediaContract.COL_WIDTH, metadata.width);
        values.put(BlackBoxMediaContract.COL_HEIGHT, metadata.height);
        values.put(BlackBoxMediaContract.COL_DURATION, metadata.duration);
        values.put(BlackBoxMediaContract.COL_IS_PENDING, 0);
        values.put(BlackBoxMediaContract.COL_DATA, file.getAbsolutePath());
        values.put(BlackBoxMediaContract.COL_CANONICAL_PATH, canonicalPath);
        values.put(BlackBoxMediaContract.COL_ROOT_PATH, mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                ? getVideosRoot(userId).getAbsolutePath()
                : getImagesRoot(userId).getAbsolutePath());

        Long existingId = findRowIdByCanonicalPathLocked(database, userId, canonicalPath);
        long rowId;
        if (existingId != null) {
            database.update(
                    BlackBoxMediaContract.TABLE_MEDIA,
                    values,
                    BlackBoxMediaContract.COL_ID + "=?",
                    new String[]{String.valueOf(existingId)}
            );
            rowId = existingId;
        } else {
            rowId = database.insertOrThrow(BlackBoxMediaContract.TABLE_MEDIA, null, values);
        }
        return new BlackBoxMediaEntry(
                rowId,
                userId,
                mediaType,
                file.getName(),
                titleFromDisplayName(file.getName()),
                metadata.mimeType,
                file.length(),
                nowSeconds,
                nowSeconds,
                file.lastModified(),
                relativePath,
                bucketDisplayName(relativePath),
                bucketId(relativePath),
                metadata.width,
                metadata.height,
                metadata.duration,
                0,
                file.getAbsolutePath(),
                canonicalPath,
                values.getAsString(BlackBoxMediaContract.COL_ROOT_PATH)
        );
    }

    private static List<BlackBoxMediaEntry> queryEntriesLocked(SQLiteDatabase database, String selection, String[] selectionArgs, String sortOrder) {
        List<BlackBoxMediaEntry> entries = new ArrayList<>();
        try (Cursor cursor = database.query(
                BlackBoxMediaContract.TABLE_MEDIA,
                null,
                selection,
                selectionArgs,
                null,
                null,
                sortOrder
        )) {
            while (cursor.moveToNext()) {
                entries.add(readEntry(cursor));
            }
        }
        return entries;
    }

    private static BlackBoxMediaEntry readEntry(Cursor cursor) {
        return new BlackBoxMediaEntry(
                cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_ID)),
                cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_USER_ID)),
                cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_MEDIA_TYPE)),
                cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DISPLAY_NAME)),
                cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_TITLE)),
                cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_MIME_TYPE)),
                cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_SIZE)),
                cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DATE_ADDED)),
                cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DATE_MODIFIED)),
                cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DATE_TAKEN)),
                cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_RELATIVE_PATH)),
                cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME)),
                cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_BUCKET_ID)),
                cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_WIDTH)),
                cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_HEIGHT)),
                cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DURATION)),
                cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_IS_PENDING)),
                cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DATA)),
                cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_CANONICAL_PATH)),
                cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_ROOT_PATH))
        );
    }

    /**
     * True when the guest selection may be spliced in: whitelist
     * validation passes and the placeholder count matches the args.
     * Anything else fails closed (matches no rows) instead of
     * escaping the user filter or throwing a bind error.
     */
    private static boolean isUsableSelection(String selection, String[] selectionArgs) {
        if (TextUtils.isEmpty(selection)) {
            return selectionArgs == null || selectionArgs.length == 0;
        }
        if (!BlackBoxMediaContract.isSafeSelection(selection)) {
            return false;
        }
        int placeholders = countPlaceholders(selection);
        int args = selectionArgs == null ? 0 : selectionArgs.length;
        return placeholders == args;
    }

    /** '?' placeholders outside single-quoted string literals. */
    private static int countPlaceholders(String selection) {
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

    private static String buildSelection(Uri uri, int userId, int mediaType,
                                         String selection, String[] selectionArgs) {
        StringBuilder builder = new StringBuilder();
        builder.append(BlackBoxMediaContract.COL_USER_ID).append("=").append(userId);
        if (mediaType != MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
            builder.append(" AND ").append(BlackBoxMediaContract.COL_MEDIA_TYPE).append("=").append(mediaType);
        }
        long rowId = BlackBoxMediaContract.getIdFromUri(uri);
        if (rowId > 0) {
            builder.append(" AND ").append(BlackBoxMediaContract.COL_ID).append("=").append(rowId);
        }
        if (!TextUtils.isEmpty(selection)) {
            if (isUsableSelection(selection, selectionArgs)) {
                builder.append(" AND (").append(selection).append(")");
            } else {
                // Unbalanced parentheses, subquery/statement
                // keywords, internal/sensitive columns or an
                // arg-count mismatch: match nothing, never escape
                // the user_id filter above.
                builder.append(" AND 1=0");
            }
        } else if (!isUsableSelection(selection, selectionArgs)) {
            builder.append(" AND 1=0");
        }
        return builder.toString();
    }

    private static String[] buildSelectionArgs(String selection, String[] selectionArgs) {
        if (TextUtils.isEmpty(selection)
                || !isUsableSelection(selection, selectionArgs)) {
            return null;
        }
        return selectionArgs;
    }

    private static int resolveMediaType(Uri uri) {
        if (BlackBoxMediaContract.isImagesUri(uri)) {
            return MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE;
        }
        if (BlackBoxMediaContract.isVideosUri(uri)) {
            return MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
        }
        return MediaStore.Files.FileColumns.MEDIA_TYPE_NONE;
    }

    private static Long findRowIdByCanonicalPathLocked(SQLiteDatabase database, int userId, String canonicalPath) {
        try (Cursor cursor = database.query(
                BlackBoxMediaContract.TABLE_MEDIA,
                new String[]{BlackBoxMediaContract.COL_ID},
                BlackBoxMediaContract.COL_USER_ID + "=? AND " + BlackBoxMediaContract.COL_CANONICAL_PATH + "=?",
                new String[]{String.valueOf(userId), canonicalPath},
                null,
                null,
                null
        )) {
            if (cursor.moveToFirst()) {
                return cursor.getLong(0);
            }
        }
        return null;
    }

    private static RootState loadStoredStateLocked(SQLiteDatabase database, int userId, String rootPath) {
        try (Cursor cursor = database.query(
                BlackBoxMediaContract.TABLE_SCAN_STATE,
                null,
                BlackBoxMediaContract.STATE_COL_USER_ID + "=? AND " + BlackBoxMediaContract.STATE_COL_ROOT_PATH + "=?",
                new String[]{String.valueOf(userId), rootPath},
                null,
                null,
                null
        )) {
            if (cursor.moveToFirst()) {
                return new RootState(
                        cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.STATE_COL_ROOT_LAST_MODIFIED)),
                        cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.STATE_COL_FILE_COUNT)),
                        cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.STATE_COL_MAX_MODIFIED))
                );
            }
        }
        return RootState.EMPTY;
    }

    private static void saveRootStateLocked(SQLiteDatabase database, int userId, String rootPath, RootState state) {
        ContentValues values = new ContentValues();
        values.put(BlackBoxMediaContract.STATE_COL_USER_ID, userId);
        values.put(BlackBoxMediaContract.STATE_COL_ROOT_PATH, rootPath);
        values.put(BlackBoxMediaContract.STATE_COL_ROOT_LAST_MODIFIED, state.rootLastModified);
        values.put(BlackBoxMediaContract.STATE_COL_FILE_COUNT, state.fileCount);
        values.put(BlackBoxMediaContract.STATE_COL_MAX_MODIFIED, state.maxModified);
        int updated = database.update(
                BlackBoxMediaContract.TABLE_SCAN_STATE,
                values,
                BlackBoxMediaContract.STATE_COL_USER_ID + "=? AND " + BlackBoxMediaContract.STATE_COL_ROOT_PATH + "=?",
                new String[]{String.valueOf(userId), rootPath}
        );
        if (updated == 0) {
            database.insert(BlackBoxMediaContract.TABLE_SCAN_STATE, null, values);
        }
    }

    private static void refreshStoredState(int userId, int mediaType) {
        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE || mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
                saveRootStateLocked(database, userId, getImagesRoot(userId).getAbsolutePath(),
                        RootState.compute(userId, getImagesRoot(userId),
                                MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE));
            }
            if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO || mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
                saveRootStateLocked(database, userId, getVideosRoot(userId).getAbsolutePath(),
                        RootState.compute(userId, getVideosRoot(userId),
                                MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO));
            }
        }
    }

    private static SQLiteDatabase getDatabaseLocked() {
        if (sDatabase != null && sDatabase.isOpen()) {
            return sDatabase;
        }
        BEnvironment.load();
        File databaseFile = new File(BEnvironment.getSystemDir(), DATABASE_NAME);
        sDatabase = SQLiteDatabase.openOrCreateDatabase(databaseFile, null);
        ensureSchemaLocked(sDatabase);
        return sDatabase;
    }

    private static void ensureSchemaLocked(SQLiteDatabase database) {
        if (database.getVersion() == DATABASE_VERSION) {
            return;
        }
        database.execSQL(
                "CREATE TABLE IF NOT EXISTS " + BlackBoxMediaContract.TABLE_MEDIA + " ("
                        + BlackBoxMediaContract.COL_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + BlackBoxMediaContract.COL_USER_ID + " INTEGER NOT NULL, "
                        + BlackBoxMediaContract.COL_MEDIA_TYPE + " INTEGER NOT NULL, "
                        + BlackBoxMediaContract.COL_DISPLAY_NAME + " TEXT NOT NULL, "
                        + BlackBoxMediaContract.COL_TITLE + " TEXT, "
                        + BlackBoxMediaContract.COL_MIME_TYPE + " TEXT, "
                        + BlackBoxMediaContract.COL_SIZE + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_DATE_ADDED + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_DATE_MODIFIED + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_DATE_TAKEN + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_RELATIVE_PATH + " TEXT NOT NULL, "
                        + BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME + " TEXT, "
                        + BlackBoxMediaContract.COL_BUCKET_ID + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_WIDTH + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_HEIGHT + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_DURATION + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_IS_PENDING + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_DATA + " TEXT NOT NULL, "
                        + BlackBoxMediaContract.COL_CANONICAL_PATH + " TEXT NOT NULL, "
                        + BlackBoxMediaContract.COL_ROOT_PATH + " TEXT NOT NULL"
                        + ")"
        );
        database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_media_user_path ON "
                        + BlackBoxMediaContract.TABLE_MEDIA + "("
                        + BlackBoxMediaContract.COL_USER_ID + ", "
                        + BlackBoxMediaContract.COL_CANONICAL_PATH + ")"
        );
        database.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_media_user_type ON "
                        + BlackBoxMediaContract.TABLE_MEDIA + "("
                        + BlackBoxMediaContract.COL_USER_ID + ", "
                        + BlackBoxMediaContract.COL_MEDIA_TYPE + ")"
        );
        database.execSQL(
                "CREATE TABLE IF NOT EXISTS " + BlackBoxMediaContract.TABLE_SCAN_STATE + " ("
                        + BlackBoxMediaContract.STATE_COL_USER_ID + " INTEGER NOT NULL, "
                        + BlackBoxMediaContract.STATE_COL_ROOT_PATH + " TEXT NOT NULL, "
                        + BlackBoxMediaContract.STATE_COL_ROOT_LAST_MODIFIED + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.STATE_COL_FILE_COUNT + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.STATE_COL_MAX_MODIFIED + " INTEGER NOT NULL DEFAULT 0, "
                        + "PRIMARY KEY (" + BlackBoxMediaContract.STATE_COL_USER_ID + ", " + BlackBoxMediaContract.STATE_COL_ROOT_PATH + ")"
                        + ")"
        );
        database.setVersion(DATABASE_VERSION);
    }

    private static void ensureRoots(int userId) {
        ensureRootExists(getImagesRoot(userId));
        ensureRootExists(getVideosRoot(userId));
    }

    private static void ensureRootExists(File root) {
        if (root != null && !root.exists()) {
            BzFileUtils.mkdirs(root);
        }
    }

    private static String canonicalPath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException e) {
            return file.getAbsolutePath();
        }
    }

    /** True for a symlink (or an existing path we cannot lstat). */
    private static boolean isSymlink(File file) {
        if (file == null || !file.exists()) {
            return false;
        }
        try {
            return OsConstants.S_ISLNK(Os.lstat(file.getAbsolutePath()).st_mode);
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Canonical scan root, or null when the root is missing, a
     * symlink, or resolves anywhere other than this user's fixed
     * virtual root (a planted symlink at DCIM/BlackBoxGallery must
     * not turn the scan into an index of the real library).
     */
    private static String validatedScanRoot(int userId, File root, int mediaType) {
        if (root == null || !root.isDirectory() || isSymlink(root)) {
            return null;
        }
        String expected = expectedRootCanonical(userId,
                mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                        ? BlackBoxMediaContract.ROOT_VIDEOS
                        : BlackBoxMediaContract.ROOT_IMAGES);
        return expected.equals(canonicalPath(root)) ? expected : null;
    }

    private static final int MAX_SCAN_DIRS = 4096;
    private static final int MAX_SCAN_FILES = 50000;

    private static List<File> collectMediaFiles(int userId, File root, int mediaType) {
        List<File> files = new ArrayList<>();
        String canonicalRoot = validatedScanRoot(userId, root, mediaType);
        if (canonicalRoot == null) {
            return files;
        }
        ArrayDeque<File> stack = new ArrayDeque<>();
        Set<String> visitedDirs = new HashSet<>();
        visitedDirs.add(canonicalRoot);
        stack.push(root);
        while (!stack.isEmpty() && visitedDirs.size() <= MAX_SCAN_DIRS
                && files.size() < MAX_SCAN_FILES) {
            File current = stack.pop();
            File[] children = current.listFiles();
            if (children == null) {
                continue;
            }
            for (File child : children) {
                // Never follow symlinks: a link inside the virtual
                // tree can point at the real library (indexing and
                // decoding it) or form a loop that hangs the scan.
                if (isSymlink(child)) {
                    continue;
                }
                String canonicalChild = canonicalPath(child);
                if (!canonicalChild.startsWith(canonicalRoot + File.separator)) {
                    continue;
                }
                if (child.isDirectory()) {
                    if (visitedDirs.add(canonicalChild)) {
                        stack.push(child);
                    }
                } else if (child.isFile()) {
                    String mimeType = BlackBoxMediaContract.inferMimeType(child);
                    boolean matches = mediaType
                            == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE
                            ? BlackBoxMediaContract.isSupportedMime(mimeType)
                            : BlackBoxMediaContract.mediaTypeForMime(mimeType) == mediaType;
                    if (matches) {
                        files.add(child);
                    }
                }
            }
        }
        return files;
    }

    private static String queryDisplayName(Context context, Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(uri,
                new String[]{MediaStore.MediaColumns.DISPLAY_NAME},
                null,
                null,
                null)) {
            if (cursor != null && cursor.moveToFirst()) {
                return cursor.getString(0);
            }
        } catch (Exception e) {
            Slog.w(TAG, "Failed to query display name: "
                    + e.getClass().getSimpleName());
        }
        String lastSegment = uri.getLastPathSegment();
        if (TextUtils.isEmpty(lastSegment)) {
            return null;
        }
        int slash = lastSegment.lastIndexOf('/');
        return slash >= 0 ? lastSegment.substring(slash + 1) : lastSegment;
    }

    private static String guessMimeFromName(String displayName) {
        if (TextUtils.isEmpty(displayName)) {
            return null;
        }
        String extension = MimeTypeMap.getFileExtensionFromUrl(displayName);
        if (TextUtils.isEmpty(extension)) {
            int dotIndex = displayName.lastIndexOf('.');
            if (dotIndex >= 0 && dotIndex < displayName.length() - 1) {
                extension = displayName.substring(dotIndex + 1);
            }
        }
        if (TextUtils.isEmpty(extension)) {
            return null;
        }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.toLowerCase(Locale.ROOT));
    }

    private static String buildSafeDisplayName(String displayName, String mimeType, int mediaType) {
        String cleaned = TextUtils.isEmpty(displayName) ? "media_" + System.currentTimeMillis() : displayName.trim();
        cleaned = cleaned.replaceAll("[\\\\/:*?\"<>|]+", "_");
        if (TextUtils.isEmpty(cleaned)) {
            cleaned = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                    ? "video_" + System.currentTimeMillis()
                    : "image_" + System.currentTimeMillis();
        }
        if (!cleaned.contains(".") && !TextUtils.isEmpty(mimeType)) {
            String extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType);
            if (!TextUtils.isEmpty(extension)) {
                cleaned = cleaned + "." + extension;
            }
        }
        return cleaned;
    }

    private static File uniqueFile(File directory, String displayName) {
        File candidate = new File(directory, displayName);
        if (!candidate.exists()) {
            return candidate;
        }
        String baseName = displayName;
        String extension = "";
        int dotIndex = displayName.lastIndexOf('.');
        if (dotIndex > 0) {
            baseName = displayName.substring(0, dotIndex);
            extension = displayName.substring(dotIndex);
        }
        int suffix = 1;
        while (candidate.exists()) {
            candidate = new File(directory, baseName + "_" + suffix + extension);
            suffix++;
        }
        return candidate;
    }

    private static String titleFromDisplayName(String displayName) {
        if (TextUtils.isEmpty(displayName)) {
            return "";
        }
        int dotIndex = displayName.lastIndexOf('.');
        return dotIndex > 0 ? displayName.substring(0, dotIndex) : displayName;
    }

    private static String normalizeRelativePath(String relativePath, int mediaType) {
        String fallback = BlackBoxMediaContract.defaultRelativePathForMediaType(mediaType);
        if (TextUtils.isEmpty(relativePath)) {
            return fallback;
        }
        String normalized = relativePath.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        // Any ".." segment is an escape attempt ("DCIM/BlackBoxGallery/
        // ../../.." passes the prefix check below but leaves the root).
        for (String segment : normalized.split("/")) {
            if ("..".equals(segment)) {
                return fallback;
            }
        }
        if (!normalized.endsWith("/")) {
            normalized = normalized + "/";
        }
        if (!normalized.startsWith(BlackBoxMediaContract.ROOT_IMAGES)
                && !normalized.startsWith(BlackBoxMediaContract.ROOT_VIDEOS)) {
            return fallback;
        }
        return normalized;
    }

    private static File resolveTargetDir(int userId, String relativePath, int mediaType) {
        String normalized = normalizeRelativePath(relativePath, mediaType);
        File targetDir = new File(BEnvironment.getExternalUserDir(userId), normalized);
        // Canonical prefix check as the final word: the target directory
        // must stay inside the virtual image/video roots.
        String canonical = canonicalPath(targetDir);
        String imagesRoot = expectedRootCanonical(userId,
                BlackBoxMediaContract.ROOT_IMAGES);
        String videosRoot = expectedRootCanonical(userId,
                BlackBoxMediaContract.ROOT_VIDEOS);
        if (!canonical.equals(imagesRoot) && !canonical.equals(videosRoot)
                && !canonical.startsWith(imagesRoot + File.separator)
                && !canonical.startsWith(videosRoot + File.separator)) {
            Slog.w(TAG, "insert: relative_path escapes virtual roots");
            return mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                    ? getVideosRoot(userId) : getImagesRoot(userId);
        }
        return targetDir;
    }

    private static String buildRelativePath(int userId, File file, int mediaType) {
        File root = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO ? getVideosRoot(userId) : getImagesRoot(userId);
        String rootPath = root.getAbsolutePath();
        String filePath = file.getParentFile() != null ? file.getParentFile().getAbsolutePath() : rootPath;
        String suffix = filePath.startsWith(rootPath) ? filePath.substring(rootPath.length()) : "";
        if (suffix.startsWith(File.separator)) {
            suffix = suffix.substring(1);
        }
        String base = BlackBoxMediaContract.defaultRelativePathForMediaType(mediaType);
        if (TextUtils.isEmpty(suffix)) {
            return base;
        }
        return base + suffix.replace(File.separatorChar, '/') + "/";
    }

    private static String bucketDisplayName(String relativePath) {
        if (TextUtils.isEmpty(relativePath)) {
            return "BlackBoxGallery";
        }
        String normalized = relativePath;
        if (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }

    private static int bucketId(String relativePath) {
        return bucketDisplayName(relativePath).toLowerCase(Locale.ROOT).hashCode();
    }

    private static MediaMetadata readMetadata(File file, int mediaType, String forcedMimeType) {
        MediaMetadata metadata = new MediaMetadata();
        metadata.mimeType = !TextUtils.isEmpty(forcedMimeType) ? forcedMimeType : BlackBoxMediaContract.inferMimeType(file);
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), options);
            metadata.width = Math.max(options.outWidth, 0);
            metadata.height = Math.max(options.outHeight, 0);
            return metadata;
        }

        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            metadata.width = parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            metadata.height = parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            metadata.duration = parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
        } catch (Exception e) {
            Slog.w(TAG, "Failed to read video metadata: "
                    + e.getClass().getSimpleName());
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
        return metadata;
    }

    private static int parseInt(String value) {
        if (TextUtils.isEmpty(value)) {
            return 0;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static long parseLong(String value) {
        if (TextUtils.isEmpty(value)) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static final class MediaMetadata {
        private String mimeType;
        private int width;
        private int height;
        private long duration;
    }

    private static final class RootState {
        private static final RootState EMPTY = new RootState(0L, 0, 0L);

        private final long rootLastModified;
        private final int fileCount;
        private final long maxModified;

        private RootState(long rootLastModified, int fileCount, long maxModified) {
            this.rootLastModified = rootLastModified;
            this.fileCount = fileCount;
            this.maxModified = maxModified;
        }

        private boolean sameAs(RootState other) {
            return other != null
                    && rootLastModified == other.rootLastModified
                    && fileCount == other.fileCount
                    && maxModified == other.maxModified;
        }

        private static RootState compute(int userId, File root, int mediaType) {
            if (validatedScanRoot(userId, root, mediaType) == null) {
                return EMPTY;
            }
            // Same symlink-safe walk as the scan itself, so the
            // freshness state can never be computed by following a
            // link out of the virtual tree (or around a loop).
            List<File> files = collectMediaFiles(userId, root,
                    MediaStore.Files.FileColumns.MEDIA_TYPE_NONE);
            long maxModified = root.lastModified();
            for (File file : files) {
                maxModified = Math.max(maxModified, file.lastModified());
            }
            return new RootState(root.lastModified(), files.size(), maxModified);
        }
    }
}
