package com.hkamori.liner.android.plugins

import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.hkamori.liner.android.MainActivity

@CapacitorPlugin(name = "LinerSystem")
class LinerSystemPlugin : Plugin() {
    companion object {
        @Volatile
        var instance: LinerSystemPlugin? = null
    }

    override fun load() {
        super.load()
        instance = this
    }

    fun emitDeeplink(targetJson: String) {
        notifyListeners("deeplink", JSObject().put("targetJson", targetJson))
    }

    fun emitBackButton() {
        notifyListeners("backButton", JSObject())
    }

    @PluginMethod
    fun takeDeeplink(call: PluginCall) {
        val pending = (activity as? MainActivity)?.takePendingDeeplinkJson().orEmpty()
        call.resolve(JSObject().put("targetJson", pending.ifEmpty { null }))
    }

    @PluginMethod
    fun moveTaskToBack(call: PluginCall) {
        val act = activity ?: run {
            call.resolve()
            return
        }
        act.runOnUiThread {
            try { act.moveTaskToBack(true) } catch (_: Throwable) {}
            call.resolve()
        }
    }
}
