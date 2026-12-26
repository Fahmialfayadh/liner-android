import { usePlayerStore } from "../store/playerStore";
import { ApiError } from "@/shared/api";
import { log } from "@/shared/utils/logger";
import { linerDb, audioCache } from "@/shared/storage";
import { isStandaloneAudioFile } from "@/shared/storage/audioFormat";
import type { Track } from "@/shared/types";
import { markLinerStreamFailed } from "@/shared/media/liner/linerPlayback";
import { isLocalTrackId } from "@/shared/media/local";
import { isSavedTrack } from "@/shared/media/saved";
import { toSoundCloudTrackId } from "@/shared/media/soundcloud";
import { pitchShifter } from "./pitchShifter";
import { FLAT_EQ, isEqActive } from "./equalizer";
import { isNativeAudioElement, NativeAudioElement } from "./nativeAudioElement";
import { isAndroidApp } from "@/shared/platform/runtime";
import { saveAudioCacheBytesToAndroid } from "@/shared/platform/androidElectronAdapter";
import { LinerPlayer, LinerStorage } from "@/shared/platform/androidPlugins";
import {
  applyAudioSink,
  evaluateOutputChange,
  listAudioOutputDevices,
  SYSTEM_DEFAULT_DEVICE_ID,
  type AudioOutputSnapshot,
} from "./audioOutput";
import { resolvePlaybackStream, type PlaybackStream } from "./streamResolver";
import { logNowPlaying, getStreamOrigin } from "./nowPlayingLog";
import type { PlaybackSource } from "./playbackStream";
import {
  downloadAudioBytes,
  isBotCheckError,
  isYoutubeSignInDeclined,
  isYoutubeSignedIn,
  prefersSignInPrompt,
  requestYoutubeSignIn,
  toVideoId,
} from "@/shared/youtube";

export interface PlayerNerdStats {
  trackId: string | null;
  videoId: string | null;
  source: PlaybackSource | "cache" | null;
  clientName: string | null;
  tvAuth: boolean;
  youtubeSignedIn: boolean;
  standIn: boolean;
  fromCache: boolean;
  cacheBytes: number | null;
  mimeType: string | null;
  codec: string | null;
  bitrate: number | null;
  itag: number | null;
  contentLength: number | null;
  requestedAtMs: number | null;
  ttfbMs: number;
  expiresAtMs: number | null;
  recoveryAttempts: number;
  currentTimeSec: number;
  durationSec: number;
  readyState: number;
  networkState: number;
  bufferedStartSec: number;
  bufferedEndSec: number;
  bufferAheadSec: number;
  volume: number;
  playbackRate: number;
  pitchSemitones: number;
  isPitchLinked: boolean;
  isEqEnabled: boolean;
  isReverbEnabled: boolean;
  audioOutputDeviceId: string;
  audioContextState: AudioContextState | "bypass";
  audioContextSampleRate: number | null;
  isBlobUrl: boolean;
}

// error recovery tuning (see the audio "error" handler)
const RECOVERY_HOLD_MS = 3000;
const WAITING_GRACE_MS = 300; // a buffering hiccup shorter than this never shows // must play this far past a recovery before it may retry again
const MAX_STAGED_QUEUE_TRACKS = 10;
const STAGE_RESOLVE_CONCURRENCY = 4;
const MAX_RESOLVED_STAGE_MEMO = 64;

export class PlayerRuntime {
  private audio: HTMLAudioElement;
  private currentTrackId: string | null = null;
  private loadEpoch = 0;
  private loadAbortController: AbortController | null = null;
  private isResetting = false;
  private fadeTimer: ReturnType<typeof setTimeout> | null = null;
  private loadStartTime = 0;
  private ttfbMs = 0;
  private activePlayPromise: Promise<void> | null = null;
  private activeBlobUrl: string | null = null;
  private releaseActiveStream: (() => void) | null = null;
  // track whose audio is attached to the element right now. During a skip the old
  // source stays attached (paused) until the next one is ready, so this can lag
  // currentTrackId for a moment.
  private attachedTrackId: string | null = null;
  // the attached source is a presigned r2 url (not a blob, not youtube)
  private attachedFromLiner = false;
  private preloadingTrackId: string | null = null;
  private preloadingPromise: Promise<void> | null = null;
  private preloadAbortController: AbortController | null = null;
  private stageAbortController: AbortController | null = null;
  private pendingStageTracks: Track[] = [];
  private resolvedStageUrls = new Map<
    string,
    { url: string; expiresAtMs: number | null }
  >();
  private backgroundCacheAbortController: AbortController | null = null;
  private currentSessionExpiresAt: number | null = null;
  private recoveryAttempts = 0;
  // after a recovery, the retry budget only refills once playback gets past this
  // position: a "playing" event alone is not proof (a bad frame further on would
  // otherwise error -> recover -> play -> error forever, reloading every time)
  private recoveryHoldUntilMs: number | null = null;
  // a "waiting" only becomes the loading state if it lasts: a seek inside an already
  // loaded / cached track fires waiting -> playing within milliseconds, and flipping
  // the status for that re-animated the play / pause button on every seek
  private waitingTimer: ReturnType<typeof setTimeout> | null = null;
  private lastOutputSnapshot: AudioOutputSnapshot | null = null;
  private deviceChangeTimer: ReturnType<typeof setTimeout> | null = null;
  private streamMeta: {
    trackId: string;
    videoId: string | null;
    source: PlaybackSource | "cache";
    clientName: string | null;
    tvAuth: boolean;
    standIn: boolean;
    fromCache: boolean;
    cacheBytes: number | null;
    mimeType: string | null;
    codec: string | null;
    bitrate: number | null;
    itag: number | null;
    contentLength: number | null;
    requestedAtMs: number;
  } | null = null;
  public onEnded?: () => void;
  public onError?: (info: { trackId: string; message: string }) => void;
  public onNativeTrackChange?: (
    trackId: string,
    options?: { paused?: boolean },
  ) => void;

  constructor() {
    if (isAndroidApp()) {
      this.audio = new NativeAudioElement() as unknown as HTMLAudioElement;
    } else {
      const win =
        typeof window !== "undefined"
          ? (window as Window & { __liner_audio?: HTMLAudioElement })
          : null;
      let audio =
        win?.__liner_audio ||
        (typeof document !== "undefined"
          ? (document.getElementById("liner-audio") as HTMLAudioElement | null)
          : null);
      if (!audio) {
        audio = new Audio();
        audio.id = "liner-audio";
        audio.crossOrigin = "anonymous";
        audio.preload = "auto";
        if (typeof document !== "undefined") {
          document.body.appendChild(audio);
        }
      }
      if (win) {
        win.__liner_audio = audio;
      }
      this.audio = audio;
    }
    this.setupAudioListeners(this.audio);

    const initialVolume = usePlayerStore.getState().volume;
    this.audio.volume = initialVolume;
    this.applyPlaybackRateAndPitch();
    void this.applyOutputDevice(usePlayerStore.getState().audioOutputDeviceId);
    log("cyan", "boot", `volume ${initialVolume}`);

    usePlayerStore.subscribe((state, prevState) => {
      if (state.status !== prevState.status) {
        this.syncMediaSessionState(state.status);
      }
      if (state.volume !== prevState.volume) {
        this.cancelFade();
        if (!this.audio.paused) {
          this.audio.volume = state.volume;
        }
      }
      if (state.audioOutputDeviceId !== prevState.audioOutputDeviceId) {
        void this.applyOutputDevice(state.audioOutputDeviceId);
      }
      if (
        state.playbackRate !== prevState.playbackRate ||
        state.isPitchLinked !== prevState.isPitchLinked ||
        state.pitchSemitones !== prevState.pitchSemitones ||
        state.isReverbEnabled !== prevState.isReverbEnabled ||
        state.reverbLevel !== prevState.reverbLevel ||
        state.isEqEnabled !== prevState.isEqEnabled ||
        state.eqGains !== prevState.eqGains
      ) {
        const rate = state.playbackRate ?? 1;
        const preservesPitch = !state.isPitchLinked;
        this.applyPlaybackRateAndPitch(rate, preservesPitch);
      }
    });

    if (isNativeAudioElement(this.audio)) {
      if (typeof document !== "undefined") {
        document.addEventListener("visibilitychange", () => {
          if (document.visibilityState === "visible") {
            void this.syncNativePlayback(true);
          }
        });
      }
    } else {
      this.setupDeviceChangeListener();
      this.setupMediaSession();
    }
    log("green", "boot", "player runtime initialized");
  }

