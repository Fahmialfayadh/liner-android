package com.hkamori.liner.android.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.hkamori.liner.android.MainActivity
import com.hkamori.liner.android.net.LinerHttpClient
import com.hkamori.liner.android.storage.LinerMediaStores

data class PlayerEventPayload(
    val type: String,
    val currentTimeSec: Double? = null,
    val durationSec: Double? = null,
    val bufferedEndSec: Double? = null,
    val paused: Boolean? = null,
    val readyState: Int? = null,
    val networkState: Int? = null,
    val errorCode: Int? = null,
    val errorMessage: String? = null,
    val trackId: String? = null,
)
data class LoadedTrack(
    val url: String,
    val trackId: String,
    val title: String,
    val artist: String,
    val album: String,
    val coverUrl: String?,
)

data class PlaybackSnapshot(
    val hasMediaItem: Boolean,
    val url: String,
    val trackId: String,
    val title: String,
    val artist: String,
    val album: String,
    val coverUrl: String?,
    val currentTimeSec: Double,
    val durationSec: Double?,
    val bufferedEndSec: Double,
    val paused: Boolean,
    val readyState: Int,
    val playbackRate: Float,
    val pitch: Float,
)

object LinerPlaybackBridge {
    @Volatile
    var onPlayerEvent: ((PlayerEventPayload) -> Unit)? = null

    @Volatile
    var onMediaAction: ((action: String, seekTimeSec: Double?) -> Unit)? = null

    @Volatile
    var serviceInstance: LinerMediaService? = null
    
    @Volatile 
    var lastLoadedTrack: LoadedTrack? = null

    @Volatile 
    var lastPositionMs: Long = 0L

    @Volatile 
    var hasLoadedOnce: Boolean = false

    fun emitEvent(event: PlayerEventPayload) {
        onPlayerEvent?.invoke(event)
    }

    fun emitAction(action: String, seekTimeSec: Double? = null) {
        onMediaAction?.invoke(action, seekTimeSec)
    }
}

