package com.hkamori.liner.android.plugins

import android.content.ComponentName
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.hkamori.liner.android.player.LinerMediaContract
import com.hkamori.liner.android.player.LinerMediaService
import kotlin.math.roundToLong

@OptIn(UnstableApi::class)
@CapacitorPlugin(name = "LinerPlayer")
class LinerPlayerPlugin : Plugin() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val pendingControllerActions = ArrayDeque<Pair<(MediaController) -> Unit, (() -> Unit)?>>()
    private var currentTrackId: String = ""
    private var pendingLoadTrackId: String? = null

    @Volatile private var pendingVolume: Float = 1f
    @Volatile private var pendingSpeed: Float = 1f
    @Volatile private var pendingPitch: Float = 1f
    @Volatile private var pendingRepeatMode: String = "off"
    @Volatile private var pendingEqEnabled: Boolean = false
    @Volatile private var pendingEqGains: FloatArray = FloatArray(10)
    @Volatile private var pendingReverbEnabled: Boolean = false
    @Volatile private var pendingReverbLevel: Float = 0.35f

    private val progressTicker = object : Runnable {
        override fun run() {
            val c = controller
            if (c != null && c.isPlaying) {
                emitPlayerState("timeupdate", c)
                mainHandler.postDelayed(this, 250L)
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            val c = controller ?: return
            when (state) {
                Player.STATE_BUFFERING -> emitPlayerState("waiting", c)
                Player.STATE_READY -> {
                    emitPlayerState("loadedmetadata", c)
                    emitPlayerState("durationchange", c)
                    emitPlayerState("canplay", c)
                    if (c.playWhenReady) {
                        emitPlayerState("playing", c)
                        restartTicker()
                    }
                }
                Player.STATE_ENDED -> {
                    stopTicker()
                    emitPlayerState("timeupdate", c)
                    emitPlayerState("ended", c)
                }
                Player.STATE_IDLE -> stopTicker()
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val c = controller ?: return
            if (playWhenReady) {
                emitPlayerState("play", c)
                if (c.playbackState == Player.STATE_READY) {
                    emitPlayerState("playing", c)
                    restartTicker()
                }
            } else {
                stopTicker()
                emitPlayerState("pause", c)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val c = controller ?: return
            if (isPlaying) {
                emitPlayerState("playing", c)
                restartTicker()
            } else {
                stopTicker()
                if (!c.playWhenReady && c.playbackState != Player.STATE_ENDED) {
                    emitPlayerState("pause", c)
                }
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            val c = controller ?: return
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                emitPlayerState("seeked", c)
                emitPlayerState("timeupdate", c)
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val c = controller ?: return
            val item = mediaItem ?: return
            val newTrackId = item.mediaId
            if (newTrackId.isBlank()) return

            val expectedLoad = pendingLoadTrackId
            if (expectedLoad != null) {
                if (newTrackId == expectedLoad) {
                    pendingLoadTrackId = null
                    currentTrackId = newTrackId
                }
                return
            }

            val changed = newTrackId != currentTrackId
            currentTrackId = newTrackId
            if (!changed) return

            val meta = item.mediaMetadata
            val rawUrl = meta.extras?.getString(LinerMediaContract.EXTRA_RAW_URL).orEmpty()
            val durMs = c.duration
            val obj = JSObject()
                .put("type", "trackchange")
                .put("trackId", newTrackId)
                .put("url", rawUrl.ifEmpty { "liner-native://$newTrackId" })
                .put("title", meta.title?.toString().orEmpty())
                .put("artist", meta.artist?.toString().orEmpty())
                .put("album", meta.albumTitle?.toString() ?: "Liner")
                .put("currentTimeSec", c.currentPosition.coerceAtLeast(0L) / 1000.0)
                .put("paused", !c.playWhenReady)
                .put("readyState", 4)
                .put("networkState", 1)
            meta.artworkUri?.toString()?.let { obj.put("coverUrl", it) }
            if (durMs != C.TIME_UNSET && durMs > 0) {
                obj.put("durationSec", durMs / 1000.0)
            }
            notifyListeners("playerEvent", obj)
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            val c = controller ?: return
            emitPlayerState("ratechange", c)
        }

        override fun onPlayerError(error: PlaybackException) {
            stopTicker()
            val c = controller
            val posSec = (c?.currentPosition ?: 0L).coerceAtLeast(0L) / 1000.0
            val obj = JSObject()
                .put("type", "error")
                .put("currentTimeSec", posSec)
                .put("paused", true)
                .put("readyState", 0)
                .put("networkState", 3)
                .put("errorCode", 2)
                .put("errorMessage", error.message ?: error.errorCodeName)
            notifyListeners("playerEvent", obj)
        }
    }

    private val controllerListener = object : MediaController.Listener {
        override fun onCustomCommand(
            controller: MediaController,
            command: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (command.customAction == LinerMediaContract.EVT_MEDIA_ACTION) {
                val action = args.getString(LinerMediaContract.KEY_ACTION).orEmpty()
                if (action.isNotBlank()) {
                    notifyListeners("mediaAction", JSObject().put("action", action))
                }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onDisconnected(controller: MediaController) {
            stopTicker()
            if (this@LinerPlayerPlugin.controller === controller) {
                this@LinerPlayerPlugin.controller = null
                this@LinerPlayerPlugin.controllerFuture = null
            }
        }
    }

    override fun load() {
        super.load()
        mainHandler.post { ensureControllerConnected {} }
    }

    override fun handleOnDestroy() {
        stopTicker()
        pendingControllerActions.clear()
        controller?.removeListener(playerListener)
        controller = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.handleOnDestroy()
    }

    private fun restartTicker() {
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.postDelayed(progressTicker, 250L)
    }

    private fun stopTicker() {
        mainHandler.removeCallbacks(progressTicker)
    }

    private fun ensureControllerConnected(
        onError: (() -> Unit)? = null,
        onReady: (MediaController) -> Unit,
    ) {
        val active = controller
        if (active != null && active.isConnected) {
            onReady(active)
            return
        }
        pendingControllerActions.addLast(onReady to onError)
        if (controllerFuture != null) {
            return
        }

        val appCtx = context.applicationContext
        val token = SessionToken(appCtx, ComponentName(appCtx, LinerMediaService::class.java))
        val future = MediaController.Builder(appCtx, token)
            .setListener(controllerListener)
            .buildAsync()
        controllerFuture = future
        future.addListener({
            val resolved = try {
                if (!future.isCancelled) future.get() else null
            } catch (_: Throwable) {
                null
            }
            if (resolved != null && resolved.isConnected) {
                resolved.addListener(playerListener)
                controller = resolved
                resolved.currentMediaItem?.mediaId?.let { id ->
                    if (id.isNotBlank() && pendingLoadTrackId == null) {
                        currentTrackId = id
                    }
                }
                if (resolved.isPlaying) {
                    restartTicker()
                }
                while (pendingControllerActions.isNotEmpty()) {
                    val (readyCb, _) = pendingControllerActions.removeFirst()
                    readyCb(resolved)
                }
            } else {
                controllerFuture = null
                while (pendingControllerActions.isNotEmpty()) {
                    val (_, errCb) = pendingControllerActions.removeFirst()
                    errCb?.invoke()
                }
            }
        }, ContextCompat.getMainExecutor(appCtx))
    }

    private fun withController(
        onError: (() -> Unit)? = null,
        action: (MediaController) -> Unit,
    ) {
        mainHandler.post { ensureControllerConnected(onError, action) }
    }

    private fun emitPlayerState(type: String, c: MediaController) {
        val ready = when (c.playbackState) {
            Player.STATE_READY -> 4
            Player.STATE_BUFFERING -> 2
            Player.STATE_ENDED -> 4
            else -> 0
        }
        val durMs = c.duration
        val isPaused = !c.playWhenReady ||
            c.playbackState == Player.STATE_ENDED ||
            c.playbackState == Player.STATE_IDLE
        val obj = JSObject()
            .put("type", type)
            .put("currentTimeSec", c.currentPosition.coerceAtLeast(0L) / 1000.0)
            .put("bufferedEndSec", c.bufferedPosition.coerceAtLeast(0L) / 1000.0)
            .put("paused", isPaused)
            .put("readyState", ready)
            .put("networkState", if (c.playbackState == Player.STATE_BUFFERING) 2 else 1)
        if (durMs != C.TIME_UNSET && durMs > 0) {
            obj.put("durationSec", durMs / 1000.0)
        }
        notifyListeners("playerEvent", obj)
    }

    private fun sendAudioEffectsCommand(c: MediaController) {
        val args = Bundle().apply {
            putBoolean(LinerMediaContract.KEY_EQ_ENABLED, pendingEqEnabled)
            putFloatArray(LinerMediaContract.KEY_EQ_GAINS, pendingEqGains)
            putBoolean(LinerMediaContract.KEY_REVERB_ENABLED, pendingReverbEnabled)
            putFloat(LinerMediaContract.KEY_REVERB_LEVEL, pendingReverbLevel)
        }
        c.sendCustomCommand(SessionCommand(LinerMediaContract.CMD_SET_AUDIO_EFFECTS, Bundle.EMPTY), args)
    }

    private fun sendRepeatModeCommand(c: MediaController) {
        val args = Bundle().apply {
            putString(LinerMediaContract.KEY_REPEAT_MODE, pendingRepeatMode)
        }
        c.sendCustomCommand(SessionCommand(LinerMediaContract.CMD_SET_REPEAT_MODE, Bundle.EMPTY), args)
    }

    @PluginMethod
    fun getState(call: PluginCall) {
        withController(
            onError = {
                call.resolve(
                    JSObject()
                        .put("hasMediaItem", false)
                        .put("paused", true)
                        .put("playWhenReady", false)
                        .put("playbackState", Player.STATE_IDLE)
                        .put("upcomingCount", 0),
                )
            },
        ) { c ->
            val item = c.currentMediaItem
            val hasMedia = c.mediaItemCount > 0 && item != null
            if (!hasMedia) {
                call.resolve(
                    JSObject()
                        .put("hasMediaItem", false)
                        .put("paused", true)
                        .put("playWhenReady", false)
                        .put("playbackState", c.playbackState)
                        .put("upcomingCount", 0),
                )
                return@withController
            }
            val currentItem = item!!
            if (currentItem.mediaId.isNotBlank() && pendingLoadTrackId == null) {
                currentTrackId = currentItem.mediaId
            }
            if (c.isPlaying) {
                restartTicker()
            }
            val meta = currentItem.mediaMetadata
            val rawUrl = meta.extras?.getString(LinerMediaContract.EXTRA_RAW_URL).orEmpty()
                .ifEmpty { "liner-native://${currentItem.mediaId}" }
            val ready = when (c.playbackState) {
                Player.STATE_READY -> 4
                Player.STATE_BUFFERING -> 2
                Player.STATE_ENDED -> 4
                else -> 0
            }
            val durMs = c.duration
            val isPaused = !c.playWhenReady ||
                c.playbackState == Player.STATE_ENDED ||
                c.playbackState == Player.STATE_IDLE
            val upcomingCount = (c.mediaItemCount - 1 - c.currentMediaItemIndex).coerceAtLeast(0)
            val out = JSObject()
                .put("hasMediaItem", true)
                .put("url", rawUrl)
                .put("trackId", currentItem.mediaId)
                .put("title", meta.title?.toString().orEmpty())
                .put("artist", meta.artist?.toString().orEmpty())
                .put("album", meta.albumTitle?.toString() ?: "Liner")
                .put("currentTimeSec", c.currentPosition.coerceAtLeast(0L) / 1000.0)
                .put("bufferedEndSec", c.bufferedPosition.coerceAtLeast(0L) / 1000.0)
                .put("paused", isPaused)
                .put("playWhenReady", c.playWhenReady)
                .put("readyState", ready)
                .put("playbackState", c.playbackState)
                .put("upcomingCount", upcomingCount)
                .put("playbackRate", c.playbackParameters.speed.toDouble())
                .put("pitch", c.playbackParameters.pitch.toDouble())
            meta.artworkUri?.toString()?.let { out.put("coverUrl", it) }
            if (durMs != C.TIME_UNSET && durMs > 0) {
                out.put("durationSec", durMs / 1000.0)
            }
            call.resolve(out)
        }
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
            currentTrackId = trackId
            pendingLoadTrackId = trackId.takeIf { it.isNotBlank() }
            withController { c ->
                c.volume = pendingVolume
                c.setPlaybackParameters(PlaybackParameters(pendingSpeed, pendingPitch))
                sendAudioEffectsCommand(c)
                sendRepeatModeCommand(c)
                val args = Bundle().apply {
                    putString(LinerMediaContract.KEY_URL, url)
                    putString(LinerMediaContract.KEY_TRACK_ID, trackId)
                    putString(LinerMediaContract.KEY_TITLE, title)
                    putString(LinerMediaContract.KEY_ARTIST, artist)
                    putString(LinerMediaContract.KEY_ALBUM, album)
                    coverUrl?.let { putString(LinerMediaContract.KEY_COVER_URL, it) }
                    putLong(LinerMediaContract.KEY_START_POS_MS, startMs)
                    putBoolean(LinerMediaContract.KEY_AUTOPLAY, autoplay)
                }
                c.sendCustomCommand(SessionCommand(LinerMediaContract.CMD_LOAD_TRACK, Bundle.EMPTY), args)
            }
        }
        call.resolve()
    }

    @PluginMethod
    fun play(call: PluginCall) {
        withController { c ->
            if (c.playbackState == Player.STATE_IDLE && c.mediaItemCount > 0) {
                c.prepare()
            } else if (
                c.playbackState == Player.STATE_ENDED &&
                c.mediaItemCount > 0 &&
                (currentTrackId.isEmpty() || currentTrackId == c.currentMediaItem?.mediaId)
            ) {
                c.seekTo(0L)
            }
            c.play()
        }
        call.resolve()
    }

    @PluginMethod
    fun pause(call: PluginCall) {
        withController { c -> c.pause() }
        call.resolve()
    }

    @PluginMethod
    fun stop(call: PluginCall) {
        currentTrackId = ""
        pendingLoadTrackId = null
        withController { c ->
            c.stop()
            c.clearMediaItems()
        }
        call.resolve()
    }

    @PluginMethod
    fun seekTo(call: PluginCall) {
        val raw = call.data.optDouble("positionMs", 0.0)
        val posMs = if (raw.isNaN() || raw < 0.0) 0L else raw.roundToLong()
        withController { c -> c.seekTo(posMs) }
        call.resolve()
    }

    @PluginMethod
    fun setNextTrack(call: PluginCall) {
        val url = call.getString("url").orEmpty()
        val trackId = call.getString("trackId").orEmpty()
        val title = call.getString("title").orEmpty()
        val artist = call.getString("artist").orEmpty()
        val album = call.getString("album") ?: "Liner"
        val coverUrl = call.getString("coverUrl").orEmpty()
        if (url.isNotBlank() && trackId.isNotBlank()) {
            withController { c ->
                val args = Bundle().apply {
                    putStringArrayList(LinerMediaContract.KEY_URLS, arrayListOf(url))
                    putStringArrayList(LinerMediaContract.KEY_TRACK_IDS, arrayListOf(trackId))
                    putStringArrayList(LinerMediaContract.KEY_TITLES, arrayListOf(title))
                    putStringArrayList(LinerMediaContract.KEY_ARTISTS, arrayListOf(artist))
                    putStringArrayList(LinerMediaContract.KEY_ALBUMS, arrayListOf(album))
                    putStringArrayList(LinerMediaContract.KEY_COVER_URLS, arrayListOf(coverUrl))
                }
                c.sendCustomCommand(SessionCommand(LinerMediaContract.CMD_STAGE_QUEUE, Bundle.EMPTY), args)
            }
        }
        call.resolve()
    }

    @PluginMethod
    fun stageQueue(call: PluginCall) {
        val items = call.getArray("items")
        val expectedCurrentTrackId = call.getString("expectedCurrentTrackId").orEmpty()
        if (items == null || items.length() == 0) {
            call.resolve()
            return
        }
        val urls = ArrayList<String>(items.length())
        val trackIds = ArrayList<String>(items.length())
        val titles = ArrayList<String>(items.length())
        val artists = ArrayList<String>(items.length())
        val albums = ArrayList<String>(items.length())
        val coverUrls = ArrayList<String>(items.length())
        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            val u = obj.optString("url", "")
            val tid = obj.optString("trackId", "")
            if (u.isBlank() || tid.isBlank()) continue
            urls.add(u)
            trackIds.add(tid)
            titles.add(obj.optString("title", ""))
            artists.add(obj.optString("artist", ""))
            albums.add(obj.optString("album", "Liner"))
            coverUrls.add(obj.optString("coverUrl", ""))
        }
        if (urls.isNotEmpty()) {
            withController { c ->
                val args = Bundle().apply {
                    if (expectedCurrentTrackId.isNotBlank()) {
                        putString(LinerMediaContract.KEY_EXPECTED_CURRENT_TRACK_ID, expectedCurrentTrackId)
                    }
                    putStringArrayList(LinerMediaContract.KEY_URLS, urls)
                    putStringArrayList(LinerMediaContract.KEY_TRACK_IDS, trackIds)
                    putStringArrayList(LinerMediaContract.KEY_TITLES, titles)
                    putStringArrayList(LinerMediaContract.KEY_ARTISTS, artists)
                    putStringArrayList(LinerMediaContract.KEY_ALBUMS, albums)
                    putStringArrayList(LinerMediaContract.KEY_COVER_URLS, coverUrls)
                }
                c.sendCustomCommand(SessionCommand(LinerMediaContract.CMD_STAGE_QUEUE, Bundle.EMPTY), args)
            }
        }
        call.resolve()
    }

    @PluginMethod
    fun clearNextTrack(call: PluginCall) {
        withController { c ->
            c.sendCustomCommand(SessionCommand(LinerMediaContract.CMD_CLEAR_NEXT, Bundle.EMPTY), Bundle.EMPTY)
        }
        call.resolve()
    }

    @PluginMethod
    fun setRepeatMode(call: PluginCall) {
        val mode = if (call.getString("mode") == "one") "one" else "off"
        pendingRepeatMode = mode
        withController { c -> sendRepeatModeCommand(c) }
        call.resolve()
    }

    @PluginMethod
    fun setVolume(call: PluginCall) {
        val vol = (call.getDouble("volume")?.toFloat() ?: 1f).coerceIn(0f, 1f)
        pendingVolume = vol
        withController { c -> c.volume = vol }
        call.resolve()
    }

    @PluginMethod
    fun setPlaybackParameters(call: PluginCall) {
        val speed = (call.getDouble("speed")?.toFloat() ?: 1f).coerceIn(0.25f, 4f)
        val pitch = (call.getDouble("pitch")?.toFloat() ?: 1f).coerceIn(0.25f, 4f)
        pendingSpeed = speed
        pendingPitch = pitch
        withController { c -> c.setPlaybackParameters(PlaybackParameters(speed, pitch)) }
        call.resolve()
    }

    @PluginMethod
    fun setAudioEffects(call: PluginCall) {
        val eqEnabled = call.getBoolean("eqEnabled") ?: false
        val reverbEnabled = call.getBoolean("reverbEnabled") ?: false
        val reverbLevel = (call.getDouble("reverbLevel")?.toFloat() ?: 0.35f).coerceIn(0f, 1f)
        val rawGains = call.getArray("eqGains")
        val gains = FloatArray(10)
        if (rawGains != null) {
            for (i in 0 until minOf(10, rawGains.length())) {
                val v = rawGains.optDouble(i, 0.0)
                gains[i] = if (v.isNaN()) 0f else v.toFloat().coerceIn(-12f, 12f)
            }
        }
        pendingEqEnabled = eqEnabled
        pendingEqGains = gains
        pendingReverbEnabled = reverbEnabled
        pendingReverbLevel = reverbLevel
        withController { c -> sendAudioEffectsCommand(c) }
        call.resolve()
    }

    @PluginMethod
    fun updateMetadata(call: PluginCall) {
        val title = call.getString("title").orEmpty()
        val artist = call.getString("artist").orEmpty()
        val album = call.getString("album") ?: "Liner"
        val coverUrl = call.getString("coverUrl")
        withController { c ->
            val args = Bundle().apply {
                putString(LinerMediaContract.KEY_TITLE, title)
                putString(LinerMediaContract.KEY_ARTIST, artist)
                putString(LinerMediaContract.KEY_ALBUM, album)
                coverUrl?.let { putString(LinerMediaContract.KEY_COVER_URL, it) }
            }
            c.sendCustomCommand(SessionCommand(LinerMediaContract.CMD_UPDATE_METADATA, Bundle.EMPTY), args)
        }
        call.resolve()
    }
}
