package top.niunaijun.blackbox.media;

import android.content.ContentProviderOperation;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import top.niunaijun.blackbox.BlackBoxCore;

public final class BlackBoxMediaContract {
    public static final String PUBLIC_AUTHORITY = "media";
    public static final String PRIVATE_AUTHORITY_SUFFIX = ".blackbox.MediaProvider";
    public static final String USER_ID_QUERY_PARAM = "bbx_user_id";
    public static final String EXTERNAL_VOLUME = "external";
    /**
     * 1.13: MediaStore.getContentUri(VOLUME_EXTERNAL_PRIMARY) -- the URI
     * Facebook's picker actually queries -- carries this volume segment,
     * not "external". Recognising only "external" routed those queries
     * to the virtual-only store (grid cells, grey/no thumbnails). Both
     * volumes are accepted everywhere; forwarding to the real provider
     * keeps the guest's own volume segment (toPublicUri preserves path).
     */
    public static final String EXTERNAL_PRIMARY_VOLUME = "external_primary";

    /** True for the two external volume segments guests may use. */
    public static boolean isExternalVolumeSegment(String segment) {
        return EXTERNAL_VOLUME.equals(segment)
                || EXTERNAL_PRIMARY_VOLUME.equals(segment);
    }

    /** Volume segment of a media URI ("external"/"external_primary"), or null. */
    public static String volumeOf(Uri uri) {
        if (uri == null || uri.getPathSegments().isEmpty()) {
            return null;
        }
        String segment = uri.getPathSegments().get(0);
        return isExternalVolumeSegment(segment) ? segment : null;
    }

    public static final String ROOT_IMAGES = "DCIM/BlackBoxGallery/";
    public static final String ROOT_VIDEOS = "Movies/BlackBoxGallery/";

    public static final String TABLE_MEDIA = "media_entries";
    public static final String TABLE_SCAN_STATE = "scan_state";

    public static final String COL_ID = "_id";
    public static final String COL_USER_ID = "user_id";
    public static final String COL_MEDIA_TYPE = MediaStore.Files.FileColumns.MEDIA_TYPE;
    public static final String COL_DISPLAY_NAME = MediaStore.MediaColumns.DISPLAY_NAME;
    public static final String COL_TITLE = MediaStore.MediaColumns.TITLE;
    public static final String COL_MIME_TYPE = MediaStore.MediaColumns.MIME_TYPE;
    public static final String COL_SIZE = MediaStore.MediaColumns.SIZE;
    public static final String COL_DATE_ADDED = MediaStore.MediaColumns.DATE_ADDED;
    public static final String COL_DATE_MODIFIED = MediaStore.MediaColumns.DATE_MODIFIED;
    public static final String COL_DATE_TAKEN = MediaStore.MediaColumns.DATE_TAKEN;
    public static final String COL_RELATIVE_PATH = MediaStore.MediaColumns.RELATIVE_PATH;
    public static final String COL_BUCKET_DISPLAY_NAME = MediaStore.MediaColumns.BUCKET_DISPLAY_NAME;
    public static final String COL_BUCKET_ID = MediaStore.MediaColumns.BUCKET_ID;
    public static final String COL_WIDTH = MediaStore.MediaColumns.WIDTH;
    public static final String COL_HEIGHT = MediaStore.MediaColumns.HEIGHT;
    public static final String COL_DURATION = MediaStore.MediaColumns.DURATION;
    public static final String COL_IS_PENDING = MediaStore.MediaColumns.IS_PENDING;
    public static final String COL_DATA = MediaStore.MediaColumns.DATA;
    public static final String COL_CANONICAL_PATH = "canonical_path";
    public static final String COL_ROOT_PATH = "root_path";

    public static final String STATE_COL_USER_ID = "user_id";
    public static final String STATE_COL_ROOT_PATH = "root_path";
    public static final String STATE_COL_ROOT_LAST_MODIFIED = "root_last_modified";
    public static final String STATE_COL_FILE_COUNT = "file_count";
    public static final String STATE_COL_MAX_MODIFIED = "max_modified";

    private BlackBoxMediaContract() {
    }

    public static String getPrivateAuthority() {
        return BlackBoxCore.getHostPkg() + PRIVATE_AUTHORITY_SUFFIX;
    }

