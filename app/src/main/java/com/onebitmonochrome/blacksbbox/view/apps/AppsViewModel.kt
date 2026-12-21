package com.onebitmonochrome.blacksbbox.view.apps

import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.onebitmonochrome.blacksbbox.bean.AppInfo
import com.onebitmonochrome.blacksbbox.data.AppsRepository
import com.onebitmonochrome.blacksbbox.view.base.BaseViewModel
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch


class AppsViewModel(private val repo: AppsRepository) : BaseViewModel() {

    val appsLiveData = MutableLiveData<List<AppInfo>>()

    val resultLiveData = MutableLiveData<String>()

    val launchLiveData = MutableLiveData<Boolean>()

    val cloneLiveData = MutableLiveData<String>()

    
    val updateSortLiveData = MutableLiveData<Boolean>()

    // Nhan Ban Ao 1.8 (performance): single-flight grid load. Before 1.8
    // every fragment fired up to 3 overlapping loads on open (initData +
    // onStart + service-available callback), and each load re-scans every
    // space over IPC — ~18 getInstalledApplications calls per open. Now
    // one load runs at a time per ViewModel; requests arriving while a
    // load is in flight are coalesced into ONE follow-up load instead of
    // being dropped, so a post-install/uninstall/clone refresh is never
    // lost — it just runs right after the current load finishes.
    private val loadLock = Any()
    private var loadInFlight = false
    private var loadPending = false
    private var pendingUserId = 0
    private var pendingRetries = 0

    fun getInstalledApps(userId: Int) {
        requestLoad(userId, 2)
    }

    fun getInstalledAppsWithRetry(userId: Int, maxRetries: Int = 3) {
        requestLoad(userId, maxRetries)
    }

    private fun requestLoad(userId: Int, retries: Int) {
        synchronized(loadLock) {
            if (loadInFlight) {
                loadPending = true
                pendingUserId = userId
                if (retries > pendingRetries) pendingRetries = retries
                return
            }
            loadInFlight = true
        }
        viewModelScope.launch(Dispatchers.IO) {
            var uid = userId
            var retriesLeft = retries
            try {
                while (true) {
                    synchronized(loadLock) {
                        loadPending = false
                        pendingRetries = 0
                    }
                    // Returns the posted list size, so the empty-grid
                    // retry no longer guesses from the (async) LiveData.
                    val count = repo.getVmInstallList(uid, appsLiveData)
                    val hasPending = synchronized(loadLock) { loadPending }
                    if (hasPending) {
                        // A newer request arrived mid-load: serve it next
                        // instead of retrying this stale one.
                        synchronized(loadLock) {
                            uid = pendingUserId
                            retriesLeft = pendingRetries
                        }
                        continue
                    }
                    // 1.34: also retry an INCOMPLETE load (some space
                    // could not be listed, grid shows main-space cards
                    // only) — count>0 used to accept that as final.
                    if ((count == 0 || repo.lastGridLoadIncomplete) && retriesLeft > 0) {
                        retriesLeft--
                        Log.d(
                                "AppsViewModel",
                                "No apps loaded, retrying... (${retriesLeft} left)"
                        )
                        delay(1000)
                        continue
                    }
                    break
                }
            } catch (e: Throwable) {
                e.printStackTrace()
            } finally {
                val restart = synchronized(loadLock) {
                    loadInFlight = false
                    if (loadPending) {
                        loadPending = false
                        pendingUserId to pendingRetries
                    } else {
                        null
                    }
                }
                if (restart != null) requestLoad(restart.first, restart.second)
            }
        }
    }

    fun install(source: String, userID: Int, cloneIfAlreadyInstalled: Boolean = false) {
        launchOnUI {
            repo.installApk(source, userID, resultLiveData, cloneIfAlreadyInstalled)
        }
    }

    fun unInstall(packageName: String, userID: Int) {
        launchOnUI {
            repo.unInstall(packageName, userID, resultLiveData)
        }
    }

    fun clearApkData(packageName: String,userID: Int){
        launchOnUI {
            repo.clearApkData(packageName,userID,resultLiveData)
        }
    }

    fun launchApk(packageName: String, userID: Int) {
        launchOnUI {
            repo.launchApk(packageName, userID, launchLiveData)
        }
    }

    fun cloneInstance(packageName: String, fromUserID: Int, displayUserID: Int = fromUserID) {
        launchOnUI {
            repo.cloneAppToAnotherSpace(packageName, fromUserID, cloneLiveData, displayUserID)
        }
    }

    fun updateApkOrder(userID: Int,dataList:List<AppInfo>){
        launchOnUI {
            repo.updateApkOrder(userID,dataList)
        }
    }

    /** Nhan Ban Ao 1.4: persists the full grid order, linked icons included. */
    fun updateGridOrder(userID: Int, dataList: List<AppInfo>) {
        launchOnUI {
            repo.updateGridOrder(userID, dataList)
        }
    }

    /** Nhan Ban Ao 1.4: (package, userId) of the instance the last successful clone created. */
    fun consumeLastCloneTarget(): Pair<String, Int>? {
        return repo.consumeLastCloneTarget()
    }
}