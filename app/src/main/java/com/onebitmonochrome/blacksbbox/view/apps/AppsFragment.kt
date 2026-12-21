package com.onebitmonochrome.blacksbbox.view.apps

import android.graphics.Point
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import cbfg.rvadapter.RVAdapter
import com.afollestad.materialdialogs.MaterialDialog
import com.afollestad.materialdialogs.input.input
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager
import com.onebitmonochrome.blacksbbox.data.SessionBackup
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.bean.AppInfo
import com.onebitmonochrome.blacksbbox.data.CloneNotifyPrompt
import com.onebitmonochrome.blacksbbox.data.InstanceStore
import com.onebitmonochrome.blacksbbox.databinding.FragmentAppsBinding
import com.onebitmonochrome.blacksbbox.util.InjectionUtil
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.util.MemoryManager
import com.onebitmonochrome.blacksbbox.util.isChromeFamily
import com.onebitmonochrome.blacksbbox.util.toast
import com.onebitmonochrome.blacksbbox.util.toastLong
import com.onebitmonochrome.blacksbbox.view.base.LoadingActivity
import com.onebitmonochrome.blacksbbox.view.main.MainActivity
import java.util.*
import kotlin.math.abs



class AppsFragment : Fragment() {

    var userID: Int = 0

    private lateinit var viewModel: AppsViewModel

    // Package of the most recent launch attempt (for launch-failure messaging).
    private var lastLaunchPackageName: String? = null

    // Nhan Ban Ao 1.4: display name of the instance a clone was started
    // from, used by the post-clone "enable notifications?" prompt.
    private var pendingCloneName: String? = null

    private lateinit var mAdapter: RVAdapter<AppInfo>

    private val viewBinding: FragmentAppsBinding by inflate()

    private var popupMenu: PopupMenu? = null

    // Nhan Ban Ao 1.6: deferred long-press menu + drag state, the same
    // mechanism the merged grid of 1.4–1.6 used (removed in 1.7). Before 1.6 this
    // grid's touch callback left long-press drag OFF, so an
    // ItemTouchHelper drag could never start here at all; and the menu
    // opened the instant the long press fired, while the finger was
    // still down. Now the press is parked: moving after a long press
    // reorders the icon (and discards the parked menu), releasing while
    // holding still shows the menu at that moment.
    private var pendingMenuView: View? = null
    private var pendingMenuData: AppInfo? = null
    private var dragSessionActive = false
    private var dragMoved = false

