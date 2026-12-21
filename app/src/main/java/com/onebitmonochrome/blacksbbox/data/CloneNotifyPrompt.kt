package com.onebitmonochrome.blacksbbox.data

/**
 * Nhan Ban Ao 1.4: one-shot hand-off of a just-finished clone from
 * AppsFragment to the NEXT MainActivity instance.
 *
 * The clone flow ends with MainActivity.refreshUsers(), which restarts
 * MainActivity to rebuild the space pager — any dialog shown before the
 * restart would die with the old activity. So the fragment parks the new
 * instance here and the fresh MainActivity shows the "Bật thông báo cho
 * bản mới?" prompt from onCreate. Process-local and one-shot: if the
 * process dies first, no prompt appears and the new instance simply keeps
 * the default (notifications OFF), which is the safe outcome anyway.
 */
object CloneNotifyPrompt {

    data class Pending(val packageName: String, val userId: Int, val sourceName: String?)

    @Volatile var pending: Pending? = null

    fun take(): Pending? {
        val taken = pending
        pending = null
        return taken
    }
}
