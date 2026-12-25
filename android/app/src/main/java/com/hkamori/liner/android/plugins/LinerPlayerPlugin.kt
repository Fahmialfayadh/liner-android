package com.hkamori.liner.android.plugins

import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.hkamori.liner.android.player.LinerMediaService
import com.hkamori.liner.android.player.LinerPlaybackBridge
import kotlin.math.roundToLong

@CapacitorPlugin(name = "LinerPlayer")
class LinerPlayerPlugin : Plugin() {
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var pendingVolume: Float = 1f
    @Volatile private var pendingSpeed: Float = 1f
    @Volatile private var pendingPitch: Float = 1f
    @Volatile private var hasLoadedOnce: Boolean = false

    override fun load() {
        super.load()
        LinerPlaybackBridge.onPlayerEvent = { ev ->
            val obj = JSObject().put("type", ev.type)
            ev.currentTimeSec?.let { obj.put("currentTimeSec", it) }
            ev.durationSec?.let { obj.put("durationSec", it) }
            ev.bufferedEndSec?.let { obj.put("bufferedEndSec", it) }
            ev.paused?.let { obj.put("paused", it) }
            ev.readyState?.let { obj.put("readyState", it) }
            ev.networkState?.let { obj.put("networkState", it) }
            ev.errorCode?.let { obj.put("errorCode", it) }
            ev.errorMessage?.let { obj.put("errorMessage", it) }
            notifyListeners("playerEvent", obj)
        }
        LinerPlaybackBridge.onMediaAction = { action, seekTimeSec ->
            val obj = JSObject().put("action", action)
            seekTimeSec?.let { obj.put("seekTimeSec", it) }
            notifyListeners("mediaAction", obj)
        }
    }

    /**
     * Starts LinerMediaService via normal startService() ONLY when actual media playback is requested.
     * Never call ContextCompat.startForegroundService() while idle, because Media3 MediaSessionService
     * only promotes itself to foreground once a MediaItem enters playback.
     */
    private fun withStartedService(action: (LinerMediaService) -> Unit) {
        val existing = LinerPlaybackBridge.serviceInstance
        if (existing != null) {
            action(existing)
            return
        }
        val ctx = context.applicationContext
        val intent = Intent(ctx, LinerMediaService::class.java)
        try {
            ctx.startService(intent)
        } catch (_: Throwable) {
            return
        }
        var attempts = 0
        val waiter = object : Runnable {
            override fun run() {
                val svc = LinerPlaybackBridge.serviceInstance
                if (svc != null) {
                    svc.setVolume(pendingVolume)
                    svc.setPlaybackParameters(pendingSpeed, pendingPitch)
                    action(svc)
                } else if (attempts++ < 40) {
                    mainHandler.postDelayed(this, 50L)
                }
            }
        }
        mainHandler.postDelayed(waiter, 30L)
    }

    @PluginMethod
    fun load(call: PluginCall) {
        val url = call.getString("url").orEmpty()
        val trackId = call.getString("trackId").orEmpty()
        val title = call.getString("title").orEmpty()
        val artist = call.getString("artist").orEmpty()
        val album = call.getString("album") ?: "Liner"
        val coverUrl = call.getString("coverUrl")
        val startMs = call.data.optDouble("startPositionMs", 0.0).let {
            if (it.isNaN() || it < 0.0) 0L else it.roundToLong()
        }
        val autoplay = call.getBoolean("autoplay") ?: false

        if (url.isNotBlank()) {
            hasLoadedOnce = true
            withStartedService { svc ->
                svc.setVolume(pendingVolume)
                svc.setPlaybackParameters(pendingSpeed, pendingPitch)
                svc.loadTrack(url, trackId, title, artist, album, coverUrl, startMs, autoplay)
            }
        }
        call.resolve()
    }

    @PluginMethod
    fun play(call: PluginCall) {
        if (hasLoadedOnce) {
            withStartedService { it.play() }
        }
        call.resolve()
    }

    @PluginMethod
    fun pause(call: PluginCall) {
        LinerPlaybackBridge.serviceInstance?.pause()
        call.resolve()
    }

    @PluginMethod
    fun stop(call: PluginCall) {
        LinerPlaybackBridge.serviceInstance?.stopPlayback()
        call.resolve()
    }

    @PluginMethod
    fun seekTo(call: PluginCall) {
        val raw = call.data.optDouble("positionMs", 0.0)
        val posMs = if (raw.isNaN() || raw < 0.0) 0L else raw.roundToLong()
        LinerPlaybackBridge.serviceInstance?.seekTo(posMs)
        call.resolve()
    }

    @PluginMethod
    fun setVolume(call: PluginCall) {
        val vol = (call.getDouble("volume")?.toFloat() ?: 1f).coerceIn(0f, 1f)
        pendingVolume = vol
        LinerPlaybackBridge.serviceInstance?.setVolume(vol)
        call.resolve()
    }

    @PluginMethod
    fun setPlaybackParameters(call: PluginCall) {
        val speed = (call.getDouble("speed")?.toFloat() ?: 1f).coerceIn(0.25f, 4f)
        val pitch = (call.getDouble("pitch")?.toFloat() ?: 1f).coerceIn(0.25f, 4f)
        pendingSpeed = speed
        pendingPitch = pitch
        LinerPlaybackBridge.serviceInstance?.setPlaybackParameters(speed, pitch)
        call.resolve()
    }

    @PluginMethod
    fun updateMetadata(call: PluginCall) {
        val title = call.getString("title").orEmpty()
        val artist = call.getString("artist").orEmpty()
        val album = call.getString("album") ?: "Liner"
        val coverUrl = call.getString("coverUrl")
        LinerPlaybackBridge.serviceInstance?.updateMetadata(title, artist, album, coverUrl)
        call.resolve()
    }
}
