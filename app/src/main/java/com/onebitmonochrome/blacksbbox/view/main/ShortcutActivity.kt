package com.onebitmonochrome.blacksbbox.view.main

import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackbox.BlackBoxCore


class ShortcutActivity:AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pkg = intent.getStringExtra("pkg")
        val userID = intent.getIntExtra("userId",0)

        // Nhan Ban Ao 1.8: launchApk does IPC into the virtual system
        // server and can block; it used to run on the main thread
        // (lifecycleScope defaults to Main), freezing this activity —
        // and risking an ANR — until the clone started.
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                BlackBoxCore.get().launchApk(pkg,userID)
            } catch (e: Exception) {
                Log.e("ShortcutActivity", "Error launching shortcut: ${e.message}")
            } finally {
                withContext(Dispatchers.Main) { finish() }
            }
        }
    }
}