@OptIn(UnstableApi::class)
class LinerMediaService : MediaSessionService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioEffectsProcessor = LinerAudioEffectsProcessor()
    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var currentTrackId: String = ""
    private var lastUrl: String = ""
    private var lastTitle: String = ""
    private var lastArtist: String = ""
    private var lastAlbum: String = "Liner"
    private var lastCoverUrl: String? = null
    private var stagedNextTrack: LoadedTrack? = null

    private val progressTicker = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && p.isPlaying) {
                emitState("timeupdate", p)
            }
            mainHandler.postDelayed(this, 250L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        LinerMediaStores.init(this)

        val exoHttpClient = LinerHttpClient.client.newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val b = req.newBuilder()
                val headers = mutableMapOf<String, String>()
                for (i in 0 until req.headers.size) {
                    headers[req.headers.name(i)] = req.headers.value(i)
                }
                LinerHttpClient.applyOutboundHeaders(b, req.url.toString(), req.url.host, headers)
                chain.proceed(b.build())
            }
            .build()
        val okHttpFactory = OkHttpDataSource.Factory(exoHttpClient)
            .setDefaultRequestProperties(emptyMap())
        val dataSourceFactory = DefaultDataSource.Factory(this, okHttpFactory)
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(audioEffectsProcessor))
                    .build()
            }
        }

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> emitState("waiting", exo)
                    Player.STATE_READY -> {
                        emitState("loadedmetadata", exo)
                        emitState("durationchange", exo)
                        emitState("canplay", exo)
                        if (exo.playWhenReady) emitState("playing", exo)
                    }
                    Player.STATE_ENDED -> {
                        emitState("timeupdate", exo)
                        emitState("ended", exo)
                    }
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) {
                    emitState("play", exo)
                    if (exo.playbackState == Player.STATE_READY) {
                        emitState("playing", exo)
                    }
                } else {
                    emitState("pause", exo)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    emitState("playing", exo)
                } else if (!exo.playWhenReady && exo.playbackState != Player.STATE_ENDED) {
                    emitState("pause", exo)
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    emitState("seeked", exo)
                    emitState("timeupdate", exo)
                }
            }

            override fun onPlaybackParametersChanged(params: PlaybackParameters) {
                emitState("ratechange", exo)
            }

            override fun onPlayerError(error: PlaybackException) {
                LinerPlaybackBridge.emitEvent(
                    PlayerEventPayload(
                        type = "error",
                        currentTimeSec = exo.currentPosition.coerceAtLeast(0L) / 1000.0,
                        paused = true,
                        readyState = 0,
                        networkState = 3,
                        errorCode = 2,
                        errorMessage = error.message ?: error.errorCodeName,
                    ),
                )
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (mediaItem == null) return
                val isTransition = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                if (!isTransition) return

                val newTrackId = mediaItem.mediaId
                if (newTrackId.isBlank() || newTrackId == currentTrackId) return

                currentTrackId = newTrackId
                val promoted = stagedNextTrack?.takeIf { it.trackId == newTrackId }
                if (promoted != null) {
                    lastUrl = promoted.url
                    lastTitle = promoted.title
                    lastArtist = promoted.artist
                    lastAlbum = promoted.album
                    lastCoverUrl = promoted.coverUrl
                    LinerPlaybackBridge.lastLoadedTrack = promoted
                    LinerPlaybackBridge.lastPositionMs = 0L
                    stagedNextTrack = null
                }

                if (exo.currentMediaItemIndex > 0) {
                    exo.removeMediaItems(0, exo.currentMediaItemIndex)
                }

                LinerPlaybackBridge.emitEvent(
                    PlayerEventPayload(
                        type = "trackchange",
                        trackId = newTrackId,
                        currentTimeSec = 0.0,
                        durationSec = if (exo.duration != C.TIME_UNSET && exo.duration > 0) exo.duration / 1000.0 else null,
                        paused = !exo.playWhenReady,
                        readyState = 4,
                        networkState = 1,
                    ),
                )
            }
        })

        val forwardingPlayer = object : ForwardingPlayer(exo) {
            override fun play() {
                super.play()
                LinerPlaybackBridge.emitAction("play")
            }

            override fun pause() {
                super.pause()
                LinerPlaybackBridge.emitAction("pause")
            }

            override fun seekTo(positionMs: Long) {
                super.seekTo(positionMs)
                LinerPlaybackBridge.emitAction("seekto", positionMs.coerceAtLeast(0L) / 1000.0)
            }

            override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
                super.seekTo(mediaItemIndex, positionMs)
                LinerPlaybackBridge.emitAction("seekto", positionMs.coerceAtLeast(0L) / 1000.0)
            }

            override fun seekToNext() {
                if (exo.hasNextMediaItem()) {
                    super.seekToNext()
                } else {
                    LinerPlaybackBridge.emitAction("next")
                }
            }

            override fun seekToNextMediaItem() {
                if (exo.hasNextMediaItem()) {
                    super.seekToNextMediaItem()
                } else {
                    LinerPlaybackBridge.emitAction("next")
                }
            }

            override fun seekToPrevious() {
                LinerPlaybackBridge.emitAction("prev")
            }

            override fun seekToPreviousMediaItem() {
                LinerPlaybackBridge.emitAction("prev")
            }

            override fun hasNextMediaItem(): Boolean = true
            override fun hasPreviousMediaItem(): Boolean = true

            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .addAll(
                        Player.COMMAND_PLAY_PAUSE,
                        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_NEXT,
                        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_PREVIOUS,
                        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    )
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return when (command) {
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    -> true
                    else -> super.isCommandAvailable(command)
                }
            }
        }

        val sessionActivityIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            sessionActivityIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val session = MediaSession.Builder(this, forwardingPlayer)
            .setSessionActivity(pendingIntent)
            .build()
        mediaSession = session
        addSession(session)

        player = exo
        LinerPlaybackBridge.serviceInstance = this
        mainHandler.post(progressTicker)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0 || p.playbackState == Player.STATE_ENDED) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(progressTicker)
        player?.let { p ->
            if (p.playWhenReady) {
                emitState("pause", p)
            }
        }
        LinerPlaybackBridge.serviceInstance = null
        mediaSession?.run {
            removeSession(this)
            player.release()
            release()
        }
        mediaSession = null
        player = null
        super.onDestroy()
    }

    private fun resolveUri(rawUrl: String): Uri {
        if (rawUrl.startsWith("liner-local://")) {
            val parsed = Uri.parse(rawUrl)
            val bucket = parsed.host ?: ""
            val id = parsed.path?.trimStart('/') ?: ""
            val located = LinerMediaStores.locateByUrl(this, bucket, id)
            if (located != null && located.file.exists()) {
                return Uri.fromFile(located.file)
            }
        }
        return Uri.parse(rawUrl)
    }

    private fun buildMetadata(title: String, artist: String, album: String, coverUrl: String?): MediaMetadata {
        val b = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album.ifEmpty { "Liner" })
        if (!coverUrl.isNullOrEmpty() && (coverUrl.startsWith("https://") || coverUrl.startsWith("http://"))) {
            b.setArtworkUri(Uri.parse(coverUrl))
        } else if (!coverUrl.isNullOrEmpty() && coverUrl.startsWith("liner-local://")) {
            b.setArtworkUri(resolveUri(coverUrl))
        }
        return b.build()
    }

    private fun emitState(type: String, p: ExoPlayer) {
        val ready = when (p.playbackState) {
            Player.STATE_READY -> 4
            Player.STATE_BUFFERING -> 2
            Player.STATE_ENDED -> 4
            else -> 0
        }
        val durMs = p.duration
        val durationSec = if (durMs != C.TIME_UNSET && durMs > 0) durMs / 1000.0 else null
        val isPaused = !p.playWhenReady || p.playbackState == Player.STATE_ENDED || p.playbackState == Player.STATE_IDLE
        LinerPlaybackBridge.emitEvent(
            PlayerEventPayload(
                type = type,
                currentTimeSec = p.currentPosition.coerceAtLeast(0L) / 1000.0,
                durationSec = durationSec,
                bufferedEndSec = p.bufferedPosition.coerceAtLeast(0L) / 1000.0,
                paused = isPaused,
                readyState = ready,
                networkState = if (p.playbackState == Player.STATE_BUFFERING) 2 else 1,
            ),
        )
    }

    private fun loadTrackInternal(
        exo: ExoPlayer,
        url: String,
        trackId: String,
        title: String,
        artist: String,
        album: String,
        coverUrl: String?,
        startPositionMs: Long,
        autoplay: Boolean,
    ) {
        currentTrackId = trackId
        lastUrl = url
        lastTitle = title
        lastArtist = artist
        lastAlbum = album
        lastCoverUrl = coverUrl
        stagedNextTrack = null

        val uri = resolveUri(url)
        val meta = buildMetadata(title, artist, album, coverUrl)
        val item = MediaItem.Builder()
            .setMediaId(trackId)
            .setUri(uri)
            .setMediaMetadata(meta)
            .build()

        exo.setMediaItem(item, startPositionMs.coerceAtLeast(0L))
        exo.prepare()
        exo.playWhenReady = autoplay
        if (autoplay) {
            mediaSession?.let { onUpdateNotification(it, true) }
        }
    }

    fun loadTrack(
        url: String,
        trackId: String,
        title: String,
        artist: String,
        album: String,
        coverUrl: String?,
        startPositionMs: Long,
        autoplay: Boolean,
    ) {
        mainHandler.post {
            val exo = player ?: return@post
            loadTrackInternal(exo, url, trackId, title, artist, album, coverUrl, startPositionMs, autoplay)
        }
    }

    fun playOrReload(
        fallbackUrl: String?,
        trackId: String,
        title: String,
        artist: String,
        album: String,
        coverUrl: String?,
        fallbackPositionMs: Long,
    ) {
        mainHandler.post {
            val exo = player ?: return@post
            if (exo.mediaItemCount == 0 && !fallbackUrl.isNullOrBlank()) {
                loadTrackInternal(
                    exo,
                    fallbackUrl,
                    trackId,
                    title,
                    artist,
                    album,
                    coverUrl,
                    fallbackPositionMs,
                    autoplay = true,
                )
                return@post
            }
            if (exo.playbackState == Player.STATE_IDLE && exo.currentMediaItem != null) {
                exo.prepare()
            } else if (exo.playbackState == Player.STATE_ENDED && exo.currentMediaItem != null) {
                exo.seekTo(0L)
            }
            exo.playWhenReady = true
            exo.play()
            mediaSession?.let { onUpdateNotification(it, true) }
            emitState("play", exo)
        }
    }

    fun play() {
        mainHandler.post {
            player?.let {
                if (it.playbackState == Player.STATE_IDLE && it.currentMediaItem != null) {
                    it.prepare()
                } else if (it.playbackState == Player.STATE_ENDED && it.currentMediaItem != null) {
                    it.seekTo(0L)
                }
                it.playWhenReady = true
                it.play()
                mediaSession?.let { session -> onUpdateNotification(session, true) }
                emitState("play", it)
            }
        }
    }

    fun pause() {
        mainHandler.post {
            player?.let {
                it.playWhenReady = false
                it.pause()
                emitState("pause", it)
            }
        }
    }

    fun stopPlayback() {
        mainHandler.post {
            player?.let {
                it.stop()
                it.clearMediaItems()
                emitState("emptied", it)
            }
        }
    }

    fun seekTo(positionMs: Long) {
        mainHandler.post {
            player?.seekTo(positionMs.coerceAtLeast(0L))
        }
    }

    fun setVolume(volume: Float) {
        mainHandler.post {
            player?.volume = volume.coerceIn(0f, 1f)
        }
    }

    fun setPlaybackParameters(speed: Float, pitch: Float) {
        mainHandler.post {
            val s = speed.coerceIn(0.25f, 4f)
            val p = pitch.coerceIn(0.25f, 4f)
            player?.playbackParameters = PlaybackParameters(s, p)
        }
    }

    fun setAudioEffects(
        eqEnabled: Boolean,
        eqGains: FloatArray,
        reverbEnabled: Boolean,
        reverbLevel: Float,
    ) {
        audioEffectsProcessor.updateParams(eqEnabled, eqGains, reverbEnabled, reverbLevel)
    }

    fun updateMetadata(title: String, artist: String, album: String, coverUrl: String?) {
        mainHandler.post {
            lastTitle = title
            lastArtist = artist
            lastAlbum = album
            lastCoverUrl = coverUrl
            val exo = player ?: return@post
            val current = exo.currentMediaItem ?: return@post
            val updated = current.buildUpon()
                .setMediaMetadata(buildMetadata(title, artist, album, coverUrl))
                .build()
            exo.replaceMediaItem(exo.currentMediaItemIndex, updated)
        }
    }
    fun setNextTrack(
        url: String,
        trackId: String,
        title: String,
        artist: String,
        album: String,
        coverUrl: String?,
    ) {
        mainHandler.post {
            val exo = player ?: return@post
            if (exo.mediaItemCount == 0 || trackId == currentTrackId) return@post

            val uri = resolveUri(url)
            val meta = buildMetadata(title, artist, album, coverUrl)
            val nextItem = MediaItem.Builder()
                .setMediaId(trackId)
                .setUri(uri)
                .setMediaMetadata(meta)
                .build()

            val removeFrom = exo.currentMediaItemIndex + 1
            if (exo.mediaItemCount > removeFrom) {
                exo.removeMediaItems(removeFrom, exo.mediaItemCount)
            }
            exo.addMediaItem(nextItem)
            stagedNextTrack = LoadedTrack(url, trackId, title, artist, album, coverUrl)
        }
    }

    fun clearNextTrack() {
        mainHandler.post {
            val exo = player ?: return@post
            val removeFrom = exo.currentMediaItemIndex + 1
            if (exo.mediaItemCount > removeFrom) {
                exo.removeMediaItems(removeFrom, exo.mediaItemCount)
            }
            stagedNextTrack = null
        }
    }

    fun getPlaybackSnapshot(callback: (PlaybackSnapshot) -> Unit) {
    mainHandler.post {
        val exo = player
        if (exo == null || exo.mediaItemCount == 0) {
            val cached = LinerPlaybackBridge.lastLoadedTrack
            callback(
                PlaybackSnapshot(
                    hasMediaItem = false,
                    url = cached?.url.orEmpty(),
                    trackId = cached?.trackId.orEmpty(),
                    title = cached?.title.orEmpty(),
                    artist = cached?.artist.orEmpty(),
                    album = cached?.album ?: "Liner",
                    coverUrl = cached?.coverUrl,
                    currentTimeSec = LinerPlaybackBridge.lastPositionMs / 1000.0,
                    durationSec = null,
                    bufferedEndSec = 0.0,
                    paused = true,
                    readyState = 0,
                    playbackRate = 1f,
                    pitch = 1f,
                ),
            )
            return@post
        }
        val ready = when (exo.playbackState) {
            Player.STATE_READY -> 4
            Player.STATE_BUFFERING -> 2
            Player.STATE_ENDED -> 4
            else -> 0
        }
        val durMs = exo.duration
        val durationSec = if (durMs != C.TIME_UNSET && durMs > 0) durMs / 1000.0 else null
        val isPaused = !exo.playWhenReady ||
            exo.playbackState == Player.STATE_ENDED ||
            exo.playbackState == Player.STATE_IDLE
        callback(
            PlaybackSnapshot(
                hasMediaItem = true,
                url = lastUrl,
                trackId = currentTrackId,
                title = lastTitle,
                artist = lastArtist,
                album = lastAlbum,
                coverUrl = lastCoverUrl,
                currentTimeSec = exo.currentPosition.coerceAtLeast(0L) / 1000.0,
                durationSec = durationSec,
                bufferedEndSec = exo.bufferedPosition.coerceAtLeast(0L) / 1000.0,
                paused = isPaused,
                readyState = ready,
                playbackRate = exo.playbackParameters.speed,
                pitch = exo.playbackParameters.pitch,
            ),
        )
    }
    }
}

