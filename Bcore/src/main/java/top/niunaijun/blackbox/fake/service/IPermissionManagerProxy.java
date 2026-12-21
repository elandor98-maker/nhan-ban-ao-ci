package top.niunaijun.blackbox.fake.service;

import java.lang.reflect.Method;

import black.android.app.BRActivityThread;
import black.android.os.BRServiceManager;
import black.android.permission.BRIPermissionManagerStub;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.fake.service.base.ValueMethodProxy;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.BuildCompat;


/**
 * Proxy for the "permissionmgr" service (IPermissionManager, Android 11+).
 *
 * Nhan Ban Ao 1.8: this is the service guest permission checks actually go
 * through on modern Android (PackageManager.checkPermission and
 * Context.checkSelfPermission via PermissionManager), but it previously had
 * no checkPermission/checkUidPermission hook, so the raw call reached the
 * system with the guest package name / virtual uid and always answered
 * DENIED for media/camera even when the host already held them. All hooks
 * below sync the guest-visible state to the real host state; see
 * {@link HostPermissionSync}.
 */
public class IPermissionManagerProxy extends BinderInvocationStub {
    public static final String TAG = "IPermissionManagerProxy";

    private static final String P = "permissionmgr";

    public IPermissionManagerProxy() {
        super(BRServiceManager.get().getService(P));
    }

    @Override
    protected Object getWho() {
        return BRIPermissionManagerStub.get().asInterface(BRServiceManager.get().getService(P));
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService("permissionmgr");
        BRActivityThread.getWithException()._set_sPermissionManager(proxyInvocation);

    }

