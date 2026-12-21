package top.niunaijun.blackbox.fake.service;

import android.app.ActivityManager;

import java.lang.reflect.Method;

import black.android.app.BRActivityTaskManager;
import black.android.app.BRIActivityTaskManagerStub;
import black.android.os.BRServiceManager;
import black.android.util.BRSingleton;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.fake.hook.ScanClass;
import top.niunaijun.blackbox.utils.compat.TaskDescriptionCompat;


@ScanClass(ActivityManagerCommonProxy.class)
public class IActivityTaskManagerProxy extends BinderInvocationStub {
    public static final String TAG = "ActivityTaskManager";

    public IActivityTaskManagerProxy() {
        super(BRServiceManager.get().getService("activity_task"));
    }

    @Override
    protected Object getWho() {
        return BRIActivityTaskManagerStub.get().asInterface(BRServiceManager.get().getService("activity_task"));
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService("activity_task");
        BRActivityTaskManager.get().getService();
        Object o = BRActivityTaskManager.get().IActivityTaskManagerSingleton();
        BRSingleton.get(o)._set_mInstance(BRIActivityTaskManagerStub.get().asInterface(this));
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        // Nhan Ban Ao 1.8: on modern Android a guest
        // Activity.requestPermissions() launch (ACTION_REQUEST_PERMISSIONS)
        // arrives here via ActivityTaskManager.startActivity. If the host
        // already holds every requested permission, deliver the granted
        // onRequestPermissionsResult callback directly to the guest activity
        // instead of launching a system dialog that finishes instantly and
        // whose result gets lost in the container (the diagnosed "tap does
        // nothing" symptom). If the host is missing a permission, fall
        // through so the real system dialog asks for the host package.
        // Intercepted in invoke() because a @ProxyMethod("startActivity")
        // declared here would be overwritten by ActivityManagerCommonProxy
        // during the annotation scan. See HostPermissionSync.
        if ("startActivity".equals(method.getName())) {
            Integer handled = HostPermissionSync.tryHandleRequestPermissionsStart(args);
            if (handled != null) {
                return handled;
            }
        }
        return super.invoke(proxy, method, args);
    }

    
    @ProxyMethod("setTaskDescription")
    public static class SetTaskDescription extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            ActivityManager.TaskDescription td = (ActivityManager.TaskDescription) args[1];
            args[1] = TaskDescriptionCompat.fix(td);
            return method.invoke(who, args);
        }
    }
}