    public static Uri toPrivateUri(Uri uri, int userId) {
        if (uri == null) {
            return null;
        }
        // Idempotent: strip any existing bbx_user_id before appending, so
        // re-wrapping an already-private URI (double-wrap, insert result
        // fed back in) never stacks duplicate params where getUserId()
        // would read the stale first value.
        Uri.Builder builder = uri.buildUpon()
                .authority(getPrivateAuthority())
                .clearQuery();
        for (String name : uri.getQueryParameterNames()) {
            if (USER_ID_QUERY_PARAM.equals(name)) {
                continue;
            }
            for (String value : uri.getQueryParameters(name)) {
                builder.appendQueryParameter(name, value);
            }
        }
        return builder
                .appendQueryParameter(USER_ID_QUERY_PARAM, String.valueOf(userId))
                .build();
    }

    /**
     * Query parameters allowed to reach the real MediaProvider. The
     * documented MediaStore parameters are both dangerous here:
     * requireOriginal exposes the unredacted original (GPS), and
     * includePending exposes other apps' pending items. No other
     * parameter is needed by picker/gallery flows, so the whitelist
     * is deliberately empty: every guest parameter is dropped.
     */
    private static final Set<String> PUBLIC_QUERY_PARAM_WHITELIST = new HashSet<>();

    public static Uri toPublicUri(Uri uri) {
        if (uri == null) {
            return null;
        }
        Uri.Builder builder = uri.buildUpon().authority(PUBLIC_AUTHORITY).clearQuery();
        for (String name : uri.getQueryParameterNames()) {
            if (!PUBLIC_QUERY_PARAM_WHITELIST.contains(name)) {
                continue;
            }
            for (String value : uri.getQueryParameters(name)) {
                builder.appendQueryParameter(name, value);
            }
        }
        return builder.build();
    }

    public static int getUserId(Uri uri) {
        if (uri == null) {
            return 0;
        }
        String userId = uri.getQueryParameter(USER_ID_QUERY_PARAM);
        if (TextUtils.isEmpty(userId)) {
            return 0;
        }
        try {
            int parsed = Integer.parseInt(userId);
            return parsed >= 0 ? parsed : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    public static int mediaTypeForMime(String mimeType) {
        if (TextUtils.isEmpty(mimeType)) {
            return MediaStore.Files.FileColumns.MEDIA_TYPE_NONE;
        }
        if (mimeType.startsWith("image/")) {
            return MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE;
        }
        if (mimeType.startsWith("video/")) {
            return MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
        }
        return MediaStore.Files.FileColumns.MEDIA_TYPE_NONE;
    }

    public static String inferMimeType(File file) {
        if (file == null) {
            return null;
        }
        String extension = MimeTypeMap.getFileExtensionFromUrl(file.getName());
        if (TextUtils.isEmpty(extension)) {
            int dotIndex = file.getName().lastIndexOf('.');
            if (dotIndex >= 0 && dotIndex < file.getName().length() - 1) {
                extension = file.getName().substring(dotIndex + 1);
            }
        }
        if (TextUtils.isEmpty(extension)) {
            return null;
        }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.toLowerCase());
    }

    public static String defaultRelativePathForMediaType(int mediaType) {
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
            return ROOT_VIDEOS;
        }
        return ROOT_IMAGES;
    }

    public static boolean isSupportedMime(String mimeType) {
        return mediaTypeForMime(mimeType) != MediaStore.Files.FileColumns.MEDIA_TYPE_NONE;
    }

    public static boolean isImagesUri(Uri uri) {
        return uri != null
                && uri.getPathSegments().size() >= 3
                && isExternalVolumeSegment(uri.getPathSegments().get(0))
                && "images".equals(uri.getPathSegments().get(1))
                && "media".equals(uri.getPathSegments().get(2));
    }

    public static boolean isVideosUri(Uri uri) {
        return uri != null
                && uri.getPathSegments().size() >= 3
                && isExternalVolumeSegment(uri.getPathSegments().get(0))
                && "video".equals(uri.getPathSegments().get(1))
                && "media".equals(uri.getPathSegments().get(2));
    }

