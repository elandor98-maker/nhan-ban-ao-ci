package com.onebitmonochrome.blacksbbox.util

import android.content.Context
import android.widget.Toast
import androidx.annotation.StringRes
import com.onebitmonochrome.blacksbbox.app.App


var toastImpl:Toast? = null

fun Context.toast(msg:String){
    toastImpl?.cancel()
    toastImpl = Toast.makeText(this,msg,Toast.LENGTH_SHORT)
    toastImpl?.show()
}

fun toast(msg: String){
    App.getContext().toast(msg)
}

fun toast(@StringRes msgID:Int){
    toast(getString(msgID))
}

fun toastLong(@StringRes msgID:Int){
    toastImpl?.cancel()
    toastImpl = Toast.makeText(App.getContext(), getString(msgID), Toast.LENGTH_LONG)
    toastImpl?.show()
}

// Nhan Ban Ao 1.2: Chrome-family browsers cannot run inside the virtual
// container (Chrome loads its code from the system Trichrome shared library
// and runs renderers in isolated processes, which the stub-process engine
// cannot host). The base engine's author routes stable Chrome to the host
// for the same reason (AppSystemEnv open-packages). Used to show a clear,
// specific message instead of the generic "launch failed" toast.
private val CHROME_FAMILY_PACKAGES = setOf(
    "com.android.chrome",
    "com.chrome.beta",
    "com.chrome.dev",
    "com.chrome.canary"
)

fun isChromeFamily(packageName: String?): Boolean {
    return packageName != null && CHROME_FAMILY_PACKAGES.contains(packageName)
}