package com.onebitmonochrome.blacksbbox.view.main

import android.app.Application
import android.content.Context
import android.util.Log
import java.io.File
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.app.BActivityThread
import top.niunaijun.blackbox.app.configuration.AppLifecycleCallback
import top.niunaijun.blackbox.app.configuration.ClientConfiguration
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager
import com.onebitmonochrome.blacksbbox.app.App
import com.onebitmonochrome.blacksbbox.app.AppFreezeManager
import com.onebitmonochrome.blacksbbox.biz.cache.AppSharedPreferenceDelegate
import com.onebitmonochrome.blacksbbox.data.InstanceStore


class BlackBoxLoader {

    private var mHideRoot by AppSharedPreferenceDelegate(App.getContext(), false)

    // Nhan Ban Ao 1.2 (performance): daemon defaults to ON. The daemon is the
    // engine's own foreground service that keeps the BlackBox server process
    // alive (BlackBoxCore only starts it when this returns true). With it off,
    // HyperOS aggressively reclaims the server process and the next guest-app
    // launch pays the full cold-start cost again. Users can still turn it off
    // in Settings ("Dich vu nen" / daemon_enable).
    private var mDaemonEnable by AppSharedPreferenceDelegate(App.getContext(), true)
    private var mShowShortcutPermissionDialog by AppSharedPreferenceDelegate(App.getContext(), true)

    
    private var mUseVpnNetwork by AppSharedPreferenceDelegate(App.getContext(), false)

    private var mDisableFlagSecure by AppSharedPreferenceDelegate(App.getContext(), false)

    fun hideRoot(): Boolean {
        return try {
            mHideRoot
        } catch (e: Exception) {
            Log.e(TAG, "Error getting hideRoot: ${e.message}")
            false
        }
    }

    fun invalidHideRoot(hideRoot: Boolean) {
        try {
            this.mHideRoot = hideRoot
        } catch (e: Exception) {
            Log.e(TAG, "Error setting hideRoot: ${e.message}")
        }
    }

    fun disableFlagSecure(): Boolean {
        return try {
            mDisableFlagSecure
        } catch (e: Exception) {
            Log.e(TAG, "Error getting disableFlagSecure: ${e.message}")
            false
        }
    }

    fun invalidDisableFlagSecure(disable: Boolean) {
        try {
            this.mDisableFlagSecure = disable
        } catch (e: Exception) {
            Log.e(TAG, "Error setting disableFlagSecure: ${e.message}")
        }
    }

    fun daemonEnable(): Boolean {
        return try {
            mDaemonEnable
        } catch (e: Exception) {
            Log.e(TAG, "Error getting daemonEnable: ${e.message}")
            false
        }
    }

    fun invalidDaemonEnable(enable: Boolean) {
        try {
            this.mDaemonEnable = enable
        } catch (e: Exception) {
            Log.e(TAG, "Error setting daemonEnable: ${e.message}")
        }
    }

    fun showShortcutPermissionDialog(): Boolean {
        return try {
            mShowShortcutPermissionDialog
        } catch (e: Exception) {
            Log.e(TAG, "Error getting showShortcutPermissionDialog: ${e.message}")
            true
        }
    }

    fun invalidShortcutPermissionDialog(show: Boolean) {
        try {
            this.mShowShortcutPermissionDialog = show
        } catch (e: Exception) {
            Log.e(TAG, "Error setting showShortcutPermissionDialog: ${e.message}")
        }
    }

    fun useVpnNetwork(): Boolean {
        return try {
            mUseVpnNetwork
        } catch (e: Exception) {
            Log.e(TAG, "Error getting useVpnNetwork: ${e.message}")
            false
        }
    }

    fun invalidUseVpnNetwork(enable: Boolean) {
        try {
            this.mUseVpnNetwork = enable
        } catch (e: Exception) {
            Log.e(TAG, "Error setting useVpnNetwork: ${e.message}")
        }
    }

    fun getBlackBoxCore(): BlackBoxCore {
        return try {
            BlackBoxCore.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error getting BlackBoxCore: ${e.message}")
            throw e
        }
    }

