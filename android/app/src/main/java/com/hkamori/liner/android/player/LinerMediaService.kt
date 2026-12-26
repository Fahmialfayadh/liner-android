package com.hkamori.liner.android.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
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
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.hkamori.liner.android.MainActivity
import com.hkamori.liner.android.net.LinerHttpClient
import com.hkamori.liner.android.storage.LinerMediaStores

object LinerMediaContract {
    const val CMD_LOAD_TRACK = "com.hkamori.liner.CMD_LOAD_TRACK"
    const val CMD_STAGE_QUEUE = "com.hkamori.liner.CMD_STAGE_QUEUE"
    const val CMD_CLEAR_NEXT = "com.hkamori.liner.CMD_CLEAR_NEXT"
    const val CMD_SET_REPEAT_MODE = "com.hkamori.liner.CMD_SET_REPEAT_MODE"
    const val CMD_SET_AUDIO_EFFECTS = "com.hkamori.liner.CMD_SET_AUDIO_EFFECTS"
    const val CMD_UPDATE_METADATA = "com.hkamori.liner.CMD_UPDATE_METADATA"
    const val EVT_MEDIA_ACTION = "com.hkamori.liner.EVT_MEDIA_ACTION"

    const val KEY_URL = "url"
    const val KEY_TRACK_ID = "trackId"
    const val KEY_EXPECTED_CURRENT_TRACK_ID = "expectedCurrentTrackId"
    const val KEY_REPEAT_MODE = "repeatMode"
    const val KEY_TITLE = "title"
    const val KEY_ARTIST = "artist"
    const val KEY_ALBUM = "album"
    const val KEY_COVER_URL = "coverUrl"
    const val KEY_START_POS_MS = "startPositionMs"
    const val KEY_AUTOPLAY = "autoplay"

    const val KEY_URLS = "urls"
    const val KEY_TRACK_IDS = "trackIds"
    const val KEY_TITLES = "titles"
    const val KEY_ARTISTS = "artists"
    const val KEY_ALBUMS = "albums"
    const val KEY_COVER_URLS = "coverUrls"

    const val KEY_EQ_ENABLED = "eqEnabled"
    const val KEY_EQ_GAINS = "eqGains"
    const val KEY_REVERB_ENABLED = "reverbEnabled"
    const val KEY_REVERB_LEVEL = "reverbLevel"

    const val KEY_ACTION = "action"
    const val EXTRA_RAW_URL = "liner_raw_url"
}

