package top.niunaijun.blackbox.fake.delegate;

import android.net.Uri;
import android.os.Build;
import android.os.IInterface;
import android.text.TextUtils;
import android.util.ArrayMap;

import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import black.android.app.BRActivityThread;
import black.android.app.BRActivityThreadProviderClientRecordP;
import black.android.app.BRIActivityManagerContentProviderHolder;
import black.android.content.BRContentProviderHolderOreo;
import black.android.providers.BRSettingsContentProviderHolder;
import black.android.providers.BRSettingsGlobal;
import black.android.providers.BRSettingsNameValueCache;
import black.android.providers.BRSettingsNameValueCacheOreo;
import black.android.providers.BRSettingsSecure;
import black.android.providers.BRSettingsSystem;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.media.BlackBoxMediaContract;
import top.niunaijun.blackbox.fake.service.context.providers.ContentProviderStub;
import top.niunaijun.blackbox.fake.service.context.providers.SystemProviderStub;
import top.niunaijun.blackbox.fake.service.context.providers.VirtualMediaProviderStub;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.BuildCompat;


public class ContentProviderDelegate {
    public static final String TAG = "ContentProviderDelegate";
    private static Set<String> sInjected = new HashSet<>();

    private static String resolveCallerPackage() {
        try {
            String appPackageName = BActivityThread.getAppPackageName();
            if (!TextUtils.isEmpty(appPackageName)) {
                return appPackageName;
            }
        } catch (Throwable ignored) {
        }
        return BlackBoxCore.getHostPkg();
    }

    private static String resolveProviderCallerPackage(String auth) {
        if ("settings".equals(auth)) {
            return BlackBoxCore.getHostPkg();
        }
        return resolveCallerPackage();
    }

    /**
     * Never wrap twice, and never wrap the host's own private media
     * provider (it already speaks private URIs; wrapping it in the
     * media stub would rewrite its URIs a second time). Callers check
     * the returned instance against the input to decide whether to
     * install it.
     */
    private static boolean shouldWrap(IInterface provider, String auth) {
        if (provider == null || provider instanceof Proxy) {
            return false;
        }
        return !BlackBoxMediaContract.getPrivateAuthority().equals(auth);
    }

    private static IInterface wrapProvider(IInterface provider, String auth) {
        if (!shouldWrap(provider, auth)) {
            return provider;
        }
        String callerPackage = resolveProviderCallerPackage(auth);
        switch (auth) {
            case "media":
                return new VirtualMediaProviderStub().wrapper(provider, callerPackage);
            case "telephony":
            case "settings":
                return new SystemProviderStub().wrapper(provider, callerPackage);
            default:
                return new ContentProviderStub().wrapper(provider, callerPackage);
        }
    }

    public static void update(Object holder, String auth) {
        IInterface iInterface;
        if (BuildCompat.isOreo()) {
            iInterface = BRContentProviderHolderOreo.get(holder).provider();
        } else {
            iInterface = BRIActivityManagerContentProviderHolder.get(holder).provider();
        }

        if (!shouldWrap(iInterface, auth))
            return;
        IInterface bContentProvider = wrapProvider(iInterface, auth);
        if (BuildCompat.isOreo()) {
            BRContentProviderHolderOreo.get(holder)._set_provider(bContentProvider);
        } else {
            BRIActivityManagerContentProviderHolder.get(holder)._set_provider(bContentProvider);
        }
    }

    public static void init() {
        clearSettingProvider();

        BlackBoxCore.getContext().getContentResolver().call(Uri.parse("content://settings"), "", null, null);
        Object activityThread = BlackBoxCore.mainThread();
        ArrayMap<Object, Object> map = (ArrayMap<Object, Object>) BRActivityThread.get(activityThread).mProviderMap();

        // 1.13: evict any cached "media" entry instead of wrapping the
        // real MediaProvider in place. A wrapped-in-place real provider
        // keeps serving the guest directly (its authority stays "media",
        // bypassing the private BlackBox provider entirely); evicting
        // forces the next acquire through IActivityManagerProxy, which
        // hands back the private provider behind VirtualMediaProviderStub.
        // Same for a stale private-authority entry.
        Iterator<Map.Entry<Object, Object>> iterator = map.entrySet().iterator();
        while (iterator.hasNext()) {
            Object value = iterator.next().getValue();
            String[] names = BRActivityThreadProviderClientRecordP.get(value).mNames();
            if (names == null) {
                continue;
            }
            for (String name : names) {
                if ("media".equals(name)
                        || BlackBoxMediaContract.getPrivateAuthority().equals(name)) {
                    iterator.remove();
                    sInjected.remove(name);
                    Slog.i("BBXMediaDiag", "delegate init evicted cached provider entry auth="
                            + ("media".equals(name) ? "media" : "private-media"));
                    break;
                }
            }
        }

        for (Object value : map.values()) {
            String[] mNames = BRActivityThreadProviderClientRecordP.get(value).mNames();
            if (mNames == null || mNames.length <= 0) {
                continue;
            }
            String providerName = mNames[0];
            if ("media".equals(providerName)) {
                // Evicted above; never wrap the real MediaProvider here.
                continue;
            }
            if (!sInjected.contains(providerName)) {
                final IInterface iInterface = BRActivityThreadProviderClientRecordP.get(value).mProvider();
                if (shouldWrap(iInterface, providerName)) {
                    BRActivityThreadProviderClientRecordP.get(value)._set_mProvider(
                            wrapProvider(iInterface, providerName));
                    BRActivityThreadProviderClientRecordP.get(value)._set_mNames(new String[]{providerName});
                    // Mark only after wrapping: an entry skipped here
                    // (null/proxy/private authority) must stay eligible
                    // for a later init() once a real provider appears.
                    sInjected.add(providerName);
                }
            }
        }
    }

    public static void clearSettingProvider() {
        Object cache;
        cache = BRSettingsSystem.get().sNameValueCache();
        if (cache != null) {
            clearContentProvider(cache);
        }
        cache = BRSettingsSecure.get().sNameValueCache();
        if (cache != null) {
            clearContentProvider(cache);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && BRSettingsGlobal.getRealClass() != null) {
            cache = BRSettingsGlobal.get().sNameValueCache();
            if (cache != null) {
                clearContentProvider(cache);
            }
        }
    }

    private static void clearContentProvider(Object cache) {
        if (BuildCompat.isOreo()) {
            Object holder = BRSettingsNameValueCacheOreo.get(cache).mProviderHolder();
            if (holder != null) {
                BRSettingsContentProviderHolder.get(holder)._set_mContentProvider(null);
            }
        } else {
            BRSettingsNameValueCache.get(cache)._set_mContentProvider(null);
        }
    }
}