  public isNativePlayback(): boolean {
    return isNativeAudioElement(this.audio);
  }

  public setRepeatMode(mode: "off" | "all" | "one"): void {
    if (!isNativeAudioElement(this.audio)) return;
    this.audio.setNativeRepeatMode(mode === "one" ? "one" : "off");
  }

  public clearStagedQueue(): void {
    this.pendingStageTracks = [];
    this.stageAbortController?.abort();
    this.stageAbortController = null;
    if (isNativeAudioElement(this.audio)) {
      void LinerPlayer.clearNextTrack().catch(() => undefined);
    }
  }

  public async syncNativePlayback(
    fromVisibility: boolean = false,
  ): Promise<boolean> {
    if (!isNativeAudioElement(this.audio)) return false;
    try {
      const snap = await LinerPlayer.getState();
      if (!snap.hasMediaItem || !snap.trackId) return false;
      if (!fromVisibility && this.currentTrackId) return false;

      const store = usePlayerStore.getState();
      // Player.STATE_ENDED == 4 in Media3: if ExoPlayer finished its staged queue while WebView was frozen
      // and the user did NOT pause (playWhenReady is still true), advance immediately upon reopening.
      const nativePlayWhenReady = snap.playWhenReady ?? !snap.paused;
      if (snap.playbackState === 4 && nativePlayWhenReady) {
        this.currentTrackId = snap.trackId;
        this.attachedTrackId = snap.trackId;
        this.currentSessionExpiresAt = null;
        this.attachedFromLiner = false;
        if (store.currentTrack?.id !== snap.trackId) {
          if (this.onNativeTrackChange) {
            this.onNativeTrackChange(snap.trackId, { paused: false });
          } else {
            const idx = store.queue.findIndex((t) => t.id === snap.trackId);
            if (idx !== -1) {
              store.setCurrentTrack(store.queue[idx], idx);
            }
          }
        }
        this.onEnded?.();
        usePlayerStore
          .getState()
          .dispatch({ type: "SKIP_NEXT", isAutoEnd: true });
        return true;
      }

      if (!this.audio.reattachFromNativeState(snap)) return false;

      this.currentTrackId = snap.trackId;
      this.attachedTrackId = snap.trackId;
      this.currentSessionExpiresAt = null;
      this.attachedFromLiner = false;

      if (store.currentTrack?.id !== snap.trackId) {
        if (this.onNativeTrackChange) {
          this.onNativeTrackChange(snap.trackId, { paused: snap.paused });
        } else {
          const idx = store.queue.findIndex((t) => t.id === snap.trackId);
          if (idx !== -1) {
            store.setCurrentTrack(store.queue[idx], idx);
          }
        }
      }
      const latestStore = usePlayerStore.getState();
      if (typeof snap.currentTimeSec === "number") {
        latestStore.setPosition(Math.round(snap.currentTimeSec * 1000));
      }
      if (typeof snap.durationSec === "number" && snap.durationSec > 0) {
        latestStore.setDuration(Math.round(snap.durationSec * 1000));
      }
      latestStore.setStatus(snap.paused ? "paused" : "playing");
      this.applyPlaybackRateAndPitch();

      if (
        fromVisibility &&
        (snap.upcomingCount ?? 0) === 0 &&
        this.pendingStageTracks.length > 0
      ) {
        void this.flushStageQueueTracks();
      }
      return true;
    } catch {
      // Ignore if native bridge is unavailable (e.g. unit tests)
      return false;
    }
  }

  public async stageQueueTracks(tracks: Track[]): Promise<void> {
    this.pendingStageTracks = tracks.slice(0, MAX_STAGED_QUEUE_TRACKS);
    if (this.pendingStageTracks.length === 0) {
      this.clearStagedQueue();
      return;
    }
    await this.flushStageQueueTracks();
  }

  private rememberStagedUrl(
    trackId: string,
    url: string,
    expiresAtMs: number | null,
  ): void {
    if (this.resolvedStageUrls.size >= MAX_RESOLVED_STAGE_MEMO) {
      const oldestKey = this.resolvedStageUrls.keys().next().value;
      if (oldestKey) this.resolvedStageUrls.delete(oldestKey);
    }
    this.resolvedStageUrls.set(trackId, { url, expiresAtMs });
  }

  private toStagedItem(track: Track, url: string) {
    return {
      url,
      trackId: track.id,
      title: track.title,
      artist: track.artists,
      album: (track as { albumTitle?: string }).albumTitle || "Liner",
      coverUrl: track.coverUrl || undefined,
    };
  }

