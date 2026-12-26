import {
  LinerPlayer,
  type LinerMediaActionEvent,
  type LinerPlaybackSnapshot,
  type LinerPlayerEvent,
} from "@/shared/platform/androidPlugins";
import { usePlayerStore } from "../store/playerStore";

interface NativeMeta {
  trackId: string;
  title: string;
  artist: string;
  album: string;
  coverUrl: string;
}

function makeTimeRanges(endSec: number): TimeRanges {
  const len = endSec > 0 ? 1 : 0;
  return {
    length: len,
    start: (i: number) => {
      if (i !== 0 || len === 0) throw new DOMException("Index out of bounds");
      return 0;
    },
    end: (i: number) => {
      if (i !== 0 || len === 0) throw new DOMException("Index out of bounds");
      return endSec;
    },
  };
}

export class NativeAudioElement extends EventTarget {
  public id = "liner-audio-native";
  public crossOrigin: string | null = "anonymous";
  public preload = "auto";

  private _src = "";
  private _currentTime = 0;
  private _duration = Number.NaN;
  private _paused = true;
  private _volume = 1;
  private _playbackRate = 1;
  private _defaultPlaybackRate = 1;
  private _preservesPitch = true;
  private _pitch = 1;
  private _readyState = 0;
  private _networkState = 0;
  private _bufferedEnd = 0;
  private _error: MediaError | null = null;
  private _loadedForSrc = "";
  private _seekGuardUntil = 0;
  private _playGuardUntil = 0;
  private _intent: "play" | "pause" | null = null;
  private _meta: NativeMeta = {
    trackId: "",
    title: "",
    artist: "",
    album: "Liner",
    coverUrl: "",
  };
  private listenersAttached = false;

  constructor() {
    super();
    this.attachNativeListeners();
  }

  private attachNativeListeners(): void {
    if (this.listenersAttached) return;
    this.listenersAttached = true;

    void LinerPlayer.addListener("playerEvent", (ev: LinerPlayerEvent) => {
      if (ev.type === "trackchange") {
        if (ev.trackId) {
          this._meta = {
            ...this._meta,
            trackId: ev.trackId,
            ...(ev.title ? { title: ev.title } : {}),
            ...(ev.artist ? { artist: ev.artist } : {}),
            ...(ev.album ? { album: ev.album } : {}),
            ...(ev.coverUrl ? { coverUrl: ev.coverUrl } : {}),
          };
          const nextUrl = ev.url || this._src || `liner-native://${ev.trackId}`;
          this._src = nextUrl;
          this._loadedForSrc = nextUrl;
          this._error = null;
          this._intent = null;
          this._playGuardUntil = 0;
          this._seekGuardUntil = 0;
          this._currentTime = Math.max(0, ev.currentTimeSec ?? 0);
          if (
            typeof ev.durationSec === "number" &&
            Number.isFinite(ev.durationSec) &&
            ev.durationSec > 0
          ) {
            this._duration = ev.durationSec;
          } else {
            this._duration = Number.NaN;
          }
          if (typeof ev.paused === "boolean") {
            this._paused = ev.paused;
          }
          if (typeof ev.readyState === "number") {
            this._readyState = ev.readyState;
          }
          this.dispatchEvent(
            new CustomEvent("trackchange", { detail: { trackId: ev.trackId } }),
          );
          if (Number.isFinite(this._duration) && this._duration > 0) {
            this.dispatchEvent(new Event("durationchange"));
          }
        }
        return;
      }
      const now = Date.now();
      const guardingPlay =
        this._intent === "play" && now < this._playGuardUntil;
      const guardingPause =
        this._intent === "pause" && now < this._playGuardUntil;
      if (
        (ev.type === "pause" && guardingPlay) ||
        ((ev.type === "play" || ev.type === "playing") && guardingPause)
      ) {
        return;
      }
      if (ev.type === "seeked") {
        this._seekGuardUntil = 0;
      }
      if (
        typeof ev.currentTimeSec === "number" &&
        Number.isFinite(ev.currentTimeSec)
      ) {
        if (ev.type !== "timeupdate" || now >= this._seekGuardUntil) {
          this._currentTime = Math.max(0, ev.currentTimeSec);
        }
      }
      let durationUpdated = false;
      if (
        typeof ev.durationSec === "number" &&
        Number.isFinite(ev.durationSec) &&
        ev.durationSec > 0
      ) {
        if (this._duration !== ev.durationSec) {
          this._duration = ev.durationSec;
          durationUpdated = true;
        }
      }
      if (
        typeof ev.bufferedEndSec === "number" &&
        Number.isFinite(ev.bufferedEndSec)
      ) {
        this._bufferedEnd = Math.max(0, ev.bufferedEndSec);
      }
      if (typeof ev.paused === "boolean") {
        if (ev.type !== "timeupdate" || now >= this._playGuardUntil) {
          this._paused = ev.paused;
        }
      }
      if (ev.type === "play" || ev.type === "playing") {
        this._playGuardUntil = 0;
        this._intent = null;
        this._paused = false;
      } else if (
        ev.type === "pause" ||
        ev.type === "ended" ||
        ev.type === "error"
      ) {
        this._playGuardUntil = 0;
        this._intent = null;
        this._paused = true;
      }
      if (typeof ev.readyState === "number") {
        this._readyState = ev.readyState;
      }
      if (typeof ev.networkState === "number") {
        this._networkState = ev.networkState;
      }
      if (ev.type === "error") {
        this._error = {
          code: ev.errorCode ?? 2,
          message: ev.errorMessage ?? "ExoPlayer playback error",
          MEDIA_ERR_ABORTED: 1,
          MEDIA_ERR_NETWORK: 2,
          MEDIA_ERR_DECODE: 3,
          MEDIA_ERR_SRC_NOT_SUPPORTED: 4,
        };
      } else if (
        ev.type === "loadedmetadata" ||
        ev.type === "canplay" ||
        ev.type === "playing"
      ) {
        this._error = null;
      }
      this.dispatchEvent(new Event(ev.type));
      if (durationUpdated && ev.type !== "durationchange") {
        this.dispatchEvent(new Event("durationchange"));
      }
    }).catch(() => undefined);

    void LinerPlayer.addListener("mediaAction", (ev: LinerMediaActionEvent) => {
      const store = usePlayerStore.getState();
      if (ev.action === "play") {
        store.dispatch({ type: "RESUME_REQUESTED" });
      } else if (ev.action === "pause" || ev.action === "stop") {
        store.dispatch({ type: "PAUSE_REQUESTED" });
      } else if (ev.action === "next") {
        store.dispatch({ type: "SKIP_NEXT" });
      } else if (ev.action === "prev") {
        store.dispatch({ type: "SKIP_PREVIOUS" });
      } else if (
        ev.action === "seekto" &&
        typeof ev.seekTimeSec === "number" &&
        Number.isFinite(ev.seekTimeSec)
      ) {
        store.dispatch({
          type: "SEEK_COMMITTED",
          positionMs: Math.max(0, Math.round(ev.seekTimeSec * 1000)),
        });
      }
    }).catch(() => undefined);
  }

