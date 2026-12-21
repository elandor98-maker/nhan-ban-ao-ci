package top.niunaijun.blackbox.core;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.os.Process;
import android.text.TextUtils;

import java.io.File;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import top.niunaijun.blackbox.BlackBoxCore;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.utils.BzFileUtils;
import top.niunaijun.blackbox.utils.TrieTree;


@SuppressLint("SdCardPath")
public class IOCore {
    public static final String TAG = "IOCore";

    private static final IOCore sIOCore = new IOCore();
    private static final TrieTree mTrieTree = new TrieTree();
    private final Map<String, String> mRedirectMap = new LinkedHashMap<>();

    private static final Map<String, Map<String, String>> sCachePackageRedirect = new HashMap<>();

    public static IOCore get() {
        return sIOCore;
    }

    
    public void addRedirect(String origPath, String redirectPath) {
        if (TextUtils.isEmpty(origPath) || TextUtils.isEmpty(redirectPath) || mRedirectMap.get(origPath) != null)
            return;
        
        mTrieTree.add(origPath);
        mRedirectMap.put(origPath, redirectPath);
        File redirectFile = new File(redirectPath);
        if (!redirectFile.exists()) {
            BzFileUtils.mkdirs(redirectPath);
        }
        NativeCore.addIORule(origPath, redirectPath);
    }

    /**
     * True when {@code key} is a whole path prefix of {@code path}
     * (exact match or followed by '/'), so "/sdcard" never matches
     * "/sdcard2/..." and "/system/bin/su" never matches ".../sudo".
     */
    private static boolean isPathPrefix(String path, String key) {
        return path.equals(key)
                || (path.startsWith(key) && path.charAt(key.length()) == '/');
    }

    /**
     * Lexically resolve "." and ".." segments (and duplicate
     * slashes) without touching the filesystem. 1.13 cross-review:
     * the old bypass was {@code path.contains("/blackbox/")}, so
     * "/sdcard/blackbox/../Pictures/x" skipped redirection and the
     * kernel resolved it to the REAL Pictures directory. Every
     * path is normalized before any bypass or rule matching now.
     */
    static String normalizePath(String path) {
        boolean absolute = path.startsWith("/");
        java.util.ArrayDeque<String> segments = new java.util.ArrayDeque<>();
        for (String segment : path.split("/")) {
            if (segment.isEmpty() || segment.equals(".")) {
                continue;
            }
            if (segment.equals("..")) {
                if (!segments.isEmpty()
                        && !segments.peekLast().equals("..")) {
                    segments.pollLast();
                } else if (!absolute) {
                    segments.addLast(segment);
                }
                // Absolute path: ".." at the root stays at the root.
            } else {
                segments.addLast(segment);
            }
        }
        String joined = String.join("/", segments);
        if (absolute) {
            return "/" + joined;
        }
        return joined.isEmpty() ? "." : joined;
    }

    // Canonical virtual roots, resolved once. The external root may
    // be null when external storage is unavailable.
    private static volatile String[] sCanonicalVirtualRoots;