  private async flushStageQueueTracks(): Promise<void> {
    if (
      !isNativeAudioElement(this.audio) ||
      this.pendingStageTracks.length === 0
    )
      return;
    // Wait until the current track has actually been dispatched to ExoPlayer via load(),
    // otherwise CMD_LOAD_TRACK's setMediaItem() would wipe out the staged upcoming items.
    if (!this.currentTrackId || this.attachedTrackId !== this.currentTrackId) {
      return;
    }

    const expectedCurrentTrackId = this.currentTrackId;
    const tracks = [...this.pendingStageTracks];

    this.stageAbortController?.abort();
    const controller = new AbortController();
    this.stageAbortController = controller;

    type StagedItem = ReturnType<PlayerRuntime["toStagedItem"]>;
    type Slot = { status: "pending" | "ready" | "failed"; item?: StagedItem };
    const slots: Slot[] = tracks.map(() => ({ status: "pending" }));
    let lastPushedSignature = "";

    const pushContiguousPrefix = () => {
      if (controller.signal.aborted) return;
      if (this.currentTrackId !== expectedCurrentTrackId) return;
      const items: StagedItem[] = [];
      for (const slot of slots) {
        if (slot.status === "pending") break;
        if (slot.status === "ready" && slot.item) {
          items.push(slot.item);
        }
      }
      if (items.length === 0) return;
      const sig = items.map((x) => `${x.trackId}:${x.url}`).join("|");
      if (sig === lastPushedSignature) return;
      lastPushedSignature = sig;
      void LinerPlayer.stageQueue({
        expectedCurrentTrackId,
        items,
      }).catch(() => undefined);
    };

    // Phase 0 (fast path, ~10-20ms): check local / saved / Android disk cache / memoized URLs in parallel
    await Promise.all(
      tracks.map(async (track, idx) => {
        if (controller.signal.aborted || !track) {
          slots[idx] = { status: "failed" };
          return;
        }
        if (isLocalTrackId(track.id) || isSavedTrack(track.id)) {
          try {
            const stream = await resolvePlaybackStream(
              track,
              controller.signal,
            );
            if (stream?.url) {
              slots[idx] = {
                status: "ready",
                item: this.toStagedItem(track, stream.url),
              };
              return;
            }
          } catch {}
          slots[idx] = { status: "failed" };
          return;
        }

        const androidCached = await LinerStorage.hasAudioCache({
          trackId: track.id,
        }).catch(() => ({ exists: false, byteSize: 0, key: "" }));
        if (controller.signal.aborted) return;
        if (androidCached.exists && androidCached.byteSize > 0) {
          slots[idx] = {
            status: "ready",
            item: this.toStagedItem(
              track,
              `liner-local://cache-audio/${androidCached.key}`,
            ),
          };
          return;
        }

        const memo = this.resolvedStageUrls.get(track.id);
        if (
          memo &&
          (memo.expiresAtMs === null || Date.now() < memo.expiresAtMs - 60_000)
        ) {
          slots[idx] = {
            status: "ready",
            item: this.toStagedItem(track, memo.url),
          };
        }
      }),
    );

    if (controller.signal.aborted) return;
    pushContiguousPrefix();

    // Phase 1 (bounded parallel network resolution): resolve remaining uncached tracks quickly
    // and push contiguous prefix incrementally so even locking the screen 1s after Play stages tracks.
    const pendingIndices: number[] = [];
    for (let i = 0; i < slots.length; i++) {
      if (slots[i].status === "pending") pendingIndices.push(i);
    }
    if (pendingIndices.length === 0) return;

    let cursor = 0;
    const inFlightResolves = new Map<string, Promise<string | null>>();
    const resolveNetworkTrack = (
      track: Track,
      allowBlobPersist: boolean,
    ): Promise<string | null> => {
      const existing = inFlightResolves.get(track.id);
      if (existing) return existing;
      const run = (async (): Promise<string | null> => {
        try {
          const stream = await resolvePlaybackStream(track, controller.signal, {
            progressive: false,
          });
          if (controller.signal.aborted) return null;
          if (!stream.blob && stream.url) {
            this.rememberStagedUrl(track.id, stream.url, stream.expiresAtMs);
            return stream.url;
          }
          if (stream.blob && allowBlobPersist) {
            const bytes = new Uint8Array(await stream.blob.arrayBuffer());
            if (controller.signal.aborted) return null;
            const saved = await saveAudioCacheBytesToAndroid(
              track.id,
              bytes,
              stream.mimeType || stream.blob.type || "audio/webm",
            ).catch(() => ({ key: "", byteSize: 0, ok: false }));
            if (saved.ok && saved.key) {
              return `liner-local://cache-audio/${saved.key}`;
            }
          }
          return null;
        } catch {
          return null;
        }
      })();
      inFlightResolves.set(track.id, run);
      return run;
    };

    const worker = async () => {
      while (cursor < pendingIndices.length) {
        if (controller.signal.aborted) return;
        const idx = pendingIndices[cursor++];
        const track = tracks[idx];
        // Avoid downloading full SoundCloud HLS blobs for tracks far down the queue
        if (idx > 0 && toSoundCloudTrackId(track.id)) {
          slots[idx] = { status: "failed" };
          pushContiguousPrefix();
          continue;
        }
        const resolvedUrl = await resolveNetworkTrack(track, idx === 0);
        if (controller.signal.aborted) return;
        if (resolvedUrl) {
          slots[idx] = {
            status: "ready",
            item: this.toStagedItem(track, resolvedUrl),
          };
        } else {
          slots[idx] = { status: "failed" };
        }
        pushContiguousPrefix();
      }
    };

    const workerCount = Math.min(
      STAGE_RESOLVE_CONCURRENCY,
      pendingIndices.length,
    );
    await Promise.all(Array.from({ length: workerCount }, () => worker()));
  }

  private async applyOutputDevice(deviceId: string) {
    if (isNativeAudioElement(this.audio)) return;
    const target = deviceId || SYSTEM_DEFAULT_DEVICE_ID;
    pitchShifter.setPreferredSinkId(target);
    const result = await applyAudioSink(
      this.audio,
      pitchShifter.getContext(),
      target,
    );
    if (
      result.fellBackToDefault &&
      usePlayerStore.getState().audioOutputDeviceId !== SYSTEM_DEFAULT_DEVICE_ID
    ) {
      usePlayerStore
        .getState()
        .setAudioOutputDeviceId(SYSTEM_DEFAULT_DEVICE_ID);
    }
  }

  private setupDeviceChangeListener() {
    if (typeof navigator === "undefined" || !navigator.mediaDevices) return;

    const handleChange = async () => {
      const next = await listAudioOutputDevices();
      const selected = usePlayerStore.getState().audioOutputDeviceId;
      const { shouldPause, fallbackToDefault } = evaluateOutputChange(
        this.lastOutputSnapshot,
        next,
        selected,
      );
      this.lastOutputSnapshot = next;

      if (fallbackToDefault) {
        usePlayerStore
          .getState()
          .setAudioOutputDeviceId(SYSTEM_DEFAULT_DEVICE_ID);
        await this.applyOutputDevice(SYSTEM_DEFAULT_DEVICE_ID);
      }

      if (
        shouldPause &&
        usePlayerStore.getState().pauseOnDeviceChange &&
        !this.audio.paused &&
        usePlayerStore.getState().status === "playing"
      ) {
        this.pause();
      }
    };

    const onDeviceChange = () => {
      if (this.deviceChangeTimer) {
        clearTimeout(this.deviceChangeTimer);
      }
      this.deviceChangeTimer = setTimeout(() => {
        this.deviceChangeTimer = null;
        void handleChange();
      }, 150);
    };

    try {
      navigator.mediaDevices.addEventListener("devicechange", onDeviceChange);
      void listAudioOutputDevices().then((snapshot) => {
        this.lastOutputSnapshot = snapshot;
      });
    } catch {
      // ignore unsupported environments
    }
  }

  private setupMediaSession() {
    if (typeof navigator === "undefined" || !("mediaSession" in navigator))
      return;

    try {
      navigator.mediaSession.setActionHandler("play", () => {
        usePlayerStore.getState().dispatch({ type: "RESUME_REQUESTED" });
      });
      navigator.mediaSession.setActionHandler("pause", () => {
        usePlayerStore.getState().dispatch({ type: "PAUSE_REQUESTED" });
      });
      navigator.mediaSession.setActionHandler("previoustrack", () => {
        usePlayerStore.getState().dispatch({ type: "SKIP_PREVIOUS" });
      });
      navigator.mediaSession.setActionHandler("nexttrack", () => {
        usePlayerStore.getState().dispatch({ type: "SKIP_NEXT" });
      });
      navigator.mediaSession.setActionHandler("stop", () => {
        usePlayerStore.getState().dispatch({ type: "PAUSE_REQUESTED" });
      });
      const seekBy = (deltaSeconds: number) => {
        const st = usePlayerStore.getState();
        const max =
          st.durationMs > 0 ? st.durationMs : Number.POSITIVE_INFINITY;
        const next = Math.min(
          max,
          Math.max(0, st.positionMs + deltaSeconds * 1000),
        );
        st.dispatch({ type: "SEEK_COMMITTED", positionMs: Math.round(next) });
      };
      navigator.mediaSession.setActionHandler("seekbackward", (details) => {
        seekBy(-(details.seekOffset ?? 10));
      });
      navigator.mediaSession.setActionHandler("seekforward", (details) => {
        seekBy(details.seekOffset ?? 10);
      });
      navigator.mediaSession.setActionHandler("seekto", (details) => {
        if (details.seekTime !== undefined && !Number.isNaN(details.seekTime)) {
          usePlayerStore.getState().dispatch({
            type: "SEEK_COMMITTED",
            positionMs: Math.round(details.seekTime * 1000),
          });
        }
      });
    } catch {
      // ignore unsupported media session actions
    }
  }

  // windows' media controls (and apps built on them, like FluentFlyout) read this.
  // "loading" between tracks still reports playing so the session never looks finished.
  private syncMediaSessionState(status: string) {
    if (isNativeAudioElement(this.audio)) return;
    if (typeof navigator === "undefined" || !("mediaSession" in navigator))
      return;
    try {
      navigator.mediaSession.playbackState =
        status === "playing" || status === "loading"
          ? "playing"
          : status === "paused"
            ? "paused"
            : "none";
      if (status === "idle") navigator.mediaSession.metadata = null;
    } catch {
      // ignore unsupported environments
    }
  }

