package top.niunaijun.blackbox.fake.service.context.providers;

import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.IInterface;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.fake.hook.ClassInvocationStub;
import top.niunaijun.blackbox.media.BlackBoxMediaContract;
import top.niunaijun.blackbox.utils.AttributionSourceUtils;
import top.niunaijun.blackbox.utils.Slog;

public class VirtualMediaProviderStub extends ClassInvocationStub implements BContentProvider {
    private static final String TAG = "VirtualMediaProviderStub";
    private static final ConcurrentHashMap<String, AtomicInteger> DIAG_COUNTS =
            new ConcurrentHashMap<>();
    private IInterface mBase;

    @Override
    public IInterface wrapper(IInterface contentProviderProxy, String appPkg) {
        mBase = contentProviderProxy;
        injectHook();
        return (IInterface) getProxyInvocation();
    }

    @Override
    protected Object getWho() {
        return mBase;
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
    }

    @Override
    protected void onBindMethod() {
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String methodName = method.getName();
        if ("asBinder".equals(methodName)) {
            return invokeBase(method, args);
        }

        AttributionSourceUtils.fixAttributionSourceInArgs(args);
        Uri uriArg = null;
        String modeOrMime = null;
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                Object arg = args[i];
                if (arg instanceof Uri) {
                    Uri uri = (Uri) arg;
                    uriArg = uri;
                    // Only media/private URIs are ours to rewrite; leave
                    // any other authority untouched. toPrivateUri is
                    // idempotent, so an already-private URI is safe.
                    if (BlackBoxMediaContract.PUBLIC_AUTHORITY.equals(uri.getAuthority())
                            || BlackBoxMediaContract.getPrivateAuthority()
                            .equals(uri.getAuthority())) {
                        args[i] = BlackBoxMediaContract.toPrivateUri(
                                uri, BActivityThread.getUserId());
                    }
                } else if (arg instanceof String) {
                    if (("call".equals(methodName)
                            || "applyBatch".equals(methodName)) && i <= 2
                            && BlackBoxMediaContract.PUBLIC_AUTHORITY.equals(arg)) {
                        // IContentProvider.call/applyBatch(callingPkg,
                        // authority, ...) or older forms without the
                        // package: the guest means the media provider,
                        // which for it is the private BlackBox provider.
                        // Without this, applyBatch operations landed
                        // with no session user and fell back to user 0.
                        args[i] = BlackBoxMediaContract.getPrivateAuthority();
                    } else if (("openFile".equals(methodName)
                            || "openAssetFile".equals(methodName)
                            || "openTypedAssetFile".equals(methodName))
                            && modeOrMime == null) {
                        // First String after the Uri is mode / mimeType.
                        modeOrMime = (String) arg;
                    }
                }
            }
        }

        if (args != null && "call".equals(methodName)) {
            rewriteRescanCall(args);
        }
        if (args != null && "applyBatch".equals(methodName)) {
            rewriteApplyBatch(args);
        }

        // Data-path methods only, at debug level (off by default):
        // per-query info logging flooded logcat in picker scrolling.
        // Failures stay at warn so real problems remain visible.
        boolean loggable = "query".equals(methodName)
                || "getType".equals(methodName)
                || "loadThumbnail".equals(methodName)
                || "insert".equals(methodName)
                || "update".equals(methodName)
                || "delete".equals(methodName)
                || "bulkInsert".equals(methodName)
                || "applyBatch".equals(methodName)
                || "call".equals(methodName)
                || "openFile".equals(methodName)
                || "openAssetFile".equals(methodName)
                || "openTypedAssetFile".equals(methodName);
        boolean sampled = loggable && shouldLogDiag(methodName);
        try {
            Object result = invokeBase(method, args);
            // 1.30: guest-side file log of EVERY media query (shape
            // + row count), so a grid query that never reaches the
            // provider is distinguishable from one returning 0 rows.
            if ("query".equals(methodName)) {
                try {
                    StringBuilder shape = new StringBuilder();
                    if (args != null) {
                        for (Object arg : args) {
                            if (arg instanceof String[]) {
                                shape.append(" arr=").append(java.util.Arrays.toString((String[]) arg));
                            } else if (arg instanceof Bundle) {
                                Bundle bundle = (Bundle) arg;
                                shape.append(" bundleKeys=").append(bundle.keySet());
                                for (String key : bundle.keySet()) {
                                    Object value = bundle.get(key);
                                    shape.append(" ").append(key).append("=")
                                            .append(value instanceof String[]
                                                    ? java.util.Arrays.toString((String[]) value)
                                                    : String.valueOf(value));
                                }
                            } else if (arg instanceof String) {
                                shape.append(" str=").append(arg);
                            }
                        }
                    }
                    top.niunaijun.blackbox.fake.PickerIntentRouter.diagFile(
                            "stub query seg=" + segmentShape(uriArg)
                            + " rows=" + (result instanceof Cursor
                                    ? ((Cursor) result).getCount() : -1)
                            + " cols=" + (result instanceof Cursor
                                    ? java.util.Arrays.toString(((Cursor) result).getColumnNames()) : "null")
                            + shape);
                } catch (Throwable ignored) {
                }
            }
            if (sampled) {
                // Diag: method + sanitised segment shape only --
                // never the item id, file name, mode/mime verbatim
                // or selection literals. Sampled (first 20 per
                // method, then 1-in-100) so picker scrolling does
                // not flood logcat.
                Slog.i("BBXMediaDiag", "stub " + methodName
                        + " seg=" + segmentShape(uriArg)
                        + (modeOrMime != null
                                ? " mode/mime=" + diagModeOrMime(modeOrMime) : "")
                        + " -> " + describeResult(result));
            }
            if (result instanceof Uri) {
                return BlackBoxMediaContract.toPublicUri((Uri) result);
            }
            if (result instanceof ContentProviderResult[]) {
                return publicBatchResults((ContentProviderResult[]) result);
            }
            return result;
        } catch (Throwable e) {
            if ("query".equals(methodName)) {
                top.niunaijun.blackbox.fake.PickerIntentRouter.diagFile(
                        "stub query EX seg=" + segmentShape(uriArg)
                        + " " + e.getClass().getSimpleName());
            }
            if (loggable) {
                Slog.i("BBXMediaDiag", "stub " + methodName
                        + " seg=" + segmentShape(uriArg)
                        + (modeOrMime != null
                                ? " mode/mime=" + diagModeOrMime(modeOrMime) : "")
                        + " -> EX " + e.getClass().getSimpleName());
                Slog.w(TAG, methodName + " seg=" + segmentShape(uriArg)
                        + " failed: " + e.getClass().getSimpleName());
            }
            throw e;
        }
    }

    private static final Set<String> DIAG_SEGMENTS = new HashSet<>();
    static {
        for (String segment : new String[]{
                "external", "external_primary", "images", "video",
                "media", "thumbnails", "file", "downloads", "audio",
                "albums", "playlists", "genres", "artists"}) {
            DIAG_SEGMENTS.add(segment);
        }
    }

    /**
     * Path shape without ids or guest text: only whitelisted
     * MediaStore segment names survive; anything else (file names,
     * bucket names, search terms) becomes "other".
     */
    private static String segmentShape(Uri uri) {
        if (uri == null) {
            return "none";
        }
        List<String> segments = uri.getPathSegments();
        StringBuilder shape = new StringBuilder();
        for (int i = 0; i < segments.size(); i++) {
            String segment = segments.get(i);
            if (shape.length() > 0) {
                shape.append('/');
            }
            if (segment.matches("-?\\d+")) {
                shape.append("item");
            } else if (DIAG_SEGMENTS.contains(segment)) {
                shape.append(segment);
            } else {
                shape.append("other");
            }
        }
        if (segments.isEmpty()
                || !segments.get(segments.size() - 1).matches("-?\\d+")) {
            shape.append("/collection");
        }
        return shape.toString();
    }

    /** Mode/mime for diag: whitelisted modes, mime category only. */
    private static String diagModeOrMime(String modeOrMime) {
        switch (modeOrMime) {
            case "r":
            case "rt":
            case "w":
            case "wa":
            case "rw":
            case "rwt":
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

    private static boolean shouldLogDiag(String methodName) {
        AtomicInteger counter = DIAG_COUNTS.get(methodName);
        if (counter == null) {
            counter = new AtomicInteger();
            DIAG_COUNTS.put(methodName, counter);
        }
        int n = counter.incrementAndGet();
        return n <= 20 || n % 100 == 0;
    }

    /**
     * Rescan call: encode the session user in arg (the provider
     * ignores the guest-controlled user_id extra) and strip that
     * extra so it cannot be mistaken for authority downstream.
     * IContentProvider.call shapes vary by API level; locate the
     * "rescan" method string, then arg is the next String and
     * extras the following Bundle.
     */
    private static void rewriteRescanCall(Object[] args) {
        for (int i = 0; i < args.length; i++) {
            if (!"rescan".equals(args[i])) {
                continue;
            }
            for (int j = i + 1; j < args.length; j++) {
                if (args[j] instanceof String || args[j] == null) {
                    args[j] = String.valueOf(BActivityThread.getUserId());
                    break;
                }
            }
            for (int j = i + 1; j < args.length; j++) {
                if (args[j] instanceof Bundle) {
                    Bundle copy = new Bundle((Bundle) args[j]);
                    copy.remove("user_id");
                    args[j] = copy;
                    break;
                }
            }
            return;
        }
    }

    /**
     * Rewrite every media operation URI in an applyBatch to the
     * private authority carrying the session user. An operation
     * that cannot be cloned fails the batch closed instead of
     * landing on user 0 / another nick.
     */
    @SuppressWarnings("unchecked")
    private static void rewriteApplyBatch(Object[] args) {
        int sessionUser = BActivityThread.getUserId();
        for (int i = 0; i < args.length; i++) {
            if (!(args[i] instanceof ArrayList)) {
                continue;
            }
            ArrayList<?> raw = (ArrayList<?>) args[i];
            ArrayList<ContentProviderOperation> rewritten =
                    new ArrayList<>(raw.size());
            for (Object item : raw) {
                if (!(item instanceof ContentProviderOperation)) {
                    rewritten.add((ContentProviderOperation) item);
                    continue;
                }
                ContentProviderOperation operation =
                        (ContentProviderOperation) item;
                Uri uri = operation.getUri();
                if (uri == null
                        || (!BlackBoxMediaContract.PUBLIC_AUTHORITY
                                .equals(uri.getAuthority())
                                && !BlackBoxMediaContract.getPrivateAuthority()
                                .equals(uri.getAuthority()))) {
                    rewritten.add(operation);
                    continue;
                }
                ContentProviderOperation clone = BlackBoxMediaContract
                        .rewriteOperation(operation,
                                BlackBoxMediaContract.toPrivateUri(
                                        uri, sessionUser),
                                sessionUser);
                if (clone == null) {
                    throw new IllegalStateException(
                            "applyBatch operation rewrite failed");
                }
                rewritten.add(clone);
            }
            args[i] = rewritten;
        }
    }

    /** Batch results with private URIs converted back to public. */
    private static ContentProviderResult[] publicBatchResults(
            ContentProviderResult[] results) {
        ContentProviderResult[] converted =
                new ContentProviderResult[results.length];
        for (int i = 0; i < results.length; i++) {
            ContentProviderResult result = results[i];
            if (result != null && result.uri != null
                    && BlackBoxMediaContract.getPrivateAuthority()
                            .equals(result.uri.getAuthority())) {
                converted[i] = new ContentProviderResult(
                        BlackBoxMediaContract.toPublicUri(result.uri));
            } else {
                converted[i] = result;
            }
        }
        return converted;
    }

    /** Unwrap reflection so the guest sees the provider's real error. */
    private Object invokeBase(Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(mBase, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            throw cause != null ? cause : e;
        }
    }

    private static String describeResult(Object result) {
        if (result == null) {
            return "null";
        }
        if (result instanceof Cursor) {
            // No getCount(): it can force the provider to materialize
            // the whole result just for a log line.
            return "cursor";
        }
        if (result instanceof Uri) {
            return "uri:" + segmentShape((Uri) result);
        }
        if (result instanceof Number || result instanceof Boolean) {
            return String.valueOf(result);
        }
        if (result instanceof String) {
            return "string";
        }
        return result.getClass().getSimpleName();
    }
}