    public static boolean isFilesUri(Uri uri) {
        return uri != null
                && uri.getPathSegments().size() >= 2
                && isExternalVolumeSegment(uri.getPathSegments().get(0))
                && "file".equals(uri.getPathSegments().get(1));
    }

    public static long getIdFromUri(Uri uri) {
        if (uri == null) {
            return -1L;
        }
        try {
            return Long.parseLong(uri.getLastPathSegment());
        } catch (Exception ignored) {
            return -1L;
        }
    }

    public static Uri buildPublicCollectionUri(int mediaType) {
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
            return MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        }
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE) {
            return MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        }
        return MediaStore.Files.getContentUri(EXTERNAL_VOLUME);
    }

    public static Uri buildPrivateCollectionUri(int mediaType, int userId) {
        return toPrivateUri(buildPublicCollectionUri(mediaType), userId);
    }

    public static Uri buildPrivateItemUri(int mediaType, long id, int userId) {
        return Uri.withAppendedPath(buildPrivateCollectionUri(mediaType, userId), String.valueOf(id));
    }

    public static Uri buildPublicItemUri(int mediaType, long id) {
        return Uri.withAppendedPath(buildPublicCollectionUri(mediaType), String.valueOf(id));
    }

    // ------------------------------------------------------------------
    // Guest selection / sort validation (shared by the virtual store
    // and by every forward to the real MediaProvider).
    //
    // A guest selection used to be spliced into the virtual store's
    // WHERE clause as "user_id=N AND (<selection>)": a selection like
    // "1=1) OR (1=1" closed the parenthesis and escaped the user
    // filter, so a delete/update could touch every nick's rows. The
    // same string forwarded to the real provider could carry a
    // subquery oracle over real paths. Validation is therefore a
    // whitelist: balanced parentheses, no statement keywords
    // (SELECT/UNION/ATTACH/PRAGMA/...), no comments/semicolons, and
    // every identifier must be an allowed keyword, function or
    // MediaStore column. Internal columns (user_id, canonical_path,
    // root_path) and sensitive columns (_data, latitude, longitude,
    // xmp) are never allowed in a selection or sort: _data LIKE
    // would otherwise be an oracle over real file paths.
    // ------------------------------------------------------------------

    private static final int MAX_SELECTION_LENGTH = 8192;
    private static final int MAX_SORT_LENGTH = 1024;

    private static final Set<String> SELECTION_KEYWORDS = new HashSet<>();
    private static final Set<String> SELECTION_FUNCTIONS = new HashSet<>();
    private static final Set<String> SELECTION_COLUMNS = new HashSet<>();
    private static final Set<String> TABLE_QUALIFIERS = new HashSet<>();
    private static final Set<String> ID_COLUMNS = new HashSet<>();

    static {
        for (String keyword : new String[]{
                "and", "or", "not", "in", "is", "null", "like", "glob",
                "between", "case", "when", "then", "else", "end", "cast",
                "as", "collate", "escape", "isnull", "notnull", "true",
                "false", "nocase", "rtrim", "binary", "integer", "text",
                "real", "blob", "numeric"}) {
            SELECTION_KEYWORDS.add(keyword);
        }
        for (String function : new String[]{
                "abs", "coalesce", "ifnull", "nullif", "length", "lower",
                "upper", "substr", "round", "typeof", "hex", "trim",
                "count", "max", "min",
                // 1.28: date/string helpers gallery queries use;
                // sensitive columns inside them stay rejected.
                "strftime", "date", "time", "replace", "instr"}) {
            SELECTION_FUNCTIONS.add(function);
        }
        for (String column : new String[]{
                "_id", "image_id", "video_id", "media_type",
                "_display_name", "title", "mime_type", "_size",
                "date_added", "date_modified", "datetaken",
                "relative_path", "bucket_display_name", "bucket_id",
                "width", "height", "duration", "is_pending",
                "orientation", "is_favorite", "is_trashed", "is_download",
                "volume_name", "owner_package_name", "kind", "artist",
                "album", "album_id", "composer", "genre", "track",
                "year", "resolution", "description", "is_drm",
                "document_id", "instance_id", "original_document_id",
                "generation_added", "generation_modified", "group_id",
                "date_expires", "is_editable", "album_artist",
                "author", "bitrate", "capture_framerate", "cd_track_number",
                "compilation", "disc_number", "num_tracks", "writer",
                "is_recording", "recording_id", "owner_package_name",
                // 1.26: plain Files/Images metadata columns gallery
                // queries legitimately filter on; rejecting the whole
                // selection for one of these made the real query return
                // null and the guest grid fall back to the (empty)
                // virtual library. Still no _data/latitude/longitude.
                "parent", "format", "storage_id", "is_private",
                "picasa_id", "mini_thumb_magic", "is_hdr", "is_drm",
                "exposure_time", "f_number", "iso", "focal_length",
                "scene_capture_type",
                // 1.28: remaining plain MediaStore metadata columns.
                "special_format", "is_thumbnail"}) {
            SELECTION_COLUMNS.add(column);
        }
        for (String table : new String[]{
                "media", "files", "images", "video", "thumbnails",
                "downloads", "audio"}) {
            TABLE_QUALIFIERS.add(table);
        }
        ID_COLUMNS.add("_id");
        ID_COLUMNS.add("image_id");
        ID_COLUMNS.add("video_id");
    }

    private static final Pattern IDENTIFIER =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /**
     * Blank out single-quoted string literals, preserving offsets.
     * Returns null for an unterminated literal.
     */
    private static String maskStringLiterals(String text) {
        char[] masked = text.toCharArray();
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
        return inQuote ? null : new String(masked);
    }

    /**
     * True when a guest selection may be spliced into a WHERE clause
     * or forwarded to the real provider. Null/empty is safe.
     */
    public static boolean isSafeSelection(String selection) {
        if (TextUtils.isEmpty(selection)) {
            return true;
        }
        if (selection.length() > MAX_SELECTION_LENGTH) {
            return false;
        }
        String masked = maskStringLiterals(selection);
        if (masked == null) {
            return false;
        }
        // No comments, statement separators, quoted identifiers or
        // bracket quoting: all are escape hatches around the
        // identifier whitelist below.
        if (masked.contains(";") || masked.contains("--")
                || masked.contains("/*") || masked.contains("*/")
                || masked.contains("\"") || masked.contains("`")
                || masked.contains("[") || masked.contains("]")
                || masked.contains("#")) {
            return false;
        }
        int depth = 0;
        for (int i = 0; i < masked.length(); i++) {
            char c = masked.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth < 0) {
                    return false;
                }
            }
        }
        if (depth != 0) {
            return false;
        }
        Matcher matcher = IDENTIFIER.matcher(masked);
        while (matcher.find()) {
            String word = matcher.group().toLowerCase(Locale.ROOT);
            int start = matcher.start();
            int end = matcher.end();
            // Table qualifier "media._id": the qualifier itself is
            // allowed only directly before a dot; the column after
            // the dot is validated on its own iteration.
            int next = end;
            while (next < masked.length() && Character.isWhitespace(masked.charAt(next))) {
                next++;
            }
            if (next < masked.length() && masked.charAt(next) == '.') {
                if (!TABLE_QUALIFIERS.contains(word)) {
                    return false;
                }
                continue;
            }
            if (SELECTION_KEYWORDS.contains(word)
                    || SELECTION_COLUMNS.contains(word)) {
                if (ID_COLUMNS.contains(word)
                        && !isSafeIdColumnContext(masked, start, end)) {
                    return false;
                }
                continue;
            }
            if (SELECTION_FUNCTIONS.contains(word)
                    && next < masked.length() && masked.charAt(next) == '(') {
                continue;
            }
            // Anything else (SELECT, UNION, ATTACH, PRAGMA, GROUP,
            // user_id, canonical_path, _data, latitude, unknown
            // columns/functions) is rejected.
            return false;
        }
        return true;
    }

    /**
     * Id columns may only appear bare, parenthesised, CAST, inside
     * COUNT/MAX/MIN, or shifted by a numeric constant
     * ("image_id+5", "5+image_id"). Any other arithmetic or function
     * wrapping ("image_id*2", "abs(image_id)", "-image_id") would
     * let a guest shift a virtual id onto a real row past the
     * id-mapping rewrites, so the whole selection is rejected.
     */
    private static boolean isSafeIdColumnContext(String masked, int start, int end) {
        int prev = start - 1;
        while (prev >= 0 && Character.isWhitespace(masked.charAt(prev))) {
            prev--;
        }
        // Skip a table qualifier dot: "media._id".
        if (prev >= 0 && masked.charAt(prev) == '.') {
            prev--;
            while (prev >= 0 && (Character.isLetterOrDigit(masked.charAt(prev))
                    || masked.charAt(prev) == '_')) {
                prev--;
            }
            while (prev >= 0 && Character.isWhitespace(masked.charAt(prev))) {
                prev--;
            }
        }
        if (prev >= 0) {
            char before = masked.charAt(prev);
            if (before == '*' || before == '/' || before == '%'
                    || before == '~') {
                return false;
            }
            if (before == '(') {
                // Function argument: only CAST/COUNT/MAX/MIN may wrap
                // an id column.
                int wordEnd = prev - 1;
                while (wordEnd >= 0 && Character.isWhitespace(masked.charAt(wordEnd))) {
                    wordEnd--;
                }
                int wordStart = wordEnd;
                while (wordStart >= 0 && (Character.isLetterOrDigit(masked.charAt(wordStart))
                        || masked.charAt(wordStart) == '_')) {
                    wordStart--;
                }
                String function = masked.substring(wordStart + 1, wordEnd + 1)
                        .toLowerCase(Locale.ROOT);
                if (!function.isEmpty()
                        && !"cast".equals(function) && !"count".equals(function)
                        && !"max".equals(function) && !"min".equals(function)) {
                    return false;
                }
            }
            if (before == '+' || before == '-') {
                // "5+image_id" is a shift; "bucket_id+image_id" and
                // unary "-image_id" are not.
                int operand = prev - 1;
                while (operand >= 0 && Character.isWhitespace(masked.charAt(operand))) {
                    operand--;
                }
                if (operand < 0 || !Character.isDigit(masked.charAt(operand))) {
                    return false;
                }
            }
        }
        int next = end;
        while (next < masked.length() && Character.isWhitespace(masked.charAt(next))) {
            next++;
        }
        if (next < masked.length()) {
            char after = masked.charAt(next);
            if (after == '*' || after == '/' || after == '%') {
                return false;
            }
            if (after == '+' || after == '-') {
                int operand = next + 1;
                while (operand < masked.length()
                        && Character.isWhitespace(masked.charAt(operand))) {
                    operand++;
                }
                if (operand >= masked.length()
                        || !Character.isDigit(masked.charAt(operand))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static final Pattern SORT_LIMIT_SUFFIX = Pattern.compile(
            "(?i)\\blimit\\s+\\d+(?:\\s*,\\s*\\d+|\\s+offset\\s+\\d+)?\\s*$");
    private static final Pattern SORT_TERM = Pattern.compile(
            "(?i)^(?:(?:\\w+)\\.)?(\\w+|count\\s*\\(\\s*(?:\\*|\\w+)\\s*\\)"
                    + "|(?:max|min)\\s*\\(\\s*(?:\\w+\\.)?(\\w+)\\s*\\))"
                    + "(?:\\s+collate\\s+\\w+)?"
                    + "(?:\\s+(?:asc|desc))?"
                    + "(?:\\s+nulls\\s+(?:first|last))?$");

    /**
     * True when a guest sort order is a plain column list (optional
     * COUNT/MAX/MIN aggregate, optional LIMIT/OFFSET suffix) over
     * whitelisted columns. Null/empty is safe.
     */
    public static boolean isSafeSortOrder(String sortOrder) {
        if (TextUtils.isEmpty(sortOrder)) {
            return true;
        }
        if (sortOrder.length() > MAX_SORT_LENGTH) {
            return false;
        }
        String masked = maskStringLiterals(sortOrder);
        if (masked == null || masked.contains(";") || masked.contains("--")
                || masked.contains("/*") || masked.contains("\"")
                || masked.contains("`") || masked.contains("[")) {
            return false;
        }
        String base = SORT_LIMIT_SUFFIX.matcher(masked.trim()).replaceFirst("").trim();
        if (base.isEmpty()) {
            // Pure "LIMIT n" is a valid sort order shape here.
            return SORT_LIMIT_SUFFIX.matcher(masked.trim()).find();
        }
        int depth = 0;
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth < 0) {
                    return false;
                }
            }
        }
        if (depth != 0) {
            return false;
        }
        // Split top-level commas (aggregate parentheses contain none
        // in the allowed shapes, but stay correct anyway).
        int termStart = 0;
        depth = 0;
        for (int i = 0; i <= base.length(); i++) {
            if (i < base.length()) {
                char c = base.charAt(i);
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                }
                if (c != ',' || depth != 0) {
                    continue;
                }
            }
            String term = base.substring(termStart, i).trim();
            termStart = i + 1;
            if (term.isEmpty()) {
                return false;
            }
            Matcher matcher = SORT_TERM.matcher(term);
            if (!matcher.matches()) {
                return false;
            }
            String column = matcher.group(2) != null
                    ? matcher.group(2) : matcher.group(1);
            if (column == null) {
                return false;
            }
            column = column.toLowerCase(Locale.ROOT);
            if (column.startsWith("count")) {
                continue;
            }
            if (!SELECTION_COLUMNS.contains(column)
                    && !"count".equals(column)) {
                return false;
            }
        }
        return true;
    }

    private static final Pattern SORT_LIMIT_CLAUSE = Pattern.compile(
            "(?i)(\\blimit\\s+)(\\d+)((?:\\s*,\\s*|\\s+offset\\s+)(\\d+))?");

    /**
     * Sort order with LIMIT/OFFSET numbers clamped to int range, so
     * a huge guest literal cannot overflow SQLite or wrap negative.
     */
    public static String clampSortLimit(String sortOrder) {
        if (sortOrder == null) {
            return null;
        }
        Matcher matcher = SORT_LIMIT_CLAUSE.matcher(sortOrder);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            String replacement = matcher.group(1)
                    + clampSortNumber(matcher.group(2))
                    + (matcher.group(3) != null
                            ? matcher.group(3).replace(matcher.group(4),
                                    clampSortNumber(matcher.group(4)))
                            : "");
            matcher.appendReplacement(result,
                    Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static String clampSortNumber(String digits) {
        try {
            long value = Long.parseLong(digits);
            return String.valueOf(Math.min(Integer.MAX_VALUE, value));
        } catch (NumberFormatException e) {
            return String.valueOf(Integer.MAX_VALUE);
        }
    }

    /**
     * Clone a ContentProviderOperation with a different URI (and,
     * for a rescan call operation, a forced session user id in the
     * arg with any guest-supplied user_id extra stripped). There is
     * no public API to read back values/selection/back-references,
     * so the clone copies every declared field reflectively; null
     * is returned when that is not possible and the caller must
     * fail closed rather than forward the original URI.
     */
    public static ContentProviderOperation rewriteOperation(
            ContentProviderOperation operation, Uri newUri,
            Integer rescanUserId) {
        if (operation == null || newUri == null) {
            return null;
        }
        try {
            ContentProviderOperation clone =
                    ContentProviderOperation.newInsert(newUri).build();
            for (Field field : ContentProviderOperation.class.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                field.setAccessible(true);
                field.set(clone, field.get(operation));
            }
            Field uriField = ContentProviderOperation.class
                    .getDeclaredField("mUri");
            uriField.setAccessible(true);
            uriField.set(clone, newUri);
            if (rescanUserId != null && operation.isCall()) {
                try {
                    Field methodField = ContentProviderOperation.class
                            .getDeclaredField("mMethod");
                    methodField.setAccessible(true);
                    if ("rescan".equals(methodField.get(clone))) {
                        Field argField = ContentProviderOperation.class
                                .getDeclaredField("mArg");
                        argField.setAccessible(true);
                        argField.set(clone, String.valueOf(rescanUserId));
                        Field extrasField = ContentProviderOperation.class
                                .getDeclaredField("mExtras");
                        extrasField.setAccessible(true);
                        Object extras = extrasField.get(clone);
                        if (extras instanceof Bundle) {
                            Bundle copy = new Bundle((Bundle) extras);
                            copy.remove("user_id");
                            extrasField.set(clone, copy);
                        }
                    }
                } catch (NoSuchFieldException ignored) {
                    // Older operation shape without method/arg fields:
                    // the provider ignores rescan extras anyway.
                }
            }
            return clone;
        } catch (Throwable e) {
            return null;
        }
    }
}