@OptIn(UnstableApi::class)
class LinerMediaService : MediaSessionService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioEffectsProcessor = LinerAudioEffectsProcessor()
    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var transientErrorRetries: Int = 0
    private var consecutiveBgErrorSkips: Int = 0
    private var pendingErrorRecovery: Runnable? = null

    private fun cancelPendingErrorRecovery() {
        pendingErrorRecovery?.let { mainHandler.removeCallbacks(it) }
        pendingErrorRecovery = null
    }

    override fun onCreate() {
        super.onCreate()
        LinerMediaStores.init(this)

        val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .build()
            .apply {
                setSmallIcon(androidx.media3.session.R.drawable.media3_notification_small_icon)
            }
        setMediaNotificationProvider(notificationProvider)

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
                if (state == Player.STATE_READY) {
                    cancelPendingErrorRecovery()
                    transientErrorRetries = 0
                    consecutiveBgErrorSkips = 0
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                cancelPendingErrorRecovery()
                val failedItemId = exo.currentMediaItem?.mediaId
                val isDecoderError = error.errorCodeName.contains("DECODER")
                val isHttpAuthOrGone = error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                if (
                    exo.playWhenReady &&
                    !isDecoderError &&
                    !isHttpAuthOrGone &&
                    transientErrorRetries < 1 &&
                    failedItemId != null
                ) {
                    transientErrorRetries++
                    val pos = exo.currentPosition.coerceAtLeast(0L)
                    val retryTask = Runnable {
                        pendingErrorRecovery = null
                        val p = player ?: return@Runnable
                        if (
                            p.currentMediaItem?.mediaId == failedItemId &&
                            p.playbackState == Player.STATE_IDLE &&
                            p.playWhenReady
                        ) {
                            p.seekTo(pos)
                            p.prepare()
                            p.play()
                        }
                    }
                    pendingErrorRecovery = retryTask
                    mainHandler.postDelayed(retryTask, 1000L)
                    return
                }

                // If WebView is frozen/killed in background and does not reload this failed item within 6s,
                // advance to the next staged item so playback keeps running instead of stalling permanently.
                if (
                    exo.playWhenReady &&
                    failedItemId != null &&
                    exo.hasNextMediaItem() &&
                    consecutiveBgErrorSkips < 2
                ) {
                    val skipTask = Runnable {
                        pendingErrorRecovery = null
                        val p = player ?: return@Runnable
                        if (
                            p.currentMediaItem?.mediaId == failedItemId &&
                            p.playbackState == Player.STATE_IDLE &&
                            p.playWhenReady &&
                            p.hasNextMediaItem()
                        ) {
                            consecutiveBgErrorSkips++
                            transientErrorRetries = 0
                            p.seekToNextMediaItem()
                            p.prepare()
                            p.play()
                        }
                    }
                    pendingErrorRecovery = skipTask
                    mainHandler.postDelayed(skipTask, 6000L)
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (mediaItem == null) return
                val isTransition = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                if (!isTransition) return

                // Trim already-played items asynchronously so MediaSession finishes broadcasting
                // the transition reason cleanly before the timeline mutates.
                val expectedId = mediaItem.mediaId
                mainHandler.post {
                    val p = player ?: return@post
                    if (p.currentMediaItem?.mediaId == expectedId && p.currentMediaItemIndex > 0) {
                        p.removeMediaItems(0, p.currentMediaItemIndex)
                    }
                }
            }
        })

        val forwardingPlayer = object : ForwardingPlayer(exo) {
            override fun seekToNext() {
                if (exo.hasNextMediaItem()) {
                    super.seekToNext()
                } else {
                    broadcastMediaAction("next")
                }
            }

            override fun seekToNextMediaItem() {
                if (exo.hasNextMediaItem()) {
                    super.seekToNextMediaItem()
                } else {
                    broadcastMediaAction("next")
                }
            }

            override fun seekToPrevious() {
                if (exo.currentPosition > 3000L) {
                    exo.seekTo(0L)
                } else {
                    broadcastMediaAction("prev")
                }
            }

            override fun seekToPreviousMediaItem() {
                if (exo.currentPosition > 3000L) {
                    exo.seekTo(0L)
                } else {
                    broadcastMediaAction("prev")
                }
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

        val callback = object : MediaSession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ): MediaSession.ConnectionResult {
                val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    .add(SessionCommand(LinerMediaContract.CMD_LOAD_TRACK, Bundle.EMPTY))
                    .add(SessionCommand(LinerMediaContract.CMD_STAGE_QUEUE, Bundle.EMPTY))
                    .add(SessionCommand(LinerMediaContract.CMD_CLEAR_NEXT, Bundle.EMPTY))
                    .add(SessionCommand(LinerMediaContract.CMD_SET_REPEAT_MODE, Bundle.EMPTY))
                    .add(SessionCommand(LinerMediaContract.CMD_SET_AUDIO_EFFECTS, Bundle.EMPTY))
                    .add(SessionCommand(LinerMediaContract.CMD_UPDATE_METADATA, Bundle.EMPTY))
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle,
            ): ListenableFuture<SessionResult> {
                val exoPlayer = player ?: return Futures.immediateFuture(
                    SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE),
                )
                when (customCommand.customAction) {
                    LinerMediaContract.CMD_LOAD_TRACK -> {
                        val url = args.getString(LinerMediaContract.KEY_URL).orEmpty()
                        val trackId = args.getString(LinerMediaContract.KEY_TRACK_ID).orEmpty()
                        val title = args.getString(LinerMediaContract.KEY_TITLE).orEmpty()
                        val artist = args.getString(LinerMediaContract.KEY_ARTIST).orEmpty()
                        val album = args.getString(LinerMediaContract.KEY_ALBUM) ?: "Liner"
                        val coverUrl = args.getString(LinerMediaContract.KEY_COVER_URL)
                        val startPosMs = args.getLong(LinerMediaContract.KEY_START_POS_MS, 0L).coerceAtLeast(0L)
                        val autoplay = args.getBoolean(LinerMediaContract.KEY_AUTOPLAY, false)
                        if (url.isNotBlank()) {
                            cancelPendingErrorRecovery()
                            transientErrorRetries = 0
                            consecutiveBgErrorSkips = 0
                            val item = buildMediaItem(url, trackId, title, artist, album, coverUrl)
                            exoPlayer.setMediaItem(item, startPosMs)
                            exoPlayer.prepare()
                            exoPlayer.playWhenReady = autoplay
                        }
                    }

                    LinerMediaContract.CMD_STAGE_QUEUE -> {
                        if (exoPlayer.mediaItemCount == 0) {
                            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }
                        val currentId = exoPlayer.currentMediaItem?.mediaId.orEmpty()
                        val expectedCurrentId = args.getString(LinerMediaContract.KEY_EXPECTED_CURRENT_TRACK_ID).orEmpty()
                        if (expectedCurrentId.isNotBlank() && expectedCurrentId != currentId) {
                            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }
                        val urls = args.getStringArrayList(LinerMediaContract.KEY_URLS) ?: arrayListOf()
                        val trackIds = args.getStringArrayList(LinerMediaContract.KEY_TRACK_IDS) ?: arrayListOf()
                        val titles = args.getStringArrayList(LinerMediaContract.KEY_TITLES) ?: arrayListOf()
                        val artists = args.getStringArrayList(LinerMediaContract.KEY_ARTISTS) ?: arrayListOf()
                        val albums = args.getStringArrayList(LinerMediaContract.KEY_ALBUMS) ?: arrayListOf()
                        val coverUrls = args.getStringArrayList(LinerMediaContract.KEY_COVER_URLS) ?: arrayListOf()

                        val items = mutableListOf<MediaItem>()
                        val rawUrls = mutableListOf<String>()
                        val count = minOf(urls.size, trackIds.size)
                        for (i in 0 until count) {
                            val u = urls[i]
                            val tid = trackIds[i]
                            if (u.isBlank() || tid.isBlank()) continue
                            // Guard against duplicating the currently playing item at index 0 unless repeating a single-track queue.
                            if (i == 0 && tid == currentId && count == 1) continue
                            val t = titles.getOrNull(i).orEmpty()
                            val a = artists.getOrNull(i).orEmpty()
                            val alb = albums.getOrNull(i).orEmpty().ifEmpty { "Liner" }
                            val cov = coverUrls.getOrNull(i)?.takeIf { it.isNotBlank() }
                            items.add(buildMediaItem(u, tid, t, a, alb, cov))
                            rawUrls.add(u)
                        }

                        // Preserve matching prefix items so ExoPlayer keeps its gapless pre-buffer intact.
                        val baseIdx = exoPlayer.currentMediaItemIndex + 1
                        val existingCount = (exoPlayer.mediaItemCount - baseIdx).coerceAtLeast(0)
                        var commonPrefix = 0
                        val minLen = minOf(existingCount, items.size)
                        while (commonPrefix < minLen) {
                            val existing = exoPlayer.getMediaItemAt(baseIdx + commonPrefix)
                            val existingUrl = existing.mediaMetadata.extras?.getString(LinerMediaContract.EXTRA_RAW_URL).orEmpty()
                            if (existing.mediaId == items[commonPrefix].mediaId && existingUrl == rawUrls[commonPrefix]) {
                                commonPrefix++
                            } else {
                                break
                            }
                        }

                        val removeFrom = baseIdx + commonPrefix
                        if (exoPlayer.mediaItemCount > removeFrom) {
                            exoPlayer.removeMediaItems(removeFrom, exoPlayer.mediaItemCount)
                        }
                        if (commonPrefix < items.size) {
                            exoPlayer.addMediaItems(items.subList(commonPrefix, items.size))
                        }
                    }

                    LinerMediaContract.CMD_CLEAR_NEXT -> {
                        val removeFrom = exoPlayer.currentMediaItemIndex + 1
                        if (exoPlayer.mediaItemCount > removeFrom) {
                            exoPlayer.removeMediaItems(removeFrom, exoPlayer.mediaItemCount)
                        }
                    }

                    LinerMediaContract.CMD_SET_REPEAT_MODE -> {
                        val mode = args.getString(LinerMediaContract.KEY_REPEAT_MODE).orEmpty()
                        exoPlayer.repeatMode = if (mode == "one") Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                    }

                    LinerMediaContract.CMD_SET_AUDIO_EFFECTS -> {
                        val eqEnabled = args.getBoolean(LinerMediaContract.KEY_EQ_ENABLED, false)
                        val eqGains = args.getFloatArray(LinerMediaContract.KEY_EQ_GAINS) ?: FloatArray(10)
                        val reverbEnabled = args.getBoolean(LinerMediaContract.KEY_REVERB_ENABLED, false)
                        val reverbLevel = args.getFloat(LinerMediaContract.KEY_REVERB_LEVEL, 0.35f)
                        audioEffectsProcessor.updateParams(eqEnabled, eqGains, reverbEnabled, reverbLevel)
                    }

                    LinerMediaContract.CMD_UPDATE_METADATA -> {
                        val current = exoPlayer.currentMediaItem
                        if (current != null) {
                            val title = args.getString(LinerMediaContract.KEY_TITLE).orEmpty()
                            val artist = args.getString(LinerMediaContract.KEY_ARTIST).orEmpty()
                            val album = args.getString(LinerMediaContract.KEY_ALBUM) ?: "Liner"
                            val coverUrl = args.getString(LinerMediaContract.KEY_COVER_URL)
                            val rawUrl = current.mediaMetadata.extras?.getString(LinerMediaContract.EXTRA_RAW_URL).orEmpty()
                            val updated = current.buildUpon()
                                .setMediaMetadata(buildMetadata(rawUrl, title, artist, album, coverUrl))
                                .build()
                            exoPlayer.replaceMediaItem(exoPlayer.currentMediaItemIndex, updated)
                        }
                    }
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }

        val session = MediaSession.Builder(this, forwardingPlayer)
            .setSessionActivity(pendingIntent)
            .setCallback(callback)
            .build()
        mediaSession = session
        addSession(session)

        player = exo
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = mediaSession?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0 || p.playbackState == Player.STATE_ENDED) {
            pauseAllPlayersAndStopSelf()
        }
    }

    override fun onDestroy() {
        cancelPendingErrorRecovery()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        player = null
        super.onDestroy()
    }

    private fun broadcastMediaAction(action: String) {
        val session = mediaSession ?: return
        val bundle = Bundle().apply {
            putString(LinerMediaContract.KEY_ACTION, action)
        }
        session.broadcastCustomCommand(
            SessionCommand(LinerMediaContract.EVT_MEDIA_ACTION, Bundle.EMPTY),
            bundle,
        )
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

    private fun buildMediaItem(
        rawUrl: String,
        trackId: String,
        title: String,
        artist: String,
        album: String,
        coverUrl: String?,
    ): MediaItem {
        return MediaItem.Builder()
            .setMediaId(trackId)
            .setUri(resolveUri(rawUrl))
            .setMediaMetadata(buildMetadata(rawUrl, title, artist, album, coverUrl))
            .build()
    }

    private fun buildMetadata(
        rawUrl: String,
        title: String,
        artist: String,
        album: String,
        coverUrl: String?,
    ): MediaMetadata {
        val extras = Bundle().apply {
            putString(LinerMediaContract.EXTRA_RAW_URL, rawUrl)
        }
        val b = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album.ifEmpty { "Liner" })
            .setExtras(extras)
        if (!coverUrl.isNullOrEmpty() && (coverUrl.startsWith("https://") || coverUrl.startsWith("http://"))) {
            b.setArtworkUri(Uri.parse(coverUrl))
        } else if (!coverUrl.isNullOrEmpty() && coverUrl.startsWith("liner-local://")) {
            b.setArtworkUri(resolveUri(coverUrl))
        }
        return b.build()
    }
}
