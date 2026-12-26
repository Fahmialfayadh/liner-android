package com.hkamori.liner.android

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import com.hkamori.liner.android.net.LinerLoopbackProxy
import com.hkamori.liner.android.storage.LinerAuthStore
import com.hkamori.liner.android.storage.LinerMediaStores

class LinerApplication : Application() {
    lateinit var authStore: LinerAuthStore
        private set
    lateinit var loopbackProxy: LinerLoopbackProxy
        private set

    override fun onCreate() {
        super.onCreate()
        LinerMediaStores.init(this)

        val processName = resolveCurrentProcessName()
        if (processName.endsWith(":playback")) {
            // Keep the isolated :playback process lean (~25-35 MB): no WebView stores or loopback server.
            return
        }

        authStore = LinerAuthStore(this)
        loopbackProxy = LinerLoopbackProxy(this)
        try {
            loopbackProxy.start()
        } catch (t: Throwable) {
            Log.e("LinerApplication", "Failed to start loopback proxy", t)
        }
    }

    private fun resolveCurrentProcessName(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return getProcessName()
        }
        val pid = Process.myPid()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        return am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName ?: packageName
    }
}
