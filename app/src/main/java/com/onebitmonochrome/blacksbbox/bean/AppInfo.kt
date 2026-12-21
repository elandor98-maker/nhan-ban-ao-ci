package com.onebitmonochrome.blacksbbox.bean

import android.graphics.drawable.Drawable


data class AppInfo(
        val name: String,
        val icon: Drawable?,
        val packageName: String,
        val sourceDir: String,
        val isXpModule: Boolean,
        // Nhan Ban Ao 1.3: for "linked" grid icons this is the virtual user
        // that actually owns the instance (the icon is displayed in another
        // space's grid). -1 = the instance lives in the grid's own space.
        val linkedUserId: Int = -1,
        // Nhan Ban Ao 1.4: per-instance "Thông báo" switch state, used to
        // dim the icon of instances whose switch is OFF (the default).
        // Defaults to true so non-instance lists (add-app picker) never dim.
        val notificationsEnabled: Boolean = true,
        // Nhan Ban Ao 1.14 status dot (InstanceStore.DOT_*): 0 =
        // grey "chưa kiểm tra", 1 = red (fresh proven DEAD verdict),
        // 2 = green (fresh proven LIVE verdict), 3 = red (fresh
        // proven LOGIN verdict). -1 = hide (add-app picker entries
        // are not instances). Never derived from data size or backup
        // age — that 1.13 estimate showed locked accounts as green.
        val sessionStatus: Int = -1,
        // When the verdict behind the dot was recorded (epoch ms,
        // 0 = no verdict ever recorded). Lets the dot say how old
        // its evidence is instead of implying "right now".
        val sessionVerdictAtMs: Long = 0L,
        // When this instance was last actually opened (a resumed
        // activity was recorded, epoch ms; 0 = never recorded).
        // Shown with the grey "chưa kiểm tra" dot.
        val sessionLastResumedAtMs: Long = 0L
)