    private static String[] canonicalVirtualRoots() {
        String[] roots = sCanonicalVirtualRoots;
        if (roots == null) {
            synchronized (IOCore.class) {
                roots = sCanonicalVirtualRoots;
                if (roots == null) {
                    java.util.List<String> resolved = new java.util.ArrayList<>();
                    try {
                        File virtualRoot = BEnvironment.getVirtualRoot();
                        if (virtualRoot != null) {
                            resolved.add(virtualRoot.getCanonicalPath());
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        File externalRoot = BEnvironment.getExternalVirtualRoot();
                        if (externalRoot != null) {
                            resolved.add(externalRoot.getCanonicalPath());
                        }
                    } catch (Throwable ignored) {
                    }
                    roots = resolved.toArray(new String[0]);
                    sCanonicalVirtualRoots = roots;
                }
            }
        }
        return roots;
    }

    /**
     * True only when the normalized path really is inside the
     * virtual tree: its canonical form (existing symlink
     * components resolved) must lie under the canonical virtual
     * root or external virtual root. Merely containing a
     * "/blackbox/" segment somewhere is not enough anymore.
     */
    private static boolean isInsideVirtualRoot(String normalizedPath) {
        // Cheap gate first: paths that never claim to be in the box
        // skip the canonicalization entirely.
        boolean claimsVirtual = normalizedPath.contains("/blackbox/")
                || normalizedPath.endsWith("/blackbox");
        String[] roots = canonicalVirtualRoots();
        if (!claimsVirtual) {
            for (String root : roots) {
                if (isPathPrefix(normalizedPath, root)) {
                    claimsVirtual = true;
                    break;
                }
            }
        }
        if (!claimsVirtual || roots.length == 0) {
            return false;
        }
        String canonical;
        try {
            canonical = new File(normalizedPath).getCanonicalPath();
        } catch (Throwable e) {
            return false;
        }
        for (String root : roots) {
            if (isPathPrefix(canonical, root)) {
                return true;
            }
        }
        return false;
    }

    public String redirectPath(String path) {
        if (TextUtils.isEmpty(path))
            return path;
        String normalized = normalizePath(path);
        if (isInsideVirtualRoot(normalized)) {
            return normalized;
        }
        // 1.12: the old Pictures "blacklist" returned the matched
        // prefix itself ("/sdcard/Pictures"), truncating every path
        // under Pictures to the directory -- files there could never
        // be opened by path. Pictures now redirects like any other
        // external path, into the virtual tree: full path preserved,
        // isolation unchanged (the guest still cannot reach the real
        // Pictures directory by path; real photos reach it only as
        // read-only mirror copies via the media provider).
        String key = mTrieTree.search(normalized);
        if (!TextUtils.isEmpty(key) && isPathPrefix(normalized, key)) {
            String target = mRedirectMap.get(key);
            if (target != null)
                return target + normalized.substring(key.length());
        }

        return normalized;
    }

    public File redirectPath(File path) {
        if (path == null)
            return null;
        String pathStr = path.getAbsolutePath();
        return new File(redirectPath(pathStr));
    }

    public String redirectPath(String path, Map<String, String> rule) {
        if (TextUtils.isEmpty(path))
            return path;
        // Same guard as redirectPath(String): a path already inside
        // the virtual tree (mirror copies included) must never be
        // redirected a second time through a caller-supplied rule --
        // but only when it really is inside after normalization,
        // not when it merely contains "/blackbox/" before a "..".
        String normalized = normalizePath(path);
        if (isInsideVirtualRoot(normalized)) {
            return normalized;
        }

        String key = mTrieTree.search(normalized);
        if (!TextUtils.isEmpty(key) && isPathPrefix(normalized, key)) {
            String target = rule.get(key);
            if (target != null)
                return target + normalized.substring(key.length());
        }

        return normalized;
    }

    public File redirectPath(File path, Map<String, String> rule) {
        if (path == null)
            return null;
        String pathStr = path.getAbsolutePath();
        return new File(redirectPath(pathStr, rule));
    }

    

    public void enableRedirect(Context context) {
        Map<String, String> rule = new LinkedHashMap<>();
        String packageName = context.getPackageName();

        try {
            ApplicationInfo packageInfo = BlackBoxCore.getBPackageManager().getApplicationInfo(packageName, PackageManager.GET_META_DATA, BlackBoxCore.getUserId());
            int systemUserId = BlackBoxCore.getHostUserId();
            rule.put(String.format("/data/data/%s/lib", packageName), packageInfo.nativeLibraryDir);
            rule.put(String.format("/data/user/%d/%s/lib", systemUserId, packageName), packageInfo.nativeLibraryDir);

            rule.put(String.format("/data/data/%s", packageName), packageInfo.dataDir);
            rule.put(String.format("/data/user/%d/%s", systemUserId, packageName), packageInfo.dataDir);

            
            File profilesRoot = new File(BEnvironment.getVirtualRoot(), "profiles");
            BzFileUtils.mkdirs(profilesRoot.getAbsolutePath());
            
            rule.put("/data/misc/profiles", profilesRoot.getAbsolutePath());

            File profilesCurDir = new File(profilesRoot, String.format("cur/%d/%s", BlackBoxCore.getUserId(), packageName));
            File profilesRefDir = new File(profilesRoot, String.format("ref/%d/%s", BlackBoxCore.getUserId(), packageName));
            BzFileUtils.mkdirs(profilesCurDir.getAbsolutePath());
            BzFileUtils.mkdirs(profilesRefDir.getAbsolutePath());
            rule.put(String.format("/data/misc/profiles/cur/%d/%s", BlackBoxCore.getUserId(), packageName), profilesCurDir.getAbsolutePath());
            rule.put(String.format("/data/misc/profiles/ref/%d/%s", BlackBoxCore.getUserId(), packageName), profilesRefDir.getAbsolutePath());

            if (BlackBoxCore.getContext().getExternalCacheDir() != null && context.getExternalCacheDir() != null) {
                File external = BEnvironment.getExternalUserDir(BlackBoxCore.getUserId());

                
                rule.put("/sdcard", external.getAbsolutePath());
                rule.put(String.format("/storage/emulated/%d", systemUserId), external.getAbsolutePath());

                // No Pictures blacklist (see redirectPath): it truncated
                // paths. /sdcard/Pictures/... redirects into the
                // virtual tree like every other external path.
            }
            if (BlackBoxCore.get().isHideRoot()) {
                hideRoot(rule);
            }
            proc(rule);
        } catch (Exception e) {
            e.printStackTrace();
        }
        for (String key : rule.keySet()) {
            get().addRedirect(key, rule.get(key));
        }
        NativeCore.enableIO();
    }

    private void hideRoot(Map<String, String> rule) {
        rule.put("/system/app/Superuser.apk", "/system/app/Superuser.apk-fake");
        rule.put("/sbin/su", "/sbin/su-fake");
        rule.put("/system/bin/su", "/system/bin/su-fake");
        rule.put("/system/xbin/su", "/system/xbin/su-fake");
        rule.put("/data/local/xbin/su", "/data/local/xbin/su-fake");
        rule.put("/data/local/bin/su", "/data/local/bin/su-fake");
        rule.put("/system/sd/xbin/su", "/system/sd/xbin/su-fake");
        rule.put("/system/bin/failsafe/su", "/system/bin/failsafe/su-fake");
        rule.put("/data/local/su", "/data/local/su-fake");
        rule.put("/su/bin/su", "/su/bin/su-fake");
    }

    private void proc(Map<String, String> rule) {
        int appPid = BlackBoxCore.getAppPid();
        int pid = Process.myPid();
        String selfProc = "/proc/self/";
        String proc = "/proc/" + pid + "/";

        String cmdline = new File(BEnvironment.getProcDir(appPid), "cmdline").getAbsolutePath();
        rule.put(proc + "cmdline", cmdline);
        rule.put(selfProc + "cmdline", cmdline);
    }
}
