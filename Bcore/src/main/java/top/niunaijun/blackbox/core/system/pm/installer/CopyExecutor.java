package top.niunaijun.blackbox.core.system.pm.installer;


import java.io.File;
import java.io.IOException;
import java.util.ArrayList;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.pm.BPackageSettings;
import top.niunaijun.blackbox.entity.pm.InstallOption;
import top.niunaijun.blackbox.utils.BzFileUtils;
import top.niunaijun.blackbox.utils.NativeUtils;
import top.niunaijun.blackbox.utils.Slog;


public class CopyExecutor implements Executor {
    private static final String TAG = "CopyExecutor";

    @Override
    public int exec(BPackageSettings ps, InstallOption option, int userId) {
        // 1.13 cross-review (serious): adding a clone from the copy
        // already inside the box installs FROM the in-box base.apk /
        // splits, i.e. source == destination. Copying a file onto
        // itself truncated base.apk to 0 bytes. Every copy below
        // (base, splits, native libs) now skips when the canonical
        // source is the destination, and also when the destination
        // already holds identical content (same size + SHA-256),
        // so a same-version reinstall never rewrites the binary
        // under running instances. A different binary with the same
        // versionCode is treated as a version change (killAll) by
        // BPackageManagerService before this executor runs.
        File destBaseApk = BEnvironment.getBaseApkDir(ps.pkg.packageName);
        File libDir = BEnvironment.getAppLibDir(ps.pkg.packageName);
        boolean libDirPopulated = libDir.isDirectory()
                && libDir.list() != null && libDir.list().length > 0;
        try {
            if (!option.isFlag(InstallOption.FLAG_SYSTEM)) {
                File baseSource = new File(ps.pkg.baseCodePath);
                if (BzFileUtils.sameCanonicalFile(baseSource, destBaseApk)
                        && libDirPopulated) {
                    Slog.i(TAG, "base already in box, skip native lib copy: "
                            + ps.pkg.packageName);
                } else {
                    NativeUtils.copyNativeLib(baseSource, libDir);
                }
                if (ps.pkg.applicationInfo != null && ps.pkg.applicationInfo.splitSourceDirs != null) {
                    File splitDir = BEnvironment.getSplitApkDir(ps.pkg.packageName);
                    for (String split : ps.pkg.applicationInfo.splitSourceDirs) {
                        if (split == null || split.length() == 0) {
                            continue;
                        }
                        File splitFile = new File(split);
                        File destSplit = new File(splitDir, splitFile.getName());
                        if (BzFileUtils.sameCanonicalFile(splitFile, destSplit)
                                && libDirPopulated) {
                            continue;
                        }
                        try {
                            NativeUtils.copyNativeLib(splitFile, libDir);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
            return -1;
        }
        if (option.isFlag(InstallOption.FLAG_STORAGE)) {

            File origFile = new File(ps.pkg.baseCodePath);
            File newFile = destBaseApk;
            try {
                if (BzFileUtils.sameCanonicalFile(origFile, newFile)) {
                    Slog.i(TAG, "base.apk source is destination, skip copy: "
                            + ps.pkg.packageName);
                } else if (BzFileUtils.sameContent(origFile, newFile)) {
                    Slog.i(TAG, "base.apk identical (size+hash), skip copy: "
                            + ps.pkg.packageName);
                } else {
                    // Destination may be the read-only base.apk of a
                    // previous install; make it writable for the
                    // replacement, restored to read-only below.
                    if (newFile.exists()) {
                        newFile.setWritable(true);
                    }
                    if (option.isFlag(InstallOption.FLAG_URI_FILE)) {
                        boolean b = BzFileUtils.renameTo(origFile, newFile);
                        if (!b) {
                            BzFileUtils.copyFile(origFile, newFile);
                        }
                    } else {
                        BzFileUtils.copyFile(origFile, newFile);
                    }
                }
                newFile.setReadOnly();

                ps.pkg.baseCodePath = newFile.getAbsolutePath();
            } catch (IOException e) {
                e.printStackTrace();
                return -1;
            }

            if (ps.pkg.applicationInfo != null && ps.pkg.applicationInfo.splitSourceDirs != null
                    && ps.pkg.applicationInfo.splitSourceDirs.length > 0) {
                try {
                    File splitDir = BEnvironment.getSplitApkDir(ps.pkg.packageName);
                    BzFileUtils.mkdirs(splitDir);

                    ArrayList<String> newSplitPaths = new ArrayList<>();
                    for (String split : ps.pkg.applicationInfo.splitSourceDirs) {
                        if (split == null || split.length() == 0) {
                            continue;
                        }
                        File splitFile = new File(split);
                        if (!splitFile.exists()) {
                            Slog.w(TAG, "split missing, skip: " + split);
                            continue;
                        }
                        File copied = new File(splitDir, splitFile.getName());
                        try {
                            if (BzFileUtils.sameCanonicalFile(splitFile, copied)) {
                                Slog.i(TAG, "split source is destination, skip copy: "
                                        + splitFile.getName());
                            } else if (BzFileUtils.sameContent(splitFile, copied)) {
                                Slog.i(TAG, "split identical (size+hash), skip copy: "
                                        + splitFile.getName());
                            } else {
                                if (copied.exists()) {
                                    copied.setWritable(true);
                                }
                                BzFileUtils.copyFile(splitFile, copied);
                            }
                            copied.setReadOnly();
                            newSplitPaths.add(copied.getAbsolutePath());
                        } catch (IOException ignored) {
                        }
                    }

                    if (!newSplitPaths.isEmpty()) {
                        ps.pkg.applicationInfo.splitSourceDirs = newSplitPaths.toArray(new String[0]);
                        ps.pkg.applicationInfo.splitPublicSourceDirs = ps.pkg.applicationInfo.splitSourceDirs;
                        Slog.i(TAG, "copied splits: pkg=" + ps.pkg.packageName + " count=" + newSplitPaths.size());
                    }
                } catch (Throwable ignored) {
                }
            }
        } else if (option.isFlag(InstallOption.FLAG_SYSTEM)) {

        }
        return 0;
    }
}
