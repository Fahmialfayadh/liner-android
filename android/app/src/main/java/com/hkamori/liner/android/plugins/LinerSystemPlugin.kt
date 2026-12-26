package com.hkamori.liner.android.plugins

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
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

    @PluginMethod
    fun getBatteryOptimizationStatus(call: PluginCall) {
        val ignoring = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        } else {
            true
        }
        call.resolve(JSObject().put("ignoring", ignoring))
    }

    @SuppressLint("BatteryLife")
    @PluginMethod
    fun requestIgnoreBatteryOptimization(call: PluginCall) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            call.resolve(JSObject().put("opened", false))
            return
        }
        val act = activity ?: run {
            call.resolve(JSObject().put("opened", false))
            return
        }
        act.runOnUiThread {
            var opened = false
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val alreadyIgnoring = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
                val intent = if (!alreadyIgnoring) {
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${context.packageName}")
                    }
                } else {
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                }
                act.startActivity(intent)
                opened = true
            } catch (_: Throwable) {
                try {
                    act.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    opened = true
                } catch (_: Throwable) {
                }
            }
            call.resolve(JSObject().put("opened", opened))
        }
    }
}