    fun addLifecycleCallback() {
        try {
            BlackBoxCore.get()
                    .addAppLifecycleCallback(
                            object : AppLifecycleCallback() {
                                override fun beforeCreateApplication(
                                        packageName: String?,
                                        processName: String?,
                                        context: Context?,
                                        userId: Int
                                ) {
                                    try {
                                        if ((packageName == "com.zhiliaoapp.musically" || packageName == "com.ss.android.ugc.trill")
                                            && DeviceSpoofManager.isFakeLookingProfile(DeviceSpoofManager.getProfile(userId))) {
                                            DeviceSpoofManager.generateRandomProfile(userId)
                                        }
                                        DeviceSpoofManager.applyToCurrentProcess(userId)
                                        Log.d(
                                                TAG,
                                                "beforeCreateApplication: pkg $packageName, processName $processName,userID:${BActivityThread.getUserId()}"
                                        )
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in beforeCreateApplication: ${e.message}")
                                    }
                                }

                                override fun beforeApplicationOnCreate(
                                        packageName: String?,
                                        processName: String?,
                                        application: Application?,
                                        userId: Int
                                ) {
                                    try {
                                        Log.d(
                                                TAG,
                                                "beforeApplicationOnCreate: pkg $packageName, processName $processName"
                                        )
                                    } catch (e: Exception) {
                                        Log.e(
                                                TAG,
                                                "Error in beforeApplicationOnCreate: ${e.message}"
                                        )
                                    }
                                }

                                override fun afterApplicationOnCreate(
                                        packageName: String?,
                                        processName: String?,
                                        application: Application?,
                                        userId: Int
                                ) {
                                    try {
                                        Log.d(
                                                TAG,
                                                "afterApplicationOnCreate: pkg $packageName, processName $processName"
                                        )
                                        // Nhan Ban Ao 1.9: fake location and
                                        // its GPS joystick (RockerManager)
                                        // are gone; nothing to init here.
                                    } catch (e: Exception) {
                                        Log.e(
                                                TAG,
                                                "Error in afterApplicationOnCreate: ${e.message}"
                                        )
                                    }
                                }

                                override fun onStoragePermissionNeeded(
                                        packageName: String?,
                                        userId: Int
                                ): Boolean {
                                    try {
                                        Log.w(
                                                TAG,
                                                "Storage permission needed for launching: $packageName"
                                        )
                                        
                                        
                                        
                                        val intent =
                                                android.content.Intent(
                                                        "com.onebitmonochrome.blacksbbox.REQUEST_STORAGE_PERMISSION"
                                                )
                                        intent.putExtra("package_name", packageName)
                                        intent.putExtra("user_id", userId)
                                        intent.setPackage(App.getContext().packageName)
                                        App.getContext().sendBroadcast(intent)
                                        
                                        
                                        
                                        
                                        
                                        return false
                                    } catch (e: Exception) {
                                        Log.e(
                                                TAG,
                                                "Error in onStoragePermissionNeeded: ${e.message}"
                                        )
                                        return false
                                    }
                                }

                                override fun onActivityStarted(activity: android.app.Activity) {
                                    try {
                                        AppFreezeManager.onActivityStarted(
                                                BActivityThread.getAppPackageName(),
                                                BActivityThread.getUserId()
                                        )
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in onActivityStarted: ${e.message}")
                                    }
                                }

                                override fun onActivityResumed(activity: android.app.Activity) {
                                    try {
                                        AppFreezeManager.onActivityResumed(
                                                BActivityThread.getAppPackageName(),
                                                BActivityThread.getUserId()
                                        )
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in onActivityResumed: ${e.message}")
                                    }
                                    // Nhan Ban Ao 1.14: record WHICH
                                    // activity actually resumed (the
                                    // freeze path above drops the name).
                                    // This is the raw evidence behind
                                    // the grid status dot — no state
                                    // is inferred from it here, and
                                    // recording is throttled inside
                                    // InstanceStore. Separate try so a
                                    // recording failure can never break
                                    // the freeze countdown, or the
                                    // other way round.
                                    try {
                                        InstanceStore.recordActivityResumed(
                                                BActivityThread.getAppPackageName(),
                                                BActivityThread.getUserId(),
                                                activity.javaClass.name
                                        )
                                    } catch (e: Exception) {
                                        Log.e(
                                                TAG,
                                                "Error recording resumed activity: ${e.message}"
                                        )
                                    }
                                }

                                override fun onActivityStopped(activity: android.app.Activity) {
                                    try {
                                        AppFreezeManager.onActivityStopped(
                                                BActivityThread.getAppPackageName(),
                                                BActivityThread.getUserId(),
                                                activity.isChangingConfigurations
                                        )
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in onActivityStopped: ${e.message}")
                                    }
                                }

                                override fun onActivityCreated(
                                        activity: android.app.Activity,
                                        savedInstanceState: android.os.Bundle?
                                ) {
                                    // Nhan Ban Ao 1.9: nothing here any
                                    // more (the in-clone instant-freeze
                                    // button is gone; freezing is the
                                    // automatic 10-minute rule).
                                }

                                override fun onActivityDestroyed(activity: android.app.Activity) {
                                    // See onActivityCreated.
                                }
                            }
                    )
        } catch (e: Exception) {
            Log.e(TAG, "Error adding lifecycle callback: ${e.message}")
        }
    }