    @Override
    protected void onBindMethod() {
        super.onBindMethod();
        addMethodHook(new ValueMethodProxy("addPermissionAsync", true));
        addMethodHook(new ValueMethodProxy("addPermission", true));
        addMethodHook(new ValueMethodProxy("performDexOpt", true));
        addMethodHook(new ValueMethodProxy("performDexOptIfNeeded", false));
        addMethodHook(new ValueMethodProxy("performDexOptSecondary", true));
        addMethodHook(new ValueMethodProxy("addOnPermissionsChangeListener", 0));
        addMethodHook(new ValueMethodProxy("removeOnPermissionsChangeListener", 0));
        addMethodHook(new ValueMethodProxy("checkDeviceIdentifierAccess", false));
        if (BuildCompat.isOreo()) {
            addMethodHook(new ValueMethodProxy("notifyDexLoad", 0));
            addMethodHook(new ValueMethodProxy("notifyPackageUse", 0));
            addMethodHook(new ValueMethodProxy("setInstantAppCookie", false));
            addMethodHook(new ValueMethodProxy("isInstantApp", false));
        }
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    // checkPermission(String permName, String pkgName, int userId)
    @ProxyMethod("checkPermission")
    public static class CheckPermission extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (args == null || args.length < 2
                    || !(args[0] instanceof String) || !(args[1] instanceof String)) {
                return method.invoke(who, args);
            }
            String permission = (String) args[0];
            String packageName = (String) args[1];
            if (HostPermissionSync.isQueryingHost()
                    || !HostPermissionSync.isGuestPackage(packageName)) {
                // Querying the host state ourselves (or a real package):
                // forward raw, but a host-package query must use the host
                // user id, not the guest's virtual user id, or the system
                // answers DENIED for a package "not installed" for that user.
                if (packageName.equals(BlackBoxCore.getHostPkg())
                        && args.length > 2 && args[2] instanceof Integer) {
                    args[2] = BlackBoxCore.getHostUserId();
                }
                return method.invoke(who, args);
            }
            Integer synced = HostPermissionSync.resolveSyncedPermission(
                    permission, "permissionmgr.checkPermission");
            if (synced != null) {
                return synced;
            }
            // Any other permission: guest state == host state, asked of the
            // real service under the host identity (no blanket grant).
            args[1] = BlackBoxCore.getHostPkg();
            if (args.length > 2 && args[2] instanceof Integer) {
                args[2] = BlackBoxCore.getHostUserId();
            }
            return method.invoke(who, args);
        }
    }

    // checkUidPermission(String permName, int uid)
    @ProxyMethod("checkUidPermission")
    public static class CheckUidPermission extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (HostPermissionSync.isQueryingHost() || args == null || args.length < 2
                    || !(args[0] instanceof String) || !(args[1] instanceof Integer)) {
                return method.invoke(who, args);
            }
            String permission = (String) args[0];
            int uid = (Integer) args[1];
            if (!HostPermissionSync.isGuestOrHostUid(uid)) {
                return method.invoke(who, args);
            }
            Integer synced = HostPermissionSync.resolveSyncedPermission(
                    permission, "permissionmgr.checkUidPermission");
            if (synced != null) {
                return synced;
            }
            args[1] = BlackBoxCore.getHostUid();
            return method.invoke(who, args);
        }
    }

    // shouldShowRequestPermissionRationale(String permName, String pkgName, int userId)
    @ProxyMethod("shouldShowRequestPermissionRationale")
    public static class ShouldShowRequestPermissionRationale extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (HostPermissionSync.isQueryingHost() || args == null || args.length < 2
                    || !(args[0] instanceof String) || !(args[1] instanceof String)) {
                return method.invoke(who, args);
            }
            String permission = (String) args[0];
            String packageName = (String) args[1];
            if (!HostPermissionSync.isGuestPackage(packageName)) {
                return method.invoke(who, args);
            }
            if (HostPermissionSync.isSyncedPermission(permission)
                    && HostPermissionSync.hostHasPermission(permission)) {
                // Already granted via the host: no rationale, and the check
                // above also reports GRANTED, so the guest never reaches its
                // "permanently denied" dead-end screen.
                return false;
            }
            // Otherwise report the host's rationale state: if the host was
            // denied with "don't ask again", the guest sees the same.
            args[1] = BlackBoxCore.getHostPkg();
            if (args.length > 2 && args[2] instanceof Integer) {
                args[2] = BlackBoxCore.getHostUserId();
            }
            return method.invoke(who, args);
        }
    }

    // grantRuntimePermission(String packageName, String permName, int userId)
    @ProxyMethod("grantRuntimePermission")
    public static class GrantRuntimePermission extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (args != null && args.length >= 2 && args[0] instanceof String
                    && HostPermissionSync.isGuestPackage((String) args[0])) {
                // A guest cannot grant itself anything (the real service
                // requires the permission controller); its state follows the
                // host. Swallow instead of forwarding the unknown guest
                // package, which only produced a SecurityException/no-op.
                Slog.w(TAG, "grantRuntimePermission for guest " + args[0]
                        + " " + args[1] + " ignored; guest state follows host (granted="
                        + HostPermissionSync.hostHasPermission((String) args[1]) + ")");
                return null;
            }
            return method.invoke(who, args);
        }
    }

    // revokeRuntimePermission(String packageName, String permName, int userId[, String reason])
    @ProxyMethod("revokeRuntimePermission")
    public static class RevokeRuntimePermission extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (args != null && args.length >= 2 && args[0] instanceof String
                    && HostPermissionSync.isGuestPackage((String) args[0])) {
                // Never let a guest strip the host's permission: that would
                // break every other guest. Host state is changed only by
                // the user in system settings / the host's own request flow.
                Slog.w(TAG, "revokeRuntimePermission for guest " + args[0]
                        + " " + args[1] + " ignored; host permission unchanged");
                return null;
            }
            return method.invoke(who, args);
        }
    }

    // getPermissionFlags(String permName, String pkgName, int userId)
    @ProxyMethod("getPermissionFlags")
    public static class GetPermissionFlags extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (!HostPermissionSync.isQueryingHost() && args != null && args.length >= 2
                    && args[1] instanceof String
                    && HostPermissionSync.isGuestPackage((String) args[1])) {
                args[1] = BlackBoxCore.getHostPkg();
                if (args.length > 2 && args[2] instanceof Integer) {
                    args[2] = BlackBoxCore.getHostUserId();
                }
            }
            return method.invoke(who, args);
        }
    }

    // updatePermissionFlags(String permName, String pkgName, int flagMask, int flagValues, int userId)
    @ProxyMethod("updatePermissionFlags")
    public static class UpdatePermissionFlags extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (args != null && args.length >= 2 && args[1] instanceof String
                    && HostPermissionSync.isGuestPackage((String) args[1])) {
                Slog.w(TAG, "updatePermissionFlags for guest " + args[1]
                        + " " + args[0] + " ignored; host flags unchanged");
                return null;
            }
            return method.invoke(who, args);
        }
    }
}