  // progress / seek bar in the system controls
  private syncMediaSessionPosition() {
    if (isNativeAudioElement(this.audio)) return;
    if (typeof navigator === "undefined" || !("mediaSession" in navigator))
      return;
    const ms = navigator.mediaSession as MediaSession & {
      setPositionState?: (state?: MediaPositionState) => void;
    };
    if (typeof ms.setPositionState !== "function") return;
    if (this.attachedTrackId !== this.currentTrackId) return;
    const duration = this.audio.duration;
    if (!Number.isFinite(duration) || duration <= 0) return;
    try {
      ms.setPositionState({
        duration,
        playbackRate: this.audio.playbackRate > 0 ? this.audio.playbackRate : 1,
        position: Math.min(duration, Math.max(0, this.audio.currentTime || 0)),
      });
    } catch {
      // ignore invalid transient states
    }
  }

  public updateMediaSessionMetadata(track: Track | null) {
    if (isNativeAudioElement(this.audio)) {
      if (track) {
        this.audio.setNativeMetadata({
          trackId: track.id,
          title: track.title,
          artist: track.artists,
          album:
            (track as { albumTitle?: string }).albumTitle ||
            track.album?.title ||
            "Liner",
          coverUrl: track.coverUrl || "",
        });
      }
      return;
    }
    if (typeof navigator === "undefined" || !("mediaSession" in navigator))
      return;
    if (!track) {
      navigator.mediaSession.metadata = null;
      return;
    }

    try {
      navigator.mediaSession.metadata = new MediaMetadata({
        title: track.title,
        artist: track.artists,
        album: (track as { albumTitle?: string }).albumTitle || "Liner",
        artwork: track.coverUrl
          ? [
              { src: track.coverUrl, sizes: "96x96", type: "image/jpeg" },
              { src: track.coverUrl, sizes: "256x256", type: "image/jpeg" },
              { src: track.coverUrl, sizes: "512x512", type: "image/jpeg" },
            ]
          : [],
      });
    } catch {
      // ignore metadata assignment failures
    }
  }

  private setupAudioListeners(audioEl: HTMLAudioElement) {
    audioEl.addEventListener("timeupdate", () => {
      if (this.isResetting || audioEl !== this.audio) return;
      if (!this.currentTrackId) return;
      const currentStatus = usePlayerStore.getState().status;
      if (
        isNativeAudioElement(audioEl) &&
        !audioEl.paused &&
        (currentStatus === "paused" ||
          (currentStatus === "loading" && audioEl.readyState >= 3))
      ) {
        usePlayerStore.getState().setStatus("playing");
      } else if (currentStatus === "loading") {
        return;
      }
      if (Number.isNaN(audioEl.currentTime)) return;

      const posMs = Math.round(audioEl.currentTime * 1000);
      usePlayerStore.getState().setPosition(posMs);
      if (
        this.recoveryHoldUntilMs !== null &&
        posMs >= this.recoveryHoldUntilMs
      ) {
        this.recoveryHoldUntilMs = null;
        this.recoveryAttempts = 0;
      }
    });

    audioEl.addEventListener("durationchange", () => {
      if (this.isResetting || audioEl !== this.audio) return;
      if (!this.currentTrackId) return;
      if (Number.isNaN(audioEl.duration) || audioEl.duration <= 0) return;

      usePlayerStore
        .getState()
        .setDuration(Math.round(audioEl.duration * 1000));
      this.syncMediaSessionPosition();
    });

    for (const type of [
      "seeked",
      "ratechange",
      "play",
      "pause",
      "loadedmetadata",
    ]) {
      audioEl.addEventListener(type, () => {
        if (this.isResetting || audioEl !== this.audio) return;
        this.syncMediaSessionPosition();
      });
    }

    audioEl.addEventListener("waiting", () => {
      if (this.isResetting || audioEl !== this.audio) return;
      log("yellow", "audio", "buffering (waiting)");
      if (this.waitingTimer) clearTimeout(this.waitingTimer);
      this.waitingTimer = setTimeout(() => {
        this.waitingTimer = null;
        // still stuck: a real stall, show it
        if (audioEl !== this.audio || audioEl.paused || audioEl.readyState >= 3)
          return;
        if (usePlayerStore.getState().status === "playing") {
          usePlayerStore.getState().setStatus("loading");
        }
      }, WAITING_GRACE_MS);
    });

    // resumed (or never really stalled): drop a pending "loading"
    for (const type of ["playing", "seeked", "canplay", "pause", "emptied"]) {
      audioEl.addEventListener(type, () => {
        if (audioEl !== this.audio || !this.waitingTimer) return;
        if (type === "seeked" && audioEl.readyState < 3) return; // seeked but still no data
        clearTimeout(this.waitingTimer);
        this.waitingTimer = null;
      });
    }

    audioEl.addEventListener("ended", () => {
      if (this.isResetting || audioEl !== this.audio) return;
      if (!this.currentTrackId) return;
      if (this.attachedTrackId !== this.currentTrackId) return;

      // Ensure the track truly finished playing (not an empty media load or teardown artefact).
      // On Android NativeAudioElement, Media3 STATE_ENDED only fires on a genuine end-of-playlist,
      // and VBR/Opus headers can differ from decoded length by >1.5s, so trust STATE_ENDED directly.
      const duration = audioEl.duration;
      const currentTime = audioEl.currentTime;
      const isGenuineEnd = isNativeAudioElement(audioEl)
        ? true
        : duration > 0 && currentTime >= Math.max(0, duration - 1.5);
      if (isGenuineEnd) {
        log("cyan", "audio", "ended — skipping to next");
        this.onEnded?.();
        const state = usePlayerStore.getState();
        state.dispatch({ type: "SKIP_NEXT", isAutoEnd: true });
      }
    });

    audioEl.addEventListener("playing", () => {
      if (this.isResetting || audioEl !== this.audio) return;
      log("green", "audio", "playing");
      if (this.recoveryHoldUntilMs === null) this.recoveryAttempts = 0;
      this.applyPlaybackRateAndPitch();

      if (!this.currentTrackId || audioEl.paused) return;
      const currentStatus = usePlayerStore.getState().status;
      if (currentStatus !== "paused" || isNativeAudioElement(audioEl)) {
        usePlayerStore.getState().setStatus("playing");
      }
    });

    audioEl.addEventListener("pause", () => {
      if (this.isResetting || audioEl !== this.audio) return;
      log("cyan", "audio", "paused");
      const st = usePlayerStore.getState().status;
      if (st === "playing") {
        usePlayerStore.getState().setStatus("paused");
      }
    });

    audioEl.addEventListener("trackchange", (ev) => {
      if (this.isResetting || audioEl !== this.audio) return;
      const trackId = (ev as CustomEvent<{ trackId?: string }>).detail?.trackId;
      if (!trackId || trackId === this.currentTrackId) return;
      this.currentTrackId = trackId;
      this.attachedTrackId = trackId;
      this.currentSessionExpiresAt = null;
      this.attachedFromLiner = false;
      this.recoveryAttempts = 0;
      this.recoveryHoldUntilMs = null;
      this.onNativeTrackChange?.(trackId, { paused: audioEl.paused });
    });

    audioEl.addEventListener("error", () => {
      if (this.isResetting || audioEl !== this.audio) return;
      if (
        !this.currentTrackId ||
        !audioEl.src ||
        audioEl.src === window.location.href
      )
        return;
      // the previous track's source is still attached while the next one loads
      if (this.attachedTrackId !== this.currentTrackId) return;

      const message = audioEl.error?.message || "Audio playback error";
      const code = audioEl.error?.code;
      console.error(
        "[AudioElementError]",
        this.currentTrackId,
        code,
        message,
        audioEl.src,
      );
      log("red", "audio", `error (code ${code}): ${message}`);

      if (this.attachedFromLiner) {
        this.attachedFromLiner = false;
        markLinerStreamFailed(`media error ${code}`);
      }

      if (this.activeBlobUrl) {
        URL.revokeObjectURL(this.activeBlobUrl);
        this.activeBlobUrl = null;
        void linerDb.deleteAudio(this.currentTrackId);
        audioCache.deleteAudio(this.currentTrackId);
      } else if (
        isNativeAudioElement(this.audio) &&
        this.audio.src.startsWith("liner-local://cache-audio/")
      ) {
        void linerDb.deleteAudio(this.currentTrackId);
        void audioCache.deleteAudio(this.currentTrackId);
      }

      const store = usePlayerStore.getState();
      const currentTrack = store.currentTrack;
      const posMs =
        Number.isFinite(audioEl.currentTime) && audioEl.currentTime > 0
          ? Math.round(audioEl.currentTime * 1000)
          : store.positionMs;

      if (
        currentTrack &&
        currentTrack.id === this.currentTrackId &&
        this.recoveryAttempts < 1
      ) {
        this.recoveryAttempts++;
        this.recoveryHoldUntilMs = posMs + RECOVERY_HOLD_MS;
        log(
          "yellow",
          "playback",
          `audio error encountered — recovering via cache/stream at ${posMs}ms`,
        );
        void this.loadAndPlay(currentTrack, posMs, true);
        return;
      }

      usePlayerStore.getState().setStatus("error", message);
      this.onError?.({ trackId: this.currentTrackId, message });
    });
  }