    fun attachBaseContext(context: Context) {
        try {
            BlackBoxCore.get()
                    .doAttachBaseContext(
                            context,
                            object : ClientConfiguration() {
                                override fun getHostPackageName(): String {
                                    return try {
                                        context.packageName
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error getting package name: ${e.message}")
                                        "unknown"
                                    }
                                }

                                override fun isHideRoot(): Boolean {
                                    return try {
                                        mHideRoot
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error checking hideRoot: ${e.message}")
                                        false
                                    }
                                }

                                override fun isEnableDaemonService(): Boolean {
                                    return try {
                                        mDaemonEnable
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error checking daemonEnable: ${e.message}")
                                        false
                                    }
                                }

                                override fun isUseVpnNetwork(): Boolean {
                                    return try {
                                        mUseVpnNetwork
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error checking useVpnNetwork: ${e.message}")
                                        false
                                    }
                                }

                                override fun isDisableFlagSecure(): Boolean {
                                    return try {
                                        mDisableFlagSecure
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error checking disableFlagSecure: ${e.message}")
                                        false
                                    }
                                }

                                override fun getLogSenderChatId(): String {
                                    // Nhan Ban Ao 1.4: NEVER send crash logs
                                    // off-device. The base fork's default was
                                    // a hardcoded third-party Telegram chat,
                                    // and its SimpleCrashFix auto-calls
                                    // BlackBoxCore.sendLogs() on crashes —
                                    // which uploads the full device logcat +
                                    // device info there. sendLogs() no-ops
                                    // when the chat id is empty.
                                    return ""
                                }

                                override fun requestInstallPackage(
                                        file: File?,
                                        userId: Int
                                ): Boolean {
                                    return try {
                                        if (file == null) {
                                            Log.w(TAG, "requestInstallPackage: file is null")
                                            return false
                                        }
                                        val packageInfo =
                                                context.packageManager.getPackageArchiveInfo(
                                                        file.absolutePath,
                                                        0
                                                )
                                        false
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in requestInstallPackage: ${e.message}")
                                        false
                                    }
                                }
                            }
                    )
        } catch (e: Exception) {
            Log.e(TAG, "Error in attachBaseContext: ${e.message}")
        }
    }

    fun doOnCreate(context: Context) {
        try {
            BlackBoxCore.get().doCreate()

            
            try {
                BlackBoxCore.get().addServiceAvailableCallback {
                    Log.d(TAG, "Services became available, triggering app list refresh")
                    
                    
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error registering service available callback: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in doOnCreate: ${e.message}")
        }
    }

    companion object {
        val TAG: String = BlackBoxLoader::class.java.simpleName
    }
}
