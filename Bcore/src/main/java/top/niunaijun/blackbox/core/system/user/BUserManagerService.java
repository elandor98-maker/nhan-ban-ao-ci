package top.niunaijun.blackbox.core.system.user;

import android.os.Parcel;
import android.os.RemoteException;

import androidx.core.util.AtomicFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.ISystemService;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.utils.CloseUtils;
import top.niunaijun.blackbox.utils.BzFileUtils;


public class BUserManagerService extends IBUserManagerService.Stub implements ISystemService {
    private static BUserManagerService sService = new BUserManagerService();
    public final HashMap<Integer, BUserInfo> mUsers = new HashMap<>();
    public final Object mUserLock = new Object();
    // Nhan Ban Ao 1.37: whether user.conf has been loaded into
    // mUsers in this process. On device the registry ended up with
    // only user 0 while 6 clones lived in other spaces — every
    // core query is gated on the user existing, so those clones
    // vanished from the grid. One way that happens: a create/save
    // runs before systemReady's scan (or after a failed scan) and
    // saveUserInfoLocked overwrites user.conf with the partial
    // in-memory map. Guard every entry point with a lazy scan and
    // never let a save shrink the on-disk registry without first
    // keeping a copy of the fuller file.
    private volatile boolean mScanned = false;

    public static BUserManagerService get() {
        return sService;
    }

    @Override
    public void systemReady() {
        scanUserL();
    }

    private void ensureScanned() {
        if (mScanned) return;
        synchronized (mUserLock) {
            if (!mScanned) {
                scanUserL();
            }
        }
    }

    @Override
    public BUserInfo getUserInfo(int userId) {
        ensureScanned();
        synchronized (mUserLock) {
            return mUsers.get(userId);
        }
    }

    @Override
    public boolean exists(int userId) {
        ensureScanned();
        synchronized (mUsers) {
            return mUsers.get(userId) != null;
        }
    }

    @Override
    public BUserInfo createUser(int userId) throws RemoteException {
        ensureScanned();
        synchronized (mUserLock) {
            if (exists(userId)) {
                return getUserInfo(userId);
            }
            return createUserLocked(userId);
        }
    }

    @Override
    public List<BUserInfo> getUsers() {
        ensureScanned();
        synchronized (mUsers) {
            ArrayList<BUserInfo> bUsers = new ArrayList<>();
            for (BUserInfo value : mUsers.values()) {
                if (value.id >= 0) {
                    bUsers.add(value);
                }
            }
            return bUsers;
        }
    }

    public List<BUserInfo> getAllUsers() {
        ensureScanned();
        synchronized (mUsers) {
            return new ArrayList<>(mUsers.values());
        }
    }

    @Override
    public void deleteUser(int userId) throws RemoteException {
        ensureScanned();
        synchronized (mUserLock) {
            synchronized (mUsers) {
                BPackageManagerService.get().deleteUser(userId);

                mUsers.remove(userId);
                saveUserInfoLocked();
                BzFileUtils.deleteDir(BEnvironment.getUserDir(userId));
                BzFileUtils.deleteDir(BEnvironment.getExternalUserDir(userId));
            }
        }
    }

    private BUserInfo createUserLocked(int userId) {
        BUserInfo bUserInfo = new BUserInfo();
        bUserInfo.id = userId;
        bUserInfo.status = BUserStatus.ENABLE;
        mUsers.put(userId, bUserInfo);
        synchronized (mUsers) {
            saveUserInfoLocked();
        }
        return bUserInfo;
    }

    private void saveUserInfoLocked() {
        // 1.37: if the on-disk registry knows MORE users than the
        // in-memory map we are about to write, keep a copy of the
        // fuller file first (user.conf.prev) so a partial-map save
        // can never silently destroy the only record of the other
        // spaces. A deliberate deleteUser also lands here — the
        // backup is then just a harmless previous version.
        try {
            File conf = BEnvironment.getUserInfoConf();
            if (conf.exists()) {
                ArrayList<BUserInfo> onDisk = loadUsersFromConf(conf);
                if (onDisk != null && onDisk.size() > mUsers.size()) {
                    BzFileUtils.copyFile(conf,
                            new File(conf.getParentFile(), "user.conf.prev"));
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        Parcel parcel = Parcel.obtain();
        AtomicFile atomicFile = new AtomicFile(BEnvironment.getUserInfoConf());
        FileOutputStream fileOutputStream = null;
        try {
            ArrayList<BUserInfo> bUsers = new ArrayList<>(mUsers.values());
            parcel.writeTypedList(bUsers);
            try {
                fileOutputStream = atomicFile.startWrite();
                BzFileUtils.writeParcelToOutput(parcel, fileOutputStream);
                atomicFile.finishWrite(fileOutputStream);
            } catch (IOException e) {
                e.printStackTrace();
                atomicFile.failWrite(fileOutputStream);
            } finally {
                CloseUtils.close(fileOutputStream);
            }
        } finally {
            parcel.recycle();
        }
    }

    private ArrayList<BUserInfo> loadUsersFromConf(File userInfoConf) {
        Parcel parcel = Parcel.obtain();
        InputStream is = null;
        try {
            if (!userInfoConf.exists()) {
                return null;
            }
            is = new FileInputStream(userInfoConf);
            byte[] bytes = BzFileUtils.toByteArray(is);
            parcel.unmarshall(bytes, 0, bytes.length);
            parcel.setDataPosition(0);
            return parcel.createTypedArrayList(BUserInfo.CREATOR);
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        } finally {
            parcel.recycle();
            CloseUtils.close(is);
        }
    }

    private void scanUserL() {
        synchronized (mUserLock) {
            try {
                ArrayList<BUserInfo> loadUsers =
                        loadUsersFromConf(BEnvironment.getUserInfoConf());
                // 1.37: fall back to the pre-shrink backup when the
                // main conf is missing/unreadable/empty but a fuller
                // copy survives.
                if (loadUsers == null || loadUsers.isEmpty()) {
                    File prev = new File(BEnvironment.getSystemDir(), "user.conf.prev");
                    ArrayList<BUserInfo> prevUsers = loadUsersFromConf(prev);
                    if (prevUsers != null && !prevUsers.isEmpty()) {
                        loadUsers = prevUsers;
                    }
                }
                if (loadUsers == null) {
                    // No conf at all: a genuinely fresh box. Mark
                    // scanned so creates can proceed and persist.
                    mScanned = true;
                    return;
                }
                synchronized (mUsers) {
                    // 1.37: merge, never clear — a user created in
                    // this process before the scan ran must not be
                    // dropped by the scan landing after it.
                    for (BUserInfo loadUser : loadUsers) {
                        if (!mUsers.containsKey(loadUser.id)) {
                            mUsers.put(loadUser.id, loadUser);
                        }
                    }
                }
                mScanned = true;
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
    }
}
