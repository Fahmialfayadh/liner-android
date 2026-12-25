package com.hkamori.liner.android.plugins

import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.hkamori.liner.android.MainActivity
import java.util.concurrent.Executors

@CapacitorPlugin(name = "LinerPoToken")
class LinerPoTokenPlugin : Plugin() {
    private val pool = Executors.newCachedThreadPool()

    @PluginMethod
    fun call(call: PluginCall) {
        val method = call.getString("method").orEmpty()
        val payloadJson = call.getString("payloadJson") ?: "{}"
        val worker = (activity as? MainActivity)?.poTokenWorker ?: run {
            call.reject("Activity unavailable")
            return
        }
        pool.execute {
            try {
                val valueJson = worker.call(method, payloadJson)
                call.resolve(JSObject().put("valueJson", valueJson))
            } catch (e: Throwable) {
                call.reject(e.message ?: "PoToken worker failed")
            }
        }
    }
}
