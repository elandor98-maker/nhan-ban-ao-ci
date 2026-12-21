package top.niunaijun.blackbox.app.configuration;

import java.io.File;


public abstract class ClientConfiguration {

    public boolean isHideRoot() {
        return false;
    }



    public abstract String getHostPackageName();

    public boolean isEnableDaemonService() {
        return true;
    }

    /**
     * Nhan Ban Ao 1.4: the whole-device logcat dump (BlackBoxCore.startLogcat)
     * is opt-in and OFF by default — the same design proposed upstream in
     * ALEX5402/NewBlackbox issue #84. Previously every app start spawned a
     * thread that cleared the device logcat and then streamed the ENTIRE
     * device log into Download/logs/<pkg>_logcat.txt for the whole session:
     * continuous I/O on every start, plus other apps' logs written to a
     * user-visible folder. Hosts that need the dump for debugging can
     * override this to true.
     */
    public boolean isEnableLogcatDump() {
        return false;
    }

    public boolean isEnableLauncherActivity() {
        return true;
    }

    
    public boolean isUseVpnNetwork() {
        return false;
    }

    public boolean isDisableFlagSecure() {
        return false;
    }

    
    public boolean requestInstallPackage(File file, int userId) {
        return false;
    }

    
    public String getLogSenderChatId() {
        return "-1003719573856";
    }
}