  public getCurrentTrackId(): string | null {
    return this.currentTrackId;
  }

  public hasLoadedSourceFor(trackId: string): boolean {
    const isExpired =
      this.currentSessionExpiresAt !== null &&
      Date.now() >= this.currentSessionExpiresAt - 15_000;
    return (
      this.currentTrackId === trackId &&
      this.attachedTrackId === trackId &&
      Boolean(this.audio.currentSrc || this.audio.src) &&
      this.audio.src !== window.location.href &&
      !this.audio.error &&
      !isExpired
    );
  }

  public applyPlaybackRateAndPitch(
    rate?: number,
    preservesPitch?: boolean,
  ): void {
    if (!this.audio) return;
    const store = usePlayerStore.getState();
    const targetRate = rate ?? store.playbackRate ?? 1;
    const targetPreserves =
      preservesPitch ??
      (store.isPitchLinked !== undefined ? !store.isPitchLinked : true);

    if (isNativeAudioElement(this.audio)) {
      const isPitchLinked = store.isPitchLinked ?? true;
      const pitchSemitones = store.pitchSemitones ?? 0;
      const pitchFactor = isPitchLinked
        ? targetRate
        : Math.abs(pitchSemitones) >= 0.05
          ? Math.pow(2, pitchSemitones / 12)
          : 1;
      const eqEnabled = store.isEqEnabled ?? false;
      const eqGains = store.eqGains ?? FLAT_EQ;
      const reverbEnabled = store.isReverbEnabled ?? false;
      const reverbLevel = store.reverbLevel ?? 0.35;
      try {
        this.audio.playbackRate = targetRate;
        this.audio.defaultPlaybackRate = targetRate;
        this.audio.preservesPitch = targetPreserves;
        this.audio.setNativePitch(pitchFactor);
        this.audio.setNativeAudioEffects({
          eqEnabled,
          eqGains,
          reverbEnabled,
          reverbLevel,
        });
      } catch {}
      return;
    }

    try {
      this.audio.playbackRate = targetRate;
      this.audio.defaultPlaybackRate = targetRate;
      this.audio.preservesPitch = targetPreserves;
    } catch {
      // Audio element not initialized or properties unsupported
    }

    try {
      const isPitchLinked = store.isPitchLinked ?? true;
      const pitchSemitones = store.pitchSemitones ?? 0;
      const isReverbEnabled = store.isReverbEnabled ?? false;
      const reverbLevel = store.reverbLevel ?? 0.35;
      const isEqEnabled = store.isEqEnabled ?? false;
      const eqGains = store.eqGains ?? FLAT_EQ;
      const needsEffects =
        isReverbEnabled ||
        isEqActive(isEqEnabled, eqGains) ||
        (!isPitchLinked && Math.abs(pitchSemitones) >= 0.05);
      if (!needsEffects && !pitchShifter.isAttached()) return;
      pitchShifter.attach(this.audio);
      pitchShifter.update({
        pitchSemitones,
        isPitchLinked,
        isReverbEnabled,
        reverbLevel,
        isEqEnabled,
        eqGains,
      });
    } catch (err) {
      console.error("[PlayerRuntime] applyPlaybackRateAndPitch error:", err);
    }
  }

  private cancelFade(): void {
    if (this.fadeTimer !== null) {
      clearTimeout(this.fadeTimer);
      this.fadeTimer = null;
    }
  }

  private fadeVolume(
    targetVolume: number,
    durationMs: number = 180,
    onComplete?: () => void,
  ): void {
    this.cancelFade();
    if (isNativeAudioElement(this.audio)) {
      this.audio.volume = Math.max(0, Math.min(1, targetVolume));
      onComplete?.();
      return;
    }
    const startVolume = this.audio.volume;
    const diff = targetVolume - startVolume;
    if (Math.abs(diff) < 0.001 || durationMs <= 0) {
      this.audio.volume = Math.max(0, Math.min(1, targetVolume));
      onComplete?.();
      return;
    }

    const startTime = performance.now();

    const tick = () => {
      const now = performance.now();
      const elapsed = now - startTime;
      const progress = Math.min(elapsed / durationMs, 1);
      const eased = 0.5 - 0.5 * Math.cos(progress * Math.PI);
      const current = startVolume + diff * eased;
      this.audio.volume = Math.max(0, Math.min(1, current));

      if (progress < 1) {
        // audio fade ticks independently of display vsync in background
        this.fadeTimer = setTimeout(tick, 16);
      } else {
        this.fadeTimer = null;
        this.audio.volume = Math.max(0, Math.min(1, targetVolume));
        onComplete?.();
      }
    };

    this.fadeTimer = setTimeout(tick, 16);
  }

  private releaseStream() {
    this.releaseActiveStream?.();
    this.releaseActiveStream = null;
  }

  private watchFullSource(trackId: string, stream: PlaybackStream) {
    const { completed, needsFullSource } = stream;
    if (!completed || !needsFullSource) return;
    void completed
      .then((blob) => {
        if (this.currentTrackId !== trackId || this.audio.src !== stream.url)
          return;
        if (needsFullSource()) this.swapToFullSource(blob);
      })
      .catch(() => undefined);
  }

  private swapToFullSource(blob: Blob) {
    if (isNativeAudioElement(this.audio)) return;
    const position = this.audio.currentTime;
    const wasPlaying = !this.audio.paused;
    const url = URL.createObjectURL(blob);
    this.isResetting = true;
    this.releaseStream();
    if (this.activeBlobUrl) URL.revokeObjectURL(this.activeBlobUrl);
    this.activeBlobUrl = url;
    this.audio.src = url;
    this.attachedFromLiner = false;
    this.applyPlaybackRateAndPitch();
    const settle = () => {
      this.isResetting = false;
    };
    this.audio.addEventListener(
      "loadedmetadata",
      () => {
        this.audio.currentTime = position;
        if (wasPlaying) void this.audio.play().then(settle, settle);
        else settle();
      },
      { once: true },
    );
    log("cyan", "playback", "switched to the fully downloaded source");
  }

  private safeResetAudioElement() {
    this.isResetting = true;
    this.currentSessionExpiresAt = null;
    try {
      this.cancelFade();
      this.audio.pause();
      this.releaseStream();
      if (this.activeBlobUrl) {
        URL.revokeObjectURL(this.activeBlobUrl);
        this.activeBlobUrl = null;
      }
      this.audio.removeAttribute("src");
      this.audio.load();
      this.attachedTrackId = null;
    } catch {
    } finally {
      this.isResetting = false;
    }
  }

  // between tracks: silence the old source but keep it attached until the next one
  // is ready. Emptying the element here made Chromium drop the system media session
  // during every skip, so Windows controls / FluentFlyout lost Liner after a track change.
  private pauseForTransition() {
    this.isResetting = true;
    this.currentSessionExpiresAt = null;
    try {
      this.cancelFade();
      this.audio.pause();
    } catch {
    } finally {
      this.isResetting = false;
    }
  }

  private attachSource(url: string, isBlob: boolean, trackId: string) {
    const previousBlob = this.activeBlobUrl;
    this.audio.src = url;
    this.activeBlobUrl = isBlob ? url : null;
    this.attachedTrackId = trackId;
    this.attachedFromLiner = false;
    if (previousBlob && previousBlob !== url) URL.revokeObjectURL(previousBlob);
  }

  public cancelPendingLoad(): void {
    this.loadEpoch += 1;
    this.loadAbortController?.abort();
    this.loadAbortController = null;
    this.backgroundCacheAbortController?.abort();
    this.backgroundCacheAbortController = null;
    this.currentTrackId = null;
    this.currentSessionExpiresAt = null;
    this.recoveryAttempts = 0;
    this.recoveryHoldUntilMs = null;
    this.safeResetAudioElement();
    usePlayerStore.getState().setStatus("paused");
    log("cyan", "playback", "pending load cancelled");
  }

  public async preloadTrack(track: Track): Promise<void> {
    if (this.currentTrackId === track.id) return;
    if (isLocalTrackId(track.id) || isSavedTrack(track.id)) {
      return;
    }
    if (this.preloadingTrackId === track.id) return;

    if (isNativeAudioElement(this.audio)) {
      const androidCached = await LinerStorage.hasAudioCache({
        trackId: track.id,
      }).catch(() => ({ exists: false, byteSize: 0, key: "" }));
      if (androidCached.exists && androidCached.byteSize > 0) {
        return;
      }
    } else {
      const cached = await linerDb.getAudio(track.id);
      if (cached) return;
    }

    this.preloadAbortController?.abort();
    const controller = new AbortController();
    this.preloadAbortController = controller;
    this.preloadingTrackId = track.id;

    const generation = audioCache.currentGeneration();
    const promise = (async () => {
      try {
        const stream = await resolvePlaybackStream(track, controller.signal);
        if (controller.signal.aborted) return;

        const blob = await this.downloadAudioBlob(stream, controller.signal);
        if (!blob || controller.signal.aborted) return;
        if (generation !== audioCache.currentGeneration()) return;
        // metadata first: saving the audio tells the cached songs list to reload
        await linerDb.putTrack(track);
        if (
          !(await audioCache.saveAudioBlob(
            track.id,
            blob,
            blob.type,
            generation,
          ))
        )
          return;
        // Upgrade this track in ExoPlayer's staged queue to its local cache file
        // WITHOUT wiping tracks 3..10 (never call single-track setNextTrack here).
        if (isNativeAudioElement(this.audio)) {
          void this.flushStageQueueTracks();
        }
        log(
          "green",
          "preload",
          `preloaded audio: "${track.title}" (${Math.round(blob.size / 1024)} KB)`,
        );
      } catch {
      } finally {
        if (this.preloadingTrackId === track.id) {
          this.preloadingTrackId = null;
          this.preloadingPromise = null;
          this.preloadAbortController = null;
        }
      }
    })();

    this.preloadingPromise = promise;
    await promise;
  }

  private pendingStartPositionMs = 0;

  public stop(): void {
    this.cancelPendingLoad();
    this.updateMediaSessionMetadata(null);
    if (typeof navigator !== "undefined" && "mediaSession" in navigator) {
      try {
        navigator.mediaSession.playbackState = "none";
      } catch {}
    }
  }

  public setPendingSeek(positionMs: number): void {
    this.pendingStartPositionMs = positionMs;
    usePlayerStore.getState().setPosition(positionMs);
    if (this.audio.src && this.audio.src !== window.location.href) {
      try {
        if (this.audio.readyState >= 1) {
          this.audio.currentTime = positionMs / 1000;
        } else {
          this.audio.addEventListener(
            "loadedmetadata",
            () => {
              try {
                this.audio.currentTime = positionMs / 1000;
              } catch {}
            },
            { once: true },
          );
        }
      } catch {}
    }
  }

  public async loadAndPlay(
    track: Track,
    startPositionMs: number = 0,
    bypassCache: boolean = false,
  ) {
    this.cancelFade();
    this.pendingStartPositionMs = startPositionMs;
    const epoch = ++this.loadEpoch;

    if (this.currentTrackId !== track.id) {
      this.recoveryAttempts = 0;
      this.recoveryHoldUntilMs = null;
    }

    if (this.preloadingTrackId === track.id && this.preloadingPromise) {
      await this.preloadingPromise;
    } else if (this.preloadingTrackId && this.preloadingTrackId !== track.id) {
      this.preloadAbortController?.abort();
      this.preloadAbortController = null;
      this.preloadingTrackId = null;
      this.preloadingPromise = null;
    }

    this.loadAbortController?.abort();
    const controller = new AbortController();
    this.loadAbortController = controller;

    this.backgroundCacheAbortController?.abort();
    const bgCacheController = new AbortController();
    this.backgroundCacheAbortController = bgCacheController;

    const store = usePlayerStore.getState();
    store.applyTrackAudioSettings(track.id, this.currentTrackId !== track.id);
    this.currentTrackId = track.id;
    this.loadStartTime = performance.now();
    this.updateMediaSessionMetadata(track);

    store.setStatus("loading", null);
    store.setPosition(startPositionMs > 0 ? startPositionMs : 0);

    this.pauseForTransition();

    try {
      const cachedAudio =
        bypassCache || isSavedTrack(track.id)
          ? null
          : await linerDb.getAudio(track.id);
      if (epoch !== this.loadEpoch || controller.signal.aborted) {
        return;
      }

      const androidCached =
        isNativeAudioElement(this.audio) &&
        !bypassCache &&
        !isSavedTrack(track.id)
          ? await LinerStorage.hasAudioCache({ trackId: track.id }).catch(
              () => ({
                exists: false,
                byteSize: 0,
                key: "",
              }),
            )
          : null;

      const isValidCachedBlob = isNativeAudioElement(this.audio)
        ? Boolean(androidCached?.exists && androidCached.byteSize > 0)
        : Boolean(cachedAudio?.blob) &&
          cachedAudio!.blob.size > 0 &&
          (!cachedAudio!.blob.type ||
            cachedAudio!.blob.type.startsWith("audio/"));

      if (cachedAudio && !isValidCachedBlob) {
        void linerDb.deleteAudio(track.id);
        audioCache.deleteAudio(track.id);
      }

      if ((cachedAudio || androidCached?.exists) && isValidCachedBlob) {
        const origin = getStreamOrigin(track.id);
        const cacheBytes = isNativeAudioElement(this.audio)
          ? (androidCached?.byteSize ?? cachedAudio?.byteSize ?? 0)
          : (cachedAudio!.byteSize ?? cachedAudio!.blob.size);
        this.ttfbMs = Math.round(performance.now() - this.loadStartTime);
        this.streamMeta = {
          trackId: track.id,
          videoId: origin?.resolvedVideoId ?? toVideoId(track.id),
          source: origin?.source ?? "cache",
          clientName: origin?.clientName ?? null,
          tvAuth: origin?.tvAuth ?? false,
          standIn: origin?.standIn ?? false,
          fromCache: true,
          cacheBytes,
          mimeType: origin?.mimeType ?? (cachedAudio?.blob?.type || null),
          codec: origin?.codec ?? null,
          bitrate: origin?.bitrate ?? null,
          itag: origin?.itag ?? null,
          contentLength: cacheBytes,
          requestedAtMs: origin?.requestedAtMs ?? Date.now(),
        };
        this.currentSessionExpiresAt = null;
        void linerDb.putTrack(track);
        const sourceUrl = isNativeAudioElement(this.audio)
          ? `liner-local://cache-audio/${androidCached!.key}`
          : URL.createObjectURL(cachedAudio!.blob);
        this.attachSource(
          sourceUrl,
          !isNativeAudioElement(this.audio),
          track.id,
        );
        this.audio.volume = isNativeAudioElement(this.audio)
          ? usePlayerStore.getState().volume
          : 0;
        this.audio.load();
        this.applyPlaybackRateAndPitch();
        void this.flushStageQueueTracks();

        const targetPosition =
          this.pendingStartPositionMs > 0
            ? this.pendingStartPositionMs
            : startPositionMs;
        this.seekWhenReady(epoch, targetPosition);
        log(
          "cyan",
          "playback",
          `audio cache hit for "${track.title}" (${Math.round(cacheBytes / 1024)} KB)`,
        );

        if (this.audio.readyState < 3) {
          await new Promise<void>((resolve) => {
            const timeout = setTimeout(resolve, 3000);
            const onCanPlay = () => {
              clearTimeout(timeout);
              this.audio.removeEventListener("canplay", onCanPlay);
              this.audio.removeEventListener("error", onCanPlay);
              resolve();
            };
            this.audio.addEventListener("canplay", onCanPlay, { once: true });
            this.audio.addEventListener("error", onCanPlay, { once: true });
          });
        }

        if (epoch !== this.loadEpoch || controller.signal.aborted) return;

        const playPromise = this.audio.play();
        this.activePlayPromise = playPromise;
        await playPromise;

        const audioStartLatencyMs = Math.round(
          performance.now() - this.loadStartTime,
        );

        if (epoch === this.loadEpoch) {
          usePlayerStore.getState().setStatus("playing");
          this.fadeVolume(usePlayerStore.getState().volume, 180);
        }
        logNowPlaying(track, true, audioStartLatencyMs);
        return;
      }

      const streamRequestedAtMs = Date.now();
      const stream = await resolvePlaybackStream(track, controller.signal, {
        progressive: !isNativeAudioElement(this.audio),
      });
      this.ttfbMs = Math.round(performance.now() - this.loadStartTime);

      if (epoch !== this.loadEpoch || controller.signal.aborted) {
        stream.release?.();
        log(
          "yellow",
          "playback",
          `superseded before stream ready (${track.title})`,
        );
        return;
      }

      const streamCodec = stream.codec;
      const streamBitrate = stream.bitrate;
      this.streamMeta = {
        trackId: track.id,
        videoId: stream.resolvedVideoId ?? toVideoId(track.id),
        source: stream.source ?? "youtube",
        clientName: stream.clientName ?? null,
        tvAuth: Boolean(stream.tvAuth),
        standIn: Boolean(stream.standIn),
        fromCache: false,
        cacheBytes: null,
        mimeType: stream.mimeType || null,
        codec: stream.codec || null,
        bitrate: stream.bitrate || null,
        itag: stream.itag ?? null,
        contentLength: stream.contentLength ?? stream.blob?.size ?? null,
        requestedAtMs: streamRequestedAtMs,
      };
      this.currentSessionExpiresAt = stream.expiresAtMs;
      log("cyan", "playback", `resolved stream for ${track.title}`);
      this.releaseStream();
      let url: string;
      let isBlob = false;
      if (stream.blob && isNativeAudioElement(this.audio)) {
        const bytes = new Uint8Array(await stream.blob.arrayBuffer());
        const saved = await saveAudioCacheBytesToAndroid(
          track.id,
          bytes,
          stream.mimeType || stream.blob.type || "audio/webm",
        );
        if (!saved.ok) {
          throw new Error("Could not persist buffered audio on Android");
        }
        url = `liner-local://cache-audio/${saved.key}`;
      } else if (stream.blob) {
        url = URL.createObjectURL(stream.blob);
        isBlob = true;
      } else {
        url = stream.url;
      }
      this.attachSource(url, isBlob, track.id);
      this.attachedFromLiner = Boolean(stream.fromLiner);
      this.releaseActiveStream = stream.release ?? null;
      this.watchFullSource(track.id, stream);
      this.audio.volume = isNativeAudioElement(this.audio)
        ? usePlayerStore.getState().volume
        : 0;
      this.audio.load();
      this.applyPlaybackRateAndPitch();
      void this.flushStageQueueTracks();

      const targetPosition =
        this.pendingStartPositionMs > 0
          ? this.pendingStartPositionMs
          : startPositionMs;
      this.seekWhenReady(epoch, targetPosition);
      log(
        "green",
        "playback",
        `stream attached: ${streamCodec} ${streamBitrate} bps (${track.title})`,
      );

      if (this.audio.readyState < 3) {
        await new Promise<void>((resolve) => {
          const timeout = setTimeout(resolve, 3000);
          const onCanPlay = () => {
            clearTimeout(timeout);
            this.audio.removeEventListener("canplay", onCanPlay);
            this.audio.removeEventListener("error", onCanPlay);
            resolve();
          };
          this.audio.addEventListener("canplay", onCanPlay, { once: true });
          this.audio.addEventListener("error", onCanPlay, { once: true });
        });
      }

      if (epoch !== this.loadEpoch || controller.signal.aborted) return;

      const playPromise = this.audio.play();
      this.activePlayPromise = playPromise;
      await playPromise;

      const audioStartLatencyMs = Math.round(
        performance.now() - this.loadStartTime,
      );

      if (epoch === this.loadEpoch) {
        usePlayerStore.getState().setStatus("playing");
        this.fadeVolume(usePlayerStore.getState().volume, 180);
        this.cacheAudioInBackground(track, stream, bgCacheController.signal);
      }
      logNowPlaying(track, false, audioStartLatencyMs);
    } catch (error) {
      if (epoch !== this.loadEpoch || controller.signal.aborted) {
        return;
      }

      if (error instanceof DOMException && error.name === "AbortError") {
        return;
      }

      if (error instanceof DOMException && error.name === "NotAllowedError") {
        log(
          "yellow",
          "playback",
          "autoplay blocked — waiting for user gesture",
        );
        usePlayerStore.getState().setStatus("paused");
        return;
      }

      if (
        isBotCheckError(error) &&
        !isYoutubeSignedIn() &&
        !isYoutubeSignInDeclined() &&
        prefersSignInPrompt()
      ) {
        log("yellow", "playback", "youtube sign-in required, pausing");
        usePlayerStore.getState().setStatus("paused");
        requestYoutubeSignIn();
        return;
      }

      const message =
        error instanceof ApiError
          ? error.message
          : error instanceof Error
            ? error.message
            : "Playback failed to start.";
      console.error("[LoadAndPlayError]", track.id, error);
      log("red", "playback", `failed: ${message}`);
      usePlayerStore.getState().setStatus("error", message);

      this.onError?.({ trackId: track.id, message });
    } finally {
      if (epoch === this.loadEpoch) {
        this.activePlayPromise = null;
      }
    }
  }

  private seekWhenReady(epoch: number, positionMs: number) {
    if (positionMs <= 0) return;
    const apply = () => {
      if (epoch !== this.loadEpoch) return;
      try {
        this.audio.currentTime = positionMs / 1000;
      } catch {
        // Media not seekable yet — ignore
      }
    };
    if (this.audio.readyState >= 1) {
      apply();
    } else {
      this.audio.addEventListener("loadedmetadata", apply, { once: true });
    }
  }

  public pause() {
    const epoch = ++this.loadEpoch;
    this.loadAbortController?.abort();
    this.loadAbortController = null;
    usePlayerStore.getState().setStatus("paused");
    log("cyan", "audio", "pause requested (fading out)");

    // On Android native ExoPlayer, never drop volume to 0 on pause — otherwise resuming
    // directly from lockscreen/Bluetooth media controls plays silently at volume 0.
    if (isNativeAudioElement(this.audio)) {
      this.cancelFade();
      this.audio.pause();
      return;
    }

    this.fadeVolume(0, 180, () => {
      if (epoch !== this.loadEpoch) return;
      this.audio.pause();
    });
  }

