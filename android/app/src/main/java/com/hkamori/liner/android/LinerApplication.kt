package com.hkamori.liner.android

import android.app.Application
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
        authStore = LinerAuthStore(this)
        loopbackProxy = LinerLoopbackProxy(this)

        try {
            loopbackProxy.start()
        } catch (t: Throwable) {
            Log.e("LinerApplication", "Failed to start loopback proxy", t)
        }
    }
}
