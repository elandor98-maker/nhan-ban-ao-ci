package com.onebitmonochrome.blacksbbox.app

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.PreferenceManager
import top.niunaijun.blackbox.BlackBoxCore


class App : Application() {

    companion object {

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private lateinit var mContext: Context

        @JvmStatic
        fun getContext(): Context {
            return mContext
        }
    }

    override fun attachBaseContext(base: Context?) {
        try {
            super.attachBaseContext(base)

            try {
                BlackBoxCore.get().closeCodeInit()
            } catch (e: Exception) {
                Log.e("App", "Error in closeCodeInit: ${e.message}")
            }

            try {
                BlackBoxCore.get().onBeforeMainApplicationAttach(this, base)
            } catch (e: Exception) {
                Log.e("App", "Error in onBeforeMainApplicationAttach: ${e.message}")
            }

            mContext = base!!

            try {
                AppManager.doAttachBaseContext(base)
            } catch (e: Exception) {
                Log.e("App", "Error in doAttachBaseContext: ${e.message}")
            }

            try {

                BlackBoxCore.get().onAfterMainApplicationAttach(this, base)

            } catch (e: Exception) {

                Log.e("App", "Error in onAfterMainApplicationAttach: ${e.message}")

            }
        } catch (e: Exception) {
            Log.e("App", "Critical error in attachBaseContext: ${e.message}")
            if (base != null) {
                mContext = base
            }
        }
    }

    override fun onCreate() {
        try {
            super.onCreate()

            // Nhan Ban Ao 1.51 (hay out): crash handler + historical
            // exit reasons into the diag file, in every process
            // (main/server/guest). Guarded inside ExitDiag.
            try {
                ExitDiag.install(this)
            } catch (e: Exception) {
                Log.e("App", "Error installing ExitDiag: ${e.message}")
            }

            // Nhan Ban Ao 1.9: one-time reset of settings stored by the
            // removed Settings screen, back to the automatic defaults.
            // Without this, a value flipped in an older version (dark
            // mode, VPN network, host-signing fallback, root hide,
            // daemon off, flag-secure off) would stay in effect forever
            // with no switch left to change it. Instance data, device
            // identities and notification switches are NOT touched.
            try {
                resetRemovedSettingsOnce()
            } catch (e: Exception) {
                Log.e("App", "Error resetting removed settings: ${e.message}")
            }

            try {
                val sp = PreferenceManager.getDefaultSharedPreferences(this)
                val darkMode = sp.getBoolean("dark_mode", false)
                AppCompatDelegate.setDefaultNightMode(
                        if (darkMode) AppCompatDelegate.MODE_NIGHT_YES
                        else AppCompatDelegate.MODE_NIGHT_NO
                )
            } catch (e: Exception) {
                Log.e("App", "Error applying dark mode: ${e.message}")
            }

            AppManager.doOnCreate(mContext)

            // Nhan Ban Ao 1.9: automation hook (auto permission ask +
            // in-box Facebook update suggestion on MainActivity open).
            // Fully guarded inside AutoSetup; main process only.
            try {
                AutoSetup.init(this)
            } catch (e: Exception) {
                Log.e("App", "Error initializing AutoSetup: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e("App", "Error in onCreate: ${e.message}")
        }
    }

    /**
     * Nhan Ban Ao 1.9: see the call site in onCreate. Runs once (flag in
     * the default prefs); every write is the documented default of the
     * removed toggle, so re-running would be harmless anyway. The
     * BlackBoxLoader flags live in the "AppSharedPreferenceDelegate"
     * prefs file under their property names (mUseVpnNetwork etc.).
     */
    private fun resetRemovedSettingsOnce() {
        val sp = PreferenceManager.getDefaultSharedPreferences(this)
        if (sp.getBoolean("settings_reset_19_done", false)) return
        sp.edit()
                .putBoolean("dark_mode", false)
                .putBoolean("host_signing_fallback", false)
                .putBoolean("settings_reset_19_done", true)
                .apply()
        getSharedPreferences("AppSharedPreferenceDelegate", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("mUseVpnNetwork", false)
                .putBoolean("mHideRoot", false)
                .putBoolean("mDaemonEnable", true)
                .putBoolean("mDisableFlagSecure", false)
                .apply()
        Log.i("App", "Removed-settings values reset to 1.9 defaults")
    }
}