  public setNativeMetadata(meta: Partial<NativeMeta>): void {
    this._meta = {
      ...this._meta,
      ...meta,
    };
    if (this._meta.title) {
      void LinerPlayer.updateMetadata({
        title: this._meta.title,
        artist: this._meta.artist,
        album: this._meta.album || "Liner",
        coverUrl: this._meta.coverUrl || undefined,
      }).catch(() => undefined);
    }
  }

  public setNativePitch(pitch: number): void {
    const clamped = Math.max(0.25, Math.min(4, pitch));
    this._pitch = clamped;
    void LinerPlayer.setPlaybackParameters({
      speed: this._playbackRate,
      pitch: clamped,
    }).catch(() => undefined);
  }

  public setNativeAudioEffects(options: {
    eqEnabled: boolean;
    eqGains: number[];
    reverbEnabled: boolean;
    reverbLevel: number;
  }): void {
    void LinerPlayer.setAudioEffects(options).catch(() => undefined);
  }

  public setNativeRepeatMode(mode: "off" | "one"): void {
    void LinerPlayer.setRepeatMode({ mode }).catch(() => undefined);
  }

  public reattachFromNativeState(snap: LinerPlaybackSnapshot): boolean {
    if (!snap.hasMediaItem || (!snap.url && !snap.trackId)) return false;
    const resolvedUrl = snap.url || `liner-native://${snap.trackId}`;
    this._src = resolvedUrl;
    this._loadedForSrc = resolvedUrl;
    this._error = null;
    this._currentTime = Math.max(0, snap.currentTimeSec ?? 0);
    if (
      typeof snap.durationSec === "number" &&
      Number.isFinite(snap.durationSec) &&
      snap.durationSec > 0
    ) {
      this._duration = snap.durationSec;
    } else {
      this._duration = Number.NaN;
    }
    this._bufferedEnd = Math.max(0, snap.bufferedEndSec ?? 0);
    this._paused = snap.paused;
    this._readyState = snap.readyState ?? 4;
    this._intent = null;
    this._playGuardUntil = 0;
    this._seekGuardUntil = 0;
    this._meta = {
      trackId: snap.trackId || "",
      title: snap.title || "",
      artist: snap.artist || "",
      album: snap.album || "Liner",
      coverUrl: snap.coverUrl || "",
    };
    return true;
  }

  get src(): string {
    return this._src;
  }

  set src(value: string) {
    this._src = value || "";
    this._error = null;
    this._duration = Number.NaN;
    this._currentTime = 0;
    this._bufferedEnd = 0;
    this._readyState = 0;
    this._loadedForSrc = "";
    this._seekGuardUntil = 0;
    this._playGuardUntil = 0;
    this._intent = null;
  }

  get currentSrc(): string {
    return this._src;
  }

  get currentTime(): number {
    return this._currentTime;
  }

  set currentTime(value: number) {
    if (!Number.isFinite(value) || value < 0) return;
    this._currentTime = value;
    this._seekGuardUntil = Date.now() + 900;
    void LinerPlayer.seekTo({ positionMs: Math.round(value * 1000) }).catch(
      () => undefined,
    );
  }

  get duration(): number {
    return this._duration;
  }

  get paused(): boolean {
    return this._paused;
  }

  get volume(): number {
    return this._volume;
  }

  set volume(value: number) {
    const clamped = Math.max(0, Math.min(1, value));
    this._volume = clamped;
    void LinerPlayer.setVolume({ volume: clamped }).catch(() => undefined);
  }

  get playbackRate(): number {
    return this._playbackRate;
  }

  set playbackRate(value: number) {
    const clamped = Math.max(0.25, Math.min(4, value));
    this._playbackRate = clamped;
    const pitch = this._preservesPitch ? this._pitch : clamped;
    void LinerPlayer.setPlaybackParameters({
      speed: clamped,
      pitch,
    }).catch(() => undefined);
  }

  get defaultPlaybackRate(): number {
    return this._defaultPlaybackRate;
  }

  set defaultPlaybackRate(value: number) {
    this._defaultPlaybackRate = value;
  }

  get preservesPitch(): boolean {
    return this._preservesPitch;
  }

  set preservesPitch(value: boolean) {
    this._preservesPitch = value;
    const pitch = value ? this._pitch : this._playbackRate;
    void LinerPlayer.setPlaybackParameters({
      speed: this._playbackRate,
      pitch,
    }).catch(() => undefined);
  }

  get readyState(): number {
    return this._readyState;
  }

  get networkState(): number {
    return this._networkState;
  }

  get error(): MediaError | null {
    return this._error;
  }

  get buffered(): TimeRanges {
    return makeTimeRanges(this._bufferedEnd);
  }

  removeAttribute(name: string): void {
    if (name === "src") {
      this._src = "";
      this._loadedForSrc = "";
      this._readyState = 0;
      this._duration = Number.NaN;
      this._currentTime = 0;
      this._bufferedEnd = 0;
      this._paused = true;
      this._intent = null;
      void LinerPlayer.stop().catch(() => undefined);
    }
  }

  load(autoplay: boolean = false): void {
    if (!this._src) {
      this.dispatchEvent(new Event("emptied"));
      return;
    }
    this._loadedForSrc = this._src;
    void LinerPlayer.load({
      url: this._src,
      trackId: this._meta.trackId || this._src,
      title: this._meta.title,
      artist: this._meta.artist,
      album: this._meta.album || "Liner",
      coverUrl: this._meta.coverUrl || undefined,
      startPositionMs: Math.round(this._currentTime * 1000),
      autoplay,
    }).catch((err) => {
      this._error = {
        code: 2,
        message: err instanceof Error ? err.message : String(err),
        MEDIA_ERR_ABORTED: 1,
        MEDIA_ERR_NETWORK: 2,
        MEDIA_ERR_DECODE: 3,
        MEDIA_ERR_SRC_NOT_SUPPORTED: 4,
      };
      this.dispatchEvent(new Event("error"));
    });
  }

  async play(): Promise<void> {
    if (!this._src) return;
    this._paused = false;
    this._intent = "play";
    this._playGuardUntil = Date.now() + 700;
    if (this._loadedForSrc !== this._src) {
      this.load(true);
      return;
    }
    await LinerPlayer.play();
  }

  pause(): void {
    this._paused = true;
    this._intent = "pause";
    this._playGuardUntil = Date.now() + 700;
    void LinerPlayer.pause().catch(() => undefined);
  }
}

export function isNativeAudioElement(el: unknown): el is NativeAudioElement {
  return el instanceof NativeAudioElement;
}
