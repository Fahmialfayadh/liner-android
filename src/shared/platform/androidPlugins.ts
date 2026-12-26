import { registerPlugin, type PluginListenerHandle } from "@capacitor/core";

export interface LinerPlayerEvent {
  type:
    | "timeupdate"
    | "durationchange"
    | "seeked"
    | "ratechange"
    | "play"
    | "pause"
    | "playing"
    | "waiting"
    | "canplay"
    | "loadedmetadata"
    | "ended"
    | "error"
    | "emptied"
    | "trackchange";
  trackId?: string;
  url?: string;
  title?: string;
  artist?: string;
  album?: string;
  coverUrl?: string;
  currentTimeSec?: number;
  durationSec?: number;
  bufferedEndSec?: number;
  paused?: boolean;
  readyState?: number;
  networkState?: number;
  errorCode?: number;
  errorMessage?: string;
}

export interface LinerMediaActionEvent {
  action: "play" | "pause" | "next" | "prev" | "seekto" | "stop";
  seekTimeSec?: number;
}

export interface LinerPlayerPlugin {
  getState(): Promise<LinerPlaybackSnapshot>;
  load(options: {
    url: string;
    trackId: string;
    title?: string;
    artist?: string;
    album?: string;
    coverUrl?: string;
    startPositionMs?: number;
    autoplay?: boolean;
  }): Promise<void>;
  play(): Promise<void>;
  pause(): Promise<void>;
  stop(): Promise<void>;
  seekTo(options: { positionMs: number }): Promise<void>;
  setVolume(options: { volume: number }): Promise<void>;
  setPlaybackParameters(options: {
    speed: number;
    pitch: number;
  }): Promise<void>;
  setAudioEffects(options: {
    eqEnabled: boolean;
    eqGains: number[];
    reverbEnabled: boolean;
    reverbLevel: number;
  }): Promise<void>;
  setNextTrack(options: {
    url: string;
    trackId: string;
    title?: string;
    artist?: string;
    album?: string;
    coverUrl?: string;
  }): Promise<void>;
  stageQueue(options: {
    expectedCurrentTrackId?: string;
    items: Array<{
      url: string;
      trackId: string;
      title?: string;
      artist?: string;
      album?: string;
      coverUrl?: string;
    }>;
  }): Promise<void>;
  clearNextTrack(): Promise<void>;
  setRepeatMode(options: { mode: "off" | "one" }): Promise<void>;
  updateMetadata(options: {
    title: string;
    artist: string;
    album?: string;
    coverUrl?: string;
  }): Promise<void>;
  addListener(
    eventName: "playerEvent",
    listenerFunc: (event: LinerPlayerEvent) => void,
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: "mediaAction",
    listenerFunc: (event: LinerMediaActionEvent) => void,
  ): Promise<PluginListenerHandle>;
}

export interface LinerStoragePlugin {
  setAuthSession(options: {
    sessionJson: string | null;
  }): Promise<{ sessionJson: string | null }>;
  refreshAuthSession(options: {
    apiBaseUrl: string;
    refreshToken?: string;
  }): Promise<{ resultJson: string }>;
  setYoutubeAuthSession(options: {
    sessionJson: string | null;
  }): Promise<{ sessionJson: string | null }>;
  fetchCover(options: { url: string }): Promise<{ dataUrl: string | null }>;
  putAudioCache(options: {
    trackId: string;
    base64: string;
    mimeType: string;
  }): Promise<{ key: string; byteSize: number; ok: boolean }>;
  putAudioCacheFromUrl(options: {
    trackId: string;
    url: string;
    mimeType?: string;
  }): Promise<{ key: string; byteSize: number; ok: boolean }>;
  hasAudioCache(options: {
    trackId: string;
  }): Promise<{ exists: boolean; byteSize: number; key: string }>;
  deleteAudioCache(options: { trackId: string }): Promise<{ ok: boolean }>;
  clearAudioCache(): Promise<{ ok: boolean }>;
  getAudioCacheStats(): Promise<{
    totalBytes: number;
    count: number;
    path: string;
  }>;
  getCacheStats(): Promise<{
    cacheSize: number;
    httpCacheSize: number;
    codeCacheSize: number;
    serviceWorkerSize: number;
    indexedDbSize: number;
    localStorageSize: number;
    blobStorageSize: number;
    cachePath: string;
  }>;
  clearCoversCache(): Promise<{ ok: boolean }>;
  clearHttpCache(): Promise<{ ok: boolean }>;
  localTracksList(): Promise<{ json: string }>;
  localTracksPick(): Promise<{ json: string }>;
  localTracksRemove(options: { ids: string[] }): Promise<void>;
  localTracksRemoveAll(): Promise<{ count: number }>;
  localTracksUsage(): Promise<{ count: number; bytes: number }>;
  savedTracksList(): Promise<{ json: string }>;
  savedTracksSave(options: { json: string }): Promise<{ json: string }>;
  savedTracksRemove(options: {
    trackIds: string[];
  }): Promise<{ count: number }>;
  savedTracksRemoveAll(): Promise<{ count: number }>;
  savedTracksUsage(): Promise<{
    count: number;
    bytes: number;
    freeBytes: number | null;
  }>;
  savedTracksUsageOf(options: {
    trackIds: string[];
  }): Promise<{ count: number; bytes: number }>;
  savedTracksGetLyrics(options: {
    trackId: string;
  }): Promise<{ json: string | null }>;
  savedTracksSetLyrics(options: {
    trackId: string;
    state: string;
    lyricsJson: string | null;
  }): Promise<{ ok: boolean }>;
  diagnoseNetwork(options: { hosts: string[] }): Promise<{ json: string }>;
  probeNetwork(options: { json: string }): Promise<{ json: string }>;
}

export interface LinerPoTokenPlugin {
  call(options: {
    method: "mint" | "tv-session" | "solve-n" | "player-eval";
    payloadJson: string;
  }): Promise<{ valueJson: string }>;
}

export interface LinerSystemPlugin {
  takeDeeplink(): Promise<{ targetJson: string | null }>;
  moveTaskToBack(): Promise<void>;
  getBatteryOptimizationStatus(): Promise<{ ignoring: boolean }>;
  requestIgnoreBatteryOptimization(): Promise<{ opened: boolean }>;
  addListener(
    eventName: "deeplink",
    listenerFunc: (event: { targetJson: string }) => void,
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: "backButton",
    listenerFunc: () => void,
  ): Promise<PluginListenerHandle>;
}
export interface LinerPlaybackSnapshot {
  hasMediaItem: boolean;
  url?: string;
  trackId?: string;
  title?: string;
  artist?: string;
  album?: string;
  coverUrl?: string;
  currentTimeSec?: number;
  durationSec?: number;
  bufferedEndSec?: number;
  paused: boolean;
  playWhenReady?: boolean;
  readyState?: number;
  playbackState?: number;
  upcomingCount?: number;
  playbackRate?: number;
  pitch?: number;
}
export const LinerPlayer = registerPlugin<LinerPlayerPlugin>("LinerPlayer");
export const LinerStorage = registerPlugin<LinerStoragePlugin>("LinerStorage");
export const LinerPoToken = registerPlugin<LinerPoTokenPlugin>("LinerPoToken");
export const LinerSystem = registerPlugin<LinerSystemPlugin>("LinerSystem");