    companion object {
        private const val TAG = "AppsFragment"

        // 1.13: process-wide single-flight for manual session
        // backup/restore -- double-tapping (or backup while a restore
        // runs) must not run two session operations at once. Lives in
        // the companion so Activity/Fragment recreation keeps it.
        private val sessionOpRunning =
                java.util.concurrent.atomic.AtomicBoolean(false)

        fun newInstance(userID:Int): AppsFragment {
            val fragment = AppsFragment()
            val bundle = bundleOf("userID" to userID)
            fragment.arguments = bundle
            return fragment
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        userID = arguments?.getInt("userID", 0) ?: 0
        try {
            viewModel =
                ViewModelProvider(this, InjectionUtil.getAppsFactory()).get(AppsViewModel::class.java)
        } catch (e: Exception) {
            Log.e(TAG, "Error in onCreate (ViewModel init): ${e.message}")
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        try {
            viewBinding.stateView.showEmpty()

            mAdapter =
                RVAdapter<AppInfo>(requireContext(), AppsAdapter()).bind(viewBinding.recyclerView)

            viewBinding.recyclerView.adapter = mAdapter
            
            
            val layoutManager = GridLayoutManager(requireContext(), 4)
            layoutManager.isItemPrefetchEnabled = true
            layoutManager.initialPrefetchItemCount = 8
            viewBinding.recyclerView.layoutManager = layoutManager
            
            
            viewBinding.recyclerView.setItemViewCacheSize(20)
            viewBinding.recyclerView.setHasFixedSize(true)
            
            
            viewBinding.recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    try {
                        super.onScrollStateChanged(recyclerView, newState)
                        when (newState) {
                            RecyclerView.SCROLL_STATE_IDLE -> {
                                
                                MemoryManager.optimizeMemoryForRecyclerView()
                            }
                            RecyclerView.SCROLL_STATE_DRAGGING -> {
                                
                                
                            }
                            RecyclerView.SCROLL_STATE_SETTLING -> {
                                
                                
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in scroll state change: ${e.message}")
                    }
                }
                
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    try {
                        super.onScrolled(recyclerView, dx, dy)
                        
                        if (Math.abs(dy) > 100) {
                            
                            
                            
                            if (MemoryManager.isMemoryCritical()) {
                                Log.w(TAG, "Memory critical during fast scrolling, forcing GC")
                                MemoryManager.forceGarbageCollectionIfNeeded()
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in scroll: ${e.message}")
                    }
                }
            })

            // Nhan Ban Ao 1.6: long-press drag enabled (it was off before
            // 1.6 — see the field note above). onMove keeps its 1.4
            // behaviour (stepwise swap + persist via updateSortLiveData)
            // and additionally marks the gesture as a real drag, which
            // discards the parked long-press menu.
            val touchCallBack =
                    AppsTouchCallBack(
                            longPressDrag = true,
                            onDragStarted = {
                                dragSessionActive = true
                                dragMoved = false
                                popupMenu?.dismiss()
                            },
                            onDragCleared = {
                                if (dragSessionActive) {
                                    dragSessionActive = false
                                    val moved = dragMoved
                                    dragMoved = false
                                    if (moved) {
                                        pendingMenuView = null
                                        pendingMenuData = null
                                    } else {
                                        // Hold-still long press: this
                                        // release is when its menu appears.
                                        showPendingMenuIfAny()
                                    }
                                }
                            }
                    ) { from, to ->
                        try {
                            dragMoved = true
                            pendingMenuView = null
                            pendingMenuData = null
                            onItemMove(from, to)
                            viewModel.updateSortLiveData.postValue(true)
                        } catch (e: Exception) {
                            Log.e(TAG, "Error in touch callback: ${e.message}")
                        }
                    }

            val itemTouchHelper = ItemTouchHelper(touchCallBack)
            itemTouchHelper.attachToRecyclerView(viewBinding.recyclerView)

            // Nhan Ban Ao 1.6 fallback: if a long press somehow never
            // turns into an ItemTouchHelper drag session, resolve the
            // parked menu on finger release — the same moment the drag
            // path resolves it. A new gesture supersedes any stale
            // parked request.
            viewBinding.recyclerView.addOnItemTouchListener(
                    object : RecyclerView.OnItemTouchListener {
                        override fun onInterceptTouchEvent(
                                rv: RecyclerView,
                                e: MotionEvent
                        ): Boolean {
                            try {
                                when (e.actionMasked) {
                                    MotionEvent.ACTION_DOWN -> {
                                        if (!dragSessionActive) {
                                            pendingMenuView = null
                                            pendingMenuData = null
                                        }
                                    }
                                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                        if (!dragSessionActive) {
                                            showPendingMenuIfAny()
                                        }
                                    }
                                }
                            } catch (ex: Exception) {
                                Log.e(TAG, "Error in pending-menu fallback: ${ex.message}")
                            }
                            return false
                        }

                        override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {}

                        override fun onRequestDisallowInterceptTouchEvent(
                                disallowIntercept: Boolean
                        ) {}
                    }
            )

            mAdapter.setItemClickListener { _, data, _ ->
                try {
                    showLoading()
                    lastLaunchPackageName = data.packageName
                    // Nhan Ban Ao 1.3: a linked icon launches the instance in
                    // the space that actually owns it, not this grid's space.
                    viewModel.launchApk(data.packageName, effectiveUserId(data))
                } catch (e: Exception) {
                    Log.e(TAG, "Error launching app: ${e.message}")
                    hideLoading()
                }
            }

            interceptTouch()
            setOnLongClick()
            return viewBinding.root
        } catch (e: Exception) {
            Log.e(TAG, "Error in onCreateView: ${e.message}")
            
            return View(requireContext())
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        try {
            super.onViewCreated(view, savedInstanceState)
            initData()
        } catch (e: Exception) {
            Log.e(TAG, "Error in onViewCreated: ${e.message}")
        }
    }

    private var firstStart = true
    private var serviceCallbackRegistered = false

    override fun onStart() {
        try {
            super.onStart()

            // 1.13: register the service-available callback ONLY while
            // services are not ready yet, and only once per fragment.
            // addServiceAvailableCallback runs the callback immediately
            // when services are already up, so registering on every
            // onStart stacked a duplicate full grid load on top of
            // initData()/the reload below, every single open.
            try {
                val core = BlackBoxCore.get()
                if (!serviceCallbackRegistered &&
                                !core.waitForServicesAvailable(0)) {
                    serviceCallbackRegistered = true
                    core.addServiceAvailableCallback {
                        // Fired synchronously from add... when services
                        // came up between the probe and registration:
                        // initData() is already loading this first
                        // start, so do not load a second time.
                        if (!firstStart && isAdded) {
                            Log.d(TAG, "Services became available, refreshing app list")
                            viewModel.getInstalledAppsWithRetry(userID)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error registering service available callback: ${e.message}")
            }

            // 1.13: initData() already loaded on first start; loading
            // again here queued a second full grid scan every open.
            if (firstStart) {
                firstStart = false
            } else {
                viewModel.getInstalledAppsWithRetry(userID)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in onStart: ${e.message}")
        }
    }

    
    private fun interceptTouch() {
        try {
            val point = Point()
            var isScrolling = false
            var scrollStartTime = 0L
            
            viewBinding.recyclerView.setOnTouchListener { _, e ->
                try {
                    when (e.action) {
                        MotionEvent.ACTION_DOWN -> {
                            
                            isScrolling = false
                            scrollStartTime = System.currentTimeMillis()
                            point.set(0, 0)
                        }
                        
                        MotionEvent.ACTION_UP -> {
                            val scrollDuration = System.currentTimeMillis() - scrollStartTime

                            // Close any active menu when user finishes a move/scroll gesture.
                            if (isScrolling || isMove(point, e) || scrollDuration >= 500) {
                                popupMenu?.dismiss()
                                popupMenu = null
                            }
                            point.set(0, 0)
                            isScrolling = false
                        }

                        MotionEvent.ACTION_MOVE -> {
                            if (point.x == 0 && point.y == 0) {
                                point.x = e.rawX.toInt()
                                point.y = e.rawY.toInt()
                            }
                            
                            
                            if (isMove(point, e)) {
                                isScrolling = true
                                popupMenu?.dismiss()
                            }
                            
                            
                            isDownAndUp(point, e)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error in touch listener: ${e.message}")
                }
                return@setOnTouchListener false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in interceptTouch: ${e.message}")
        }
    }

    private fun isMove(point: Point, e: MotionEvent): Boolean {
        return try {
            val max = 40

            val x = point.x
            val y = point.y

            val xU = abs(x - e.rawX)
            val yU = abs(y - e.rawY)
            xU > max || yU > max
        } catch (e: Exception) {
            Log.e(TAG, "Error in isMove: ${e.message}")
            false
        }
    }

    private fun isDownAndUp(point: Point, e: MotionEvent) {
        try {
            val min = 10
            val y = point.y
            val yU = y - e.rawY

            if (abs(yU) > min) {
                try {
                    (requireActivity() as? MainActivity)?.showFloatButton(yU < 0)
                } catch (e: Exception) {
                    Log.e(TAG, "Error showing/hiding float button: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in isDownAndUp: ${e.message}")
        }
    }

    private fun onItemMove(fromPosition: Int, toPosition: Int) {
        try {
            
            val items = mAdapter.getItems()
            if (fromPosition < 0 || toPosition < 0 || 
                fromPosition >= items.size || toPosition >= items.size) {
                Log.w(TAG, "Invalid positions for move: from=$fromPosition, to=$toPosition, size=${items.size}")
                return
            }
            
            if (fromPosition < toPosition) {
                for (i in fromPosition until toPosition) {
                    try {
                        Collections.swap(items, i, i + 1)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error swapping items at position $i: ${e.message}")
                        return
                    }
                }
            } else {
                for (i in fromPosition downTo toPosition + 1) {
                    try {
                        Collections.swap(items, i, i - 1)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error swapping items at position $i: ${e.message}")
                        return
                    }
                }
            }
            
            try {
                mAdapter.notifyItemMoved(fromPosition, toPosition)
            } catch (e: Exception) {
                Log.e(TAG, "Error notifying item moved: ${e.message}")
                
                mAdapter.notifyDataSetChanged()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in onItemMove: ${e.message}")
        }
    }

    /**
     * Nhan Ban Ao 1.3: the virtual user that actually owns the instance
     * behind a grid icon. Native icons belong to this fragment's space;
     * linked icons point at an instance living in another space.
     */
    private fun effectiveUserId(data: AppInfo): Int {
        return if (data.linkedUserId >= 0) data.linkedUserId else userID
    }

    private fun setOnLongClick() {
        try {
            // Nhan Ban Ao 1.6: a long press no longer opens the menu on
            // the spot — the request is parked and the drag mechanism
            // gets the gesture first (see the touch callback in
            // onCreateView). showPendingMenuIfAny() opens the menu when
            // the gesture ends without a real drag move.
            mAdapter.setItemLongClickListener { view, data, _ ->
                pendingMenuView = view
                pendingMenuData = data
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in setOnLongClick: ${e.message}")
        }
    }

    /**
     * Nhan Ban Ao 1.6: shows the menu parked by a hold-still long press
     * and clears the request. No-op when nothing is parked.
     */
    private fun showPendingMenuIfAny() {
        try {
            val view = pendingMenuView
            val data = pendingMenuData
            pendingMenuView = null
            pendingMenuData = null
            if (view != null && data != null && isAdded) {
                showAppMenu(view, data)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error showing pending menu: ${e.message}")
        }
    }

    private fun showAppMenu(view: View, data: AppInfo) {
        try {
            popupMenu = PopupMenu(requireContext(), view).also {
                        it.inflate(R.menu.app_menu)
                        // Nhan Ban Ao 1.8: "Cập nhật từ bản ngoài máy" only
                        // when the host copy is strictly newer than the copy
                        // inside the box for this instance's user.
                        if (!isHostUpdateAvailable(data)) {
                            it.menu.removeItem(R.id.app_update_from_host)
                        }
                        // 1.13: session backup/restore do not apply to
                        // XP modules -- hide both entries for them.
                        if (data.isXpModule) {
                            it.menu.removeItem(R.id.app_backup_session)
                            it.menu.removeItem(R.id.app_restore_session)
                        }
                        // 1.13: restore entry carries the backup date,
                        // and only exists when a backup does.
                        val latestBackup = SessionBackup.latestBackup(
                                requireContext(), data.packageName,
                                effectiveUserId(data))
                        if (latestBackup == null) {
                            it.menu.removeItem(R.id.app_restore_session)
                        } else {
                            val dateText = java.text.SimpleDateFormat(
                                    "dd/MM HH:mm", java.util.Locale.US)
                                    .format(java.util.Date(latestBackup.createdAtMs))
                            it.menu.findItem(R.id.app_restore_session)?.title =
                                    "Khôi phục phiên (bản $dateText)"
                        }

                        it.setOnMenuItemClickListener { item ->
                            try {
                                when (item.itemId) {
                                    R.id.app_remove -> {
                                        if (data.isXpModule) {
                                            toast(R.string.uninstall_module_toast)
                                        } else {
                                            unInstallApk(data)
                                        }
                                    }

                                    R.id.app_clone_more -> {
                                        cloneApk(data)
                                    }

                                    R.id.app_update_from_host -> {
                                        showUpdateFromHostDialog(data)
                                    }

                                    R.id.app_rename -> {
                                        showRenameDialog(data)
                                    }

                                    R.id.app_device_info -> {
                                        showDeviceInfoDialog(data)
                                    }

                                    R.id.app_backup_session -> {
                                        backupSessionNow(data)
                                    }

                                    R.id.app_restore_session -> {
                                        confirmRestoreSession(data)
                                    }






                                }
                                return@setOnMenuItemClickListener true
                            } catch (e: Exception) {
                                Log.e(TAG, "Error in menu item click: ${e.message}")
                                return@setOnMenuItemClickListener false
                            }
                        }
                it.show()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in showAppMenu: ${e.message}")
        }
    }

    /**
     * Nhan Ban Ao 1.13: simulated device identity of this instance
     * (view only, no settings screen). The core issues a distinct
     * identity per virtual user at clone creation
     * (DeviceSpoofManager.generateRandomProfile); this shows exactly
     * that profile -- model, Android version from its fingerprint,
     * Android ID and serial. There is no spoofed IMEI in the core, so
     * none is shown (never fabricate one). IP is fetched async off
     * the UI thread; failure shows "không lấy được".
     */
    /** 1.13: manual session backup (background, toast verdict). */
    private fun backupSessionNow(info: AppInfo) {
        if (!sessionOpRunning.compareAndSet(false, true)) {
            toast("Đang sao lưu/khôi phục phiên, chờ chút nhé")
            return
        }
        val appContext = requireContext().applicationContext
        val userId = effectiveUserId(info)
        toast("Đang sao lưu phiên ${info.name}...")
        Thread {
            var ok = false
            try {
                ok = SessionBackup.backup(appContext, info.packageName, userId,
                        force = true)
            } catch (e: Exception) {
                Log.e(TAG, "Manual session backup failed: ${e.message}")
            } finally {
                sessionOpRunning.set(false)
            }
            activity?.runOnUiThread {
                toast(if (ok) "Đã sao lưu phiên ${info.name}"
                        else "Sao lưu phiên chưa xong, thử lại sau nhé")
                if (ok) viewModel.getInstalledApps(userID)
            }
        }.start()
    }

    /** 1.13: one-confirm session restore. */
    private fun confirmRestoreSession(info: AppInfo) {
        val appContext = requireContext().applicationContext
        val userId = effectiveUserId(info)
        val latest = SessionBackup.latestBackup(appContext, info.packageName, userId)
        if (latest == null) {
            toast("Chưa có bản sao lưu phiên nào")
            return
        }
        val dateText = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm",
                java.util.Locale.US).format(java.util.Date(latest.createdAtMs))
        AlertDialog.Builder(requireContext())
                .setTitle("Khôi phục phiên")
                .setMessage(
                        "Khôi phục ${info.name} về bản sao lưu $dateText?\n\n" +
                                "Bản nhân sẽ bị đóng. Dữ liệu hiện tại được giữ " +
                                "lại làm bản lùi. Nếu Facebook đã khóa phiên " +
                                "phía máy chủ thì khôi phục không mở lại được."
                )
                .setPositiveButton("Khôi phục") { _, _ ->
                    if (!sessionOpRunning.compareAndSet(false, true)) {
                        toast("Đang sao lưu/khôi phục phiên, chờ chút nhé")
                        return@setPositiveButton
                    }
                    toast("Đang khôi phục phiên ${info.name}...")
                    Thread {
                        var ok = false
                        try {
                            ok = SessionBackup.restoreLatest(
                                    appContext, info.packageName, userId)
                            if (ok) {
                                // Nhan Ban Ao 1.14 (cross-review): a
                                // verdict recorded against the
                                // pre-restore session does not describe
                                // the restored one; drop it so the dot
                                // goes back to grey "chưa kiểm tra"
                                // until the clone is opened again.
                                InstanceStore.clearVerdict(info.packageName, userId)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Session restore failed: ${e.message}")
                        } finally {
                            sessionOpRunning.set(false)
                        }
                        activity?.runOnUiThread {
                            toast(if (ok) "Đã khôi phục phiên ${info.name}"
                                    else "Khôi phục chưa xong, dữ liệu hiện tại vẫn nguyên")
                            viewModel.getInstalledApps(userID)
                        }
                    }.start()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
    }

    private fun showDeviceInfoDialog(info: AppInfo) {
        try {
            val profile = DeviceSpoofManager.getProfile(effectiveUserId(info))
            val androidVersion = profile.fingerprint
                    ?.substringAfter(":", "")
                    ?.substringBefore("/", "")
                    ?.takeIf { it.isNotEmpty() } ?: "không rõ"
            fun message(ip: String): String =
                    "Bản nhân: ${info.name}\n" +
                    "Đời máy: ${profile.manufacturer} ${profile.model}\n" +
                    // The Android version comes from the spoofed
                    // fingerprint, and the public IP is the phone's
                    // own -- shared by every clone, not per-instance.
                    // Label both honestly so neither reads as a
                    // per-clone identity.
                    "Android (theo fingerprint giả lập): $androidVersion\n" +
                    "IP công cộng của máy (dùng chung mọi bản nhân): $ip\n" +
                    "Android ID: ${profile.androidId}\n" +
                    "Mã thiết bị (serial): ${profile.serial}"
            val dialog = AlertDialog.Builder(requireContext())
                    .setTitle("Thông tin thiết bị")
                    .setMessage(message("đang lấy..."))
                    .setPositiveButton("Đóng", null)
                    .show()
            Thread {
                val ip = fetchPublicIp()
                activity?.runOnUiThread {
                    if (dialog.isShowing) {
                        dialog.setMessage(message(ip ?: "không lấy được"))
                    }
                }
            }.start()
        } catch (e: Exception) {
            Log.e(TAG, "Error showing device info: ${e.message}")
        }
    }

    /** Public IP as seen from outside; null on any failure. Blocking: call off UI. */
    private fun fetchPublicIp(): String? {
        var connection: java.net.HttpURLConnection? = null
        return try {
            val conn = java.net.URL("https://api64.ipify.org?format=text")
                    .openConnection() as java.net.HttpURLConnection
            connection = conn
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.useCaches = false
            if (conn.responseCode != java.net.HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "Public IP lookup HTTP ${conn.responseCode}")
                return null
            }
            // Bounded read: an IP literal is tiny; never read an
            // unbounded body into memory.
            val bytes = conn.inputStream.use { input ->
                val buffer = ByteArray(64)
                var total = 0
                while (total < buffer.size) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read < 0) break
                    total += read
                }
                buffer.copyOf(total)
            }
            String(bytes, Charsets.UTF_8).trim().takeIf {
                it.length in 3..45 && it.matches(Regex("[0-9a-fA-F:.]+"))
            }
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Nhan Ban Ao 1.8: versionCode of the copy inside the box for the
     * instance's owning user, or null when it cannot be read. The box only
     * stores the int versionCode, so the host side is compared as int too.
     */
    private fun boxVersionCode(info: AppInfo): Int? {
        return try {
            BlackBoxCore.get().getInstalledPackages(0, effectiveUserId(info))
                    .firstOrNull { it.packageName == info.packageName }
                    ?.versionCode
        } catch (e: Exception) {
            Log.e(TAG, "Error reading box versionCode: ${e.message}")
            null
        }
    }

    /** Nhan Ban Ao 1.8: versionCode of the host copy, null when absent. */
    private fun hostVersionCode(info: AppInfo): Int? {
        return try {
            @Suppress("DEPRECATION")
            requireContext().packageManager
                    .getPackageInfo(info.packageName, 0).versionCode
        } catch (e: Exception) {
            null
        }
    }

    private fun isHostUpdateAvailable(info: AppInfo): Boolean {
        val host = hostVersionCode(info) ?: return false
        val box = boxVersionCode(info) ?: return false
        return host > box
    }

    /**
     * Nhan Ban Ao 1.8: update the in-box copy from the newer host copy.
     * Reuses the install-by-system path (viewModel.install with the package
     * name), which keeps every instance's data and login; all instances of
     * the app are restarted by the engine during the update.
     */
    private fun showUpdateFromHostDialog(info: AppInfo) {
        try {
            val box = boxVersionCode(info)
            val host = hostVersionCode(info)
            if (box == null || host == null || host <= box) {
                toast("Bản ngoài máy không mới hơn bản trong hộp")
                return
            }
            AlertDialog.Builder(requireContext())
                    .setTitle("Cập nhật từ bản ngoài máy")
                    .setMessage(
                            "Cập nhật ${info.name} trong hộp từ bản $box lên bản $host " +
                                    "theo bản ngoài máy?\n\n" +
                                    "Mọi bản nhân của ứng dụng này sẽ khởi động lại " +
                                    "(bản đang chạy sẽ bị đóng). Dữ liệu và đăng nhập " +
                                    "trong hộp được giữ nguyên."
                    )
                    .setPositiveButton("Cập nhật") { _, _ ->
                        try {
                            showLoading()
                            // 1.13: mandatory session backup before an
                            // in-box update touches the instance.
                            val appContext = requireContext().applicationContext
                            val targetUser = effectiveUserId(info)
                            Thread {
                                // Mandatory backup first: a failed
                                // backup ABORTS the update -- never
                                // install on top of an un-backed-up
                                // session.
                                val backedUp = try {
                                    SessionBackup.backup(appContext,
                                            info.packageName, targetUser,
                                            force = true)
                                } catch (e: Exception) {
                                    Log.e(TAG, "Pre-update backup threw: ${e.message}")
                                    false
                                }
                                activity?.runOnUiThread {
                                    if (backedUp) {
                                        viewModel.install(info.packageName, targetUser)
                                    } else {
                                        Log.w(TAG, "Pre-update backup failed " +
                                                "for ${info.packageName}@$targetUser; " +
                                                "update aborted")
                                        hideLoading()
                                        toast("Sao lưu phiên chưa xong nên chưa " +
                                                "cập nhật ${info.name}, thử lại sau nhé")
                                    }
                                }
                            }.start()
                        } catch (e: Exception) {
                            Log.e(TAG, "Error updating from host: ${e.message}")
                            hideLoading()
                        }
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
        } catch (e: Exception) {
            Log.e(TAG, "Error showing update-from-host dialog: ${e.message}")
        }
    }

    private fun initData() {
        try {
            viewBinding.stateView.showLoading()
            viewModel.getInstalledApps(userID)
            viewModel.appsLiveData.observe(viewLifecycleOwner) {
                try {
                    if (it != null) {
                        // Nhan Ban Ao 1.9: duplicates (same package +
                        // same display label) are already merged in
                        // AppsRepository.getVmInstallList, keeping the
                        // instance with more real data. Display only.
                        mAdapter.setItems(it)
                        if (it.isEmpty()) {
                            viewBinding.stateView.showEmpty()
                        } else {
                            viewBinding.stateView.showContent()
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error observing apps data: ${e.message}")
                }
            }

            viewModel.resultLiveData.observe(viewLifecycleOwner) {
                try {
                    if (!TextUtils.isEmpty(it)) {
                        hideLoading()
                        requireContext().toast(it)
                        viewModel.getInstalledApps(userID)
                        scanUser()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error observing result data: ${e.message}")
                }
            }

            viewModel.cloneLiveData.observe(viewLifecycleOwner) {
                try {
                    if (!TextUtils.isEmpty(it)) {
                        hideLoading()
                        requireContext().toast(it)
                        viewModel.getInstalledApps(userID)
                        // Nhan Ban Ao 1.4: right after a successful clone,
                        // hand the one-tap "enable notifications for the new
                        // instance?" prompt to the next MainActivity — the
                        // refreshUsers() below restarts MainActivity, which
                        // would kill any dialog shown from here. Default
                        // stays OFF unless he taps "Bật" there.
                        viewModel.consumeLastCloneTarget()?.let { target ->
                            CloneNotifyPrompt.pending =
                                    CloneNotifyPrompt.Pending(
                                            target.first,
                                            target.second,
                                            pendingCloneName
                                    )
                        }
                        pendingCloneName = null
                        (requireActivity() as? MainActivity)?.refreshUsers()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error observing clone data: ${e.message}")
                }
            }

            viewModel.launchLiveData.observe(viewLifecycleOwner) {
                try {
                    it?.run {
                        hideLoading()
                        if (!it) {
                            // 1.2: Chrome-family apps get a specific, honest
                            // explanation instead of the bare failure toast.
                            if (isChromeFamily(lastLaunchPackageName)) {
                                toastLong(R.string.start_fail_chrome)
                            } else {
                                toast(R.string.start_fail)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error observing launch data: ${e.message}")
                }
            }

            viewModel.updateSortLiveData.observe(viewLifecycleOwner) {
                try {
                    if (this::mAdapter.isInitialized) {
                        // 1.3: the space's own app order keeps only native
                        // apps, as before.
                        viewModel.updateApkOrder(
                                userID,
                                mAdapter.getItems().filter { it.linkedUserId < 0 }
                        )
                        // 1.4: the FULL grid order (native + linked icons)
                        // is persisted too, so drag-reorder now sticks for
                        // every icon in the grid.
                        viewModel.updateGridOrder(userID, mAdapter.getItems())
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error observing sort data: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in initData: ${e.message}")
        }
    }

    override fun onStop() {
        try {
            super.onStop()
            viewModel.resultLiveData.value = null
            viewModel.launchLiveData.value = null
            viewModel.cloneLiveData.value = null
        } catch (e: Exception) {
            Log.e(TAG, "Error in onStop: ${e.message}")
        }
    }

    private fun unInstallApk(info: AppInfo) {
        try {
            MaterialDialog(requireContext()).show {
                title(R.string.uninstall_app)
                message(text = getString(R.string.uninstall_app_hint, info.name))
                positiveButton(R.string.done) {
                    try {
                        showLoading()
                        viewModel.unInstall(info.packageName, effectiveUserId(info))
                    } catch (e: Exception) {
                        Log.e(TAG, "Error uninstalling app: ${e.message}")
                        hideLoading()
                    }
                }
                negativeButton(R.string.cancel)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error showing uninstall dialog: ${e.message}")
        }
    }

    
    /**
     * Nhan Ban Ao 1.3: rename one instance. The name is stored per
     * (package, owning user) in InstanceStore, so it follows the instance —
     * never its display number. Saving an empty name clears the custom name
     * and the default label comes back. (1.9: renaming to a label another
     * instance of the same app already has merges the two icons on the
     * grid, display only; renaming again brings both back.)
     */
    private fun showRenameDialog(info: AppInfo) {
        try {
            val targetUser = effectiveUserId(info)
            val current = InstanceStore.getCustomName(info.packageName, targetUser) ?: ""
            MaterialDialog(requireContext()).show {
                title(R.string.rename_instance)
                message(text = getString(R.string.rename_instance_hint))
                input(
                        hintRes = R.string.rename_instance,
                        prefill = current,
                        allowEmpty = true
                ) { _, text ->
                    try {
                        InstanceStore.setCustomName(
                                info.packageName,
                                targetUser,
                                text.toString()
                        )
                        toast(R.string.instance_renamed)
                        viewModel.getInstalledApps(userID)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error saving instance name: ${e.message}")
                    }
                }
                positiveButton(R.string.done)
                negativeButton(R.string.cancel)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error showing rename dialog: ${e.message}")
        }
    }

    private fun cloneApk(info: AppInfo) {
        try {
            showLoading()
            pendingCloneName = info.name
            // 1.3: the clone source is the instance behind the pressed icon;
            // this fragment's space is passed separately as the display space
            // so the new instance's icon appears in THIS grid right away.
            viewModel.cloneInstance(info.packageName, effectiveUserId(info), userID)
        } catch (e: Exception) {
            Log.e(TAG, "Error cloning app: ${e.message}")
            hideLoading()
        }
    }

    /** Reloads this space's grid (e.g. after instance metadata changed elsewhere). */
    fun refreshApps() {
        try {
            if (this::viewModel.isInitialized) {
                viewModel.getInstalledApps(userID)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error refreshing apps: ${e.message}")
        }
    }

    fun installApk(source: String, cloneIfAlreadyInstalled: Boolean = false) {
        try {
            showLoading()
            viewModel.install(source, userID, cloneIfAlreadyInstalled)
        } catch (e: Exception) {
            Log.e(TAG, "Error installing APK: ${e.message}")
            hideLoading()
        }
    }

    private fun scanUser() {
        try {
            (requireActivity() as? MainActivity)?.scanUser()
        } catch (e: Exception) {
            Log.e(TAG, "Error scanning user: ${e.message}")
        }
    }

    private fun showLoading() {
        try {
            if(requireActivity() is LoadingActivity){
                (requireActivity() as LoadingActivity).showLoading()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error showing loading: ${e.message}")
        }
    }

    private fun hideLoading() {
        try {
            if(requireActivity() is LoadingActivity){
                (requireActivity() as LoadingActivity).hideLoading()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error hiding loading: ${e.message}")
        }
    }
}