  public resume() {
    const epoch = ++this.loadEpoch;
    this.loadAbortController?.abort();
    this.loadAbortController = null;

    const targetVolume = usePlayerStore.getState().volume;
    usePlayerStore.getState().setStatus("playing");
    if (!isNativeAudioElement(this.audio)) {
      pitchShifter.resumeContext();
    }
    this.applyPlaybackRateAndPitch();
    log("cyan", "audio", "resume requested (fading in)");

    const currentTrack = usePlayerStore.getState().currentTrack;
    const isExpired =
      this.currentSessionExpiresAt !== null &&
      Date.now() >= this.currentSessionExpiresAt - 15_000;
    const hasMediaError = Boolean(this.audio.error);
    const hasValidSource =
      Boolean(this.audio.src) &&
      this.audio.src !== window.location.href &&
      !isExpired &&
      !hasMediaError;

    if (!hasValidSource && currentTrack) {
      void this.loadAndPlay(currentTrack, usePlayerStore.getState().positionMs);
      return;
    }

    if (this.audio.paused || isNativeAudioElement(this.audio)) {
      if (isNativeAudioElement(this.audio)) {
        this.audio.volume = targetVolume;
      } else {
        this.audio.volume = 0;
      }
      const playPromise = this.audio.play();
      this.activePlayPromise = playPromise;
      playPromise
        .then(() => {
          if (epoch !== this.loadEpoch) return;
          this.fadeVolume(targetVolume, 180);
        })
        .catch((error) => {
          if (epoch !== this.loadEpoch) return;
          if (error.name === "NotAllowedError") {
            log("yellow", "audio", "play blocked — waiting for user gesture");
            usePlayerStore.getState().setStatus("paused");
          } else if (error.name !== "AbortError") {
            log("red", "audio", `play failed: ${String(error)}`);
            if (currentTrack && this.recoveryAttempts < 1) {
              this.recoveryAttempts++;
              log(
                "yellow",
                "playback",
                "resume failed — attempting cache/stream recovery",
              );
              void this.loadAndPlay(
                currentTrack,
                usePlayerStore.getState().positionMs,
                true,
              );
              return;
            }
            usePlayerStore.getState().setStatus("paused");
          }
        })
        .finally(() => {
          if (epoch === this.loadEpoch) this.activePlayPromise = null;
        });
    } else {
      this.fadeVolume(targetVolume, 180);
    }
  }

  public seek(positionMs: number) {
    if (!this.audio.src || this.audio.src === window.location.href) return;
    try {
      if (this.audio.readyState >= 1) {
        this.audio.currentTime = positionMs / 1000;
      } else {
        this.audio.addEventListener(
          "loadedmetadata",
          () => {
            try {
              this.audio.currentTime = positionMs / 1000;
            } catch {}
          },
          { once: true },
        );
      }
    } catch {
      // Ignore seek error if media not yet ready
    }
  }

  private async downloadAudioBlob(
    stream: PlaybackStream,
    signal: AbortSignal,
  ): Promise<Blob | null> {
    if (stream.blob) return stream.blob;
    if (stream.completed) return stream.completed;
    const startedAt = performance.now();
    let bytes: Uint8Array<ArrayBuffer> | null;
    try {
      bytes = await downloadAudioBytes(stream.url, {
        contentLength: stream.contentLength,
        signal,
      });
    } catch (error) {
      if (stream.fromLiner && !signal.aborted)
        markLinerStreamFailed(`download: ${String(error)}`);
      throw error;
    }
    if (!bytes || signal.aborted) return null;
    const mimeType = stream.mimeType || "audio/webm";
    if (!mimeType.startsWith("audio/") && !mimeType.startsWith("video/"))
      return null;
    if (!isStandaloneAudioFile(bytes.subarray(0, 16))) {
      log(
        "yellow",
        "download",
        `not caching: stream is not a standalone audio file`,
      );
      return null;
    }
    log(
      "cyan",
      "download",
      `${Math.round(bytes.byteLength / 1024)} KB in ${Math.round(performance.now() - startedAt)}ms (${stream.contentLength ? "chunked" : "single request"})`,
    );
    return new Blob([bytes], { type: mimeType });
  }

  public getNerdStats(): PlayerNerdStats {
    const store = usePlayerStore.getState();
    const track = store.currentTrack;
    const meta =
      this.streamMeta && (!track || this.streamMeta.trackId === track.id)
        ? this.streamMeta
        : null;
    const currentTimeSec = Number.isFinite(this.audio.currentTime)
      ? this.audio.currentTime
      : 0;
    const durationSec = Number.isFinite(this.audio.duration)
      ? this.audio.duration
      : (store.durationMs || 0) / 1000;

    let bufferedStartSec = 0;
    let bufferedEndSec = 0;
    let bufferAheadSec = 0;
    try {
      const ranges = this.audio.buffered;
      if (ranges && ranges.length > 0) {
        bufferedStartSec = ranges.start(0);
        bufferedEndSec = ranges.end(ranges.length - 1);
        for (let i = 0; i < ranges.length; i += 1) {
          const start = ranges.start(i);
          const end = ranges.end(i);
          if (currentTimeSec >= start - 0.25 && currentTimeSec <= end + 0.25) {
            bufferAheadSec = Math.max(0, end - currentTimeSec);
            break;
          }
        }
      }
    } catch {
      // ignore invalid buffered ranges
    }

    const ctx = pitchShifter.getContext();

    return {
      trackId: track?.id ?? this.currentTrackId,
      videoId: meta?.videoId ?? (track?.id ? toVideoId(track.id) : null),
      source: meta?.source ?? null,
      clientName: meta?.clientName ?? null,
      tvAuth: meta?.tvAuth ?? false,
      youtubeSignedIn: isYoutubeSignedIn(),
      standIn: meta?.standIn ?? false,
      fromCache: meta?.fromCache ?? false,
      cacheBytes: meta?.cacheBytes ?? null,
      mimeType: meta?.mimeType ?? null,
      codec: meta?.codec ?? null,
      bitrate: meta?.bitrate ?? null,
      itag: meta?.itag ?? null,
      contentLength: meta?.contentLength ?? null,
      requestedAtMs: meta?.requestedAtMs ?? null,
      ttfbMs: this.ttfbMs,
      expiresAtMs: this.currentSessionExpiresAt,
      recoveryAttempts: this.recoveryAttempts,
      currentTimeSec,
      durationSec,
      readyState: this.audio.readyState,
      networkState: this.audio.networkState,
      bufferedStartSec,
      bufferedEndSec,
      bufferAheadSec,
      volume: store.volume,
      playbackRate: store.playbackRate,
      pitchSemitones: store.pitchSemitones,
      isPitchLinked: store.isPitchLinked,
      isEqEnabled: store.isEqEnabled,
      isReverbEnabled: store.isReverbEnabled,
      audioOutputDeviceId: store.audioOutputDeviceId,
      audioContextState: ctx ? ctx.state : "bypass",
      audioContextSampleRate: ctx ? ctx.sampleRate : null,
      isBlobUrl: Boolean(this.activeBlobUrl),
    };
  }

  private cacheAudioInBackground(
    track: Track,
    stream: PlaybackStream,
    signal: AbortSignal,
  ) {
    if (isLocalTrackId(track.id) || isSavedTrack(track.id)) return;
    if (track.durationMs && track.durationMs > 20 * 60 * 1000) return;
    const generation = audioCache.currentGeneration();
    void (async () => {
      try {
        const blob = await this.downloadAudioBlob(stream, signal);
        if (!blob || signal.aborted) return;
        if (generation !== audioCache.currentGeneration()) return;
        // metadata first: saving the audio tells the cached songs list to reload
        await linerDb.putTrack(track);
        if (
          !(await audioCache.saveAudioBlob(
            track.id,
            blob,
            blob.type,
            generation,
          ))
        )
          return;
        log(
          "green",
          "playback",
          `background cached: ${track.title} (${Math.round(blob.size / 1024)} KB)`,
        );
      } catch {}
    })();
  }
}

export const playerRuntime =
  typeof window !== "undefined" ? new PlayerRuntime() : null;
