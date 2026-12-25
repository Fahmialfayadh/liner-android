import type {
  DeeplinkTarget,
  LinerElectronApi,
} from "../../../electron/preload";
import type {
  AuthRefreshResult,
  StoredAuthSession,
} from "../../../electron/auth-session-store";
import type { LocalImportResult, LocalTrackRecord } from "../../../electron/local-tracks/types";
import type { SavedTrackRecord } from "../../../electron/saved-tracks/types";
import type { TvSession as YoutubeTvSession } from "../../../electron/youtube/tv-session";
import type { SolveResult as YoutubeSolveResult } from "../../../electron/youtube/n-solver";
import type { MainNetResult } from "../../../electron/netdiag";
import type { NetProbeResult } from "../../../electron/netprobe/types";
import { installAndroidFetchShim } from "./androidFetchShim";
import { LinerPoToken, LinerStorage, LinerSystem } from "./androidPlugins";
import { isAndroidApp } from "./runtime";

function parseJsonOrNull<T>(raw: string | null | undefined): T | null {
  if (!raw) return null;
  try {
    return JSON.parse(raw) as T;
  } catch {
    return null;
  }
}

function uint8ToBase64(bytes: Uint8Array): string {
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

const noopAsync = async () => undefined;
const noopFalse = async () => false;
const noop = () => undefined;
const noopUnsub = () => () => undefined;

let installed = false;

export function installAndroidElectronAdapter(): void {
  if (installed || !isAndroidApp() || typeof window === "undefined") return;
  installed = true;
  document.documentElement?.classList.add("is-android");

  installAndroidFetchShim();

  const authListeners = new Set<(session: StoredAuthSession | null) => void>();
  const deeplinkListeners = new Set<(target: DeeplinkTarget) => void>();

  void LinerSystem.addListener("deeplink", ({ targetJson }) => {
    const target = parseJsonOrNull<DeeplinkTarget>(targetJson);
    if (!target) return;
    for (const cb of deeplinkListeners) cb(target);
  }).catch(() => undefined);

  const emitAuth = (next: StoredAuthSession | null) => {
    for (const cb of authListeners) cb(next);
  };

  const api: LinerElectronApi = {
    platform: "android",
    isHyprland: false,
    minimize: async () => {
      await LinerSystem.moveTaskToBack().catch(() => undefined);
    },
    toggleMaximize: noopAsync,
    toggleFullScreen: noopAsync,
    close: async () => {
      await LinerSystem.moveTaskToBack().catch(() => undefined);
    },
    isMaximized: noopFalse,
    isFullScreen: noopFalse,
    getRememberWindowBounds: noopFalse,
    setRememberWindowBounds: async () => false,
    onWindowStateChange: noopUnsub,
    onWindowRestored: noopUnsub,
    onWindowMinimized: noopUnsub,
    notePresence: noop,
    warmOverlay: noop,
    dragStart: noop,
    dragMove: noop,
    dragEnd: noop,
    setEdgeKey: (key) => {
      window.__linerNativeSync?.setEdgeKeySync(key ?? "");
    },
    fetchCover: async (url) => {
      const res = await LinerStorage.fetchCover({ url }).catch(() => ({
        dataUrl: null,
      }));
      return res.dataUrl ?? null;
    },
    authSession: {
      get: () =>
        parseJsonOrNull<StoredAuthSession>(
          window.__linerNativeSync?.getAuthSessionSync(),
        ),
      set: async (next) => {
        const res = await LinerStorage.setAuthSession({
          sessionJson: next ? JSON.stringify(next) : null,
        });
        const stored = parseJsonOrNull<StoredAuthSession>(res.sessionJson);
        emitAuth(stored);
        return stored;
      },
      refresh: async (input) => {
        const res = await LinerStorage.refreshAuthSession(input);
        const parsed = parseJsonOrNull<AuthRefreshResult>(res.resultJson);
        if (!parsed) {
          return {
            outcome: "transient",
            session: parseJsonOrNull<StoredAuthSession>(
              window.__linerNativeSync?.getAuthSessionSync(),
            ),
            reason: "invalid refresh result",
          };
        }
        if (parsed.outcome === "refreshed" || parsed.outcome === "rotated") {
          emitAuth(parsed.session);
        } else if (parsed.outcome === "signed_out") {
          emitAuth(null);
        }
        return parsed;
      },
      onChange: (cb) => {
        authListeners.add(cb);
        return () => {
          authListeners.delete(cb);
        };
      },
    },
    youtubeAuthSession: {
      get: () =>
        parseJsonOrNull<StoredAuthSession>(
          window.__linerNativeSync?.getYoutubeAuthSessionSync(),
        ),
      set: async (next) => {
        const res = await LinerStorage.setYoutubeAuthSession({
          sessionJson: next ? JSON.stringify(next) : null,
        });
        return parseJsonOrNull<StoredAuthSession>(res.sessionJson);
      },
    },
    onDeeplink: (cb) => {
      deeplinkListeners.add(cb);
      return () => {
        deeplinkListeners.delete(cb);
      };
    },
    takeDeeplink: async () => {
      const syncRaw = window.__linerNativeSync?.takePendingDeeplinkSync();
      if (syncRaw) return parseJsonOrNull<DeeplinkTarget>(syncRaw);
      const res = await LinerSystem.takeDeeplink().catch(() => ({
        targetJson: null,
      }));
      return parseJsonOrNull<DeeplinkTarget>(res.targetJson);
    },
    diagnoseNetwork: async (hosts) => {
      const res = await LinerStorage.diagnoseNetwork({ hosts });
      return (
        parseJsonOrNull<MainNetResult>(res.json) ?? {
          dns: [],
          tcp: [],
          tls: [],
          controls: [],
          trace: null,
          platform: "android",
        }
      );
    },
    probeNetwork: async (options) => {
      const res = await LinerStorage.probeNetwork({
        json: JSON.stringify(options ?? {}),
      });
      return parseJsonOrNull<NetProbeResult>(res.json) as NetProbeResult;
    },
    openDownloads: noopFalse,
    openExportFolder: noopFalse,
    setAppIcon: noopAsync,
    getAppVersion: async () =>
      window.__linerNativeSync?.getAppVersionSync() || "2.2.0",
    getCacheStats: async () => {
      return LinerStorage.getCacheStats();
    },
    openCacheFolder: noopFalse,
    getStorageLocation: async () => {
      const stats = await LinerStorage.getAudioCacheStats().catch(() => ({
        totalBytes: 0,
        count: 0,
        path: "",
      }));
      return {
        custom: false,
        dir: stats.path,
        unavailable: false,
        result: null,
      };
    },
    pickStorageLocation: async () => ({
      status: "cancelled",
      target: null,
      bytes: 0,
      freeBytes: null,
      existing: false,
    }),
    planStorageReset: async () => ({
      status: "cancelled",
      target: null,
      bytes: 0,
      freeBytes: null,
      existing: false,
    }),
    applyStorageLocation: async () => "cancelled",
    clearCoversCache: async () => {
      const res = await LinerStorage.clearCoversCache().catch(() => ({
        ok: false,
      }));
      return res.ok;
    },
    clearAudioCache: async () => {
      const res = await LinerStorage.clearAudioCache().catch(() => ({
        ok: false,
      }));
      return res.ok;
    },
    clearHttpCache: async () => {
      const res = await LinerStorage.clearHttpCache().catch(() => ({
        ok: false,
      }));
      return res.ok;
    },
    checkForUpdates: async () => ({ available: false }),
    downloadUpdate: async () => ({ success: false, error: "Unsupported on Android" }),
    quitAndInstall: noopFalse,
    onUpdateAvailable: noopUnsub,
    onUpdateDownloadProgress: noopUnsub,
    onUpdateDownloaded: noopUnsub,
    onUpdateError: noopUnsub,
    touchbarUpdateState: noop,
    onTouchBarAction: noopUnsub,
    sendTouchBarAction: noop,
    getTouchBarInitialState: async () => null,
    onTouchBarRequestSync: noopUnsub,
    overlayUpdateState: noop,
    overlayReady: noop,
    onOverlayAction: noopUnsub,
    sendOverlayAction: noop,
    toggleOverlay: noopFalse,
    isOverlayOpen: noopFalse,
    closeOverlay: noop,
    onOverlayState: noopUnsub,
    getOverlayInitialState: async () => null,
    updateOverlaySettings: noop,
    pauseOverlayShortcuts: noop,
    getShortcutStatus: async () => ({}),
    onShortcutStatus: noopUnsub,
    onOverlaySettingsChanged: noopUnsub,
    onOverlayVisibility: noopUnsub,
    setOverlayAuthenticated: noop,
    discordUpdateState: noop,
    discordUpdateSettings: noop,
    getDiscordStatus: async () => ({ connected: false }),
    mintPoToken: async (identifier) => {
      const res = await LinerPoToken.call({
        method: "mint",
        payloadJson: JSON.stringify({ identifier }),
      });
      const val = parseJsonOrNull<{ token?: string } | string>(res.valueJson);
      if (typeof val === "string") return val;
      if (val && typeof val.token === "string") return val.token;
      throw new Error("PoToken worker returned empty token");
    },
    youtubeTvSession: async () => {
      const res = await LinerPoToken.call({
        method: "tv-session",
        payloadJson: "{}",
      });
      const val = parseJsonOrNull<YoutubeTvSession | { session: YoutubeTvSession }>(
        res.valueJson,
      );
      if (!val) throw new Error("YouTube TV session unavailable");
      return "session" in val ? val.session : val;
    },
    youtubeSolveN: async (playerId, values) => {
      const res = await LinerPoToken.call({
        method: "solve-n",
        payloadJson: JSON.stringify({ playerId, values }),
      });
      const val = parseJsonOrNull<YoutubeSolveResult>(res.valueJson);
      if (!val) throw new Error("YouTube n solver returned empty result");
      return val;
    },
    youtubePlayerEval: async (script, env) => {
      const res = await LinerPoToken.call({
        method: "player-eval",
        payloadJson: JSON.stringify({ script, env }),
      });
      return parseJsonOrNull<Record<string, string>>(res.valueJson) ?? {};
    },
    localTracksList: async () => {
      const res = await LinerStorage.localTracksList();
      return parseJsonOrNull<LocalTrackRecord[]>(res.json) ?? [];
    },
    localTracksImport: async () => {
      const res = await LinerStorage.localTracksPick();
      return (
        parseJsonOrNull<LocalImportResult>(res.json) ?? {
          added: [],
          duplicates: 0,
          failed: [],
        }
      );
    },
    localTracksPick: async () => {
      const res = await LinerStorage.localTracksPick();
      return parseJsonOrNull<LocalImportResult>(res.json);
    },
    localTracksRemove: async (ids) => {
      await LinerStorage.localTracksRemove({ ids });
    },
    localTracksRemoveAll: async () => {
      const res = await LinerStorage.localTracksRemoveAll();
      return res.count;
    },
    localTracksUsage: async () => LinerStorage.localTracksUsage(),
    savedTracksList: async () => {
      const res = await LinerStorage.savedTracksList();
      return parseJsonOrNull<SavedTrackRecord[]>(res.json) ?? [];
    },
    savedTracksSave: async (input) => {
      const payload = {
        meta: input.meta,
        audioBase64: uint8ToBase64(input.audio),
        mimeType: input.mimeType,
        ...(input.cover
          ? {
              coverBase64: uint8ToBase64(input.cover.data),
              coverMimeType: input.cover.mimeType,
            }
          : {}),
        ...(input.lyricsState ? { lyricsState: input.lyricsState } : {}),
        ...(input.lyrics !== undefined ? { lyrics: input.lyrics } : {}),
      };
      const res = await LinerStorage.savedTracksSave({
        json: JSON.stringify(payload),
      });
      return parseJsonOrNull<SavedTrackRecord>(res.json);
    },
    savedTracksRemove: async (trackIds) => {
      const res = await LinerStorage.savedTracksRemove({ trackIds });
      return res.count;
    },
    savedTracksRemoveAll: async () => {
      const res = await LinerStorage.savedTracksRemoveAll();
      return res.count;
    },
    savedTracksUsage: async () => LinerStorage.savedTracksUsage(),
    savedTracksUsageOf: async (trackIds) =>
      LinerStorage.savedTracksUsageOf({ trackIds }),
    savedTracksOpenFolder: noopFalse,
    savedTracksGetLyrics: async (trackId) => {
      const res = await LinerStorage.savedTracksGetLyrics({ trackId });
      return parseJsonOrNull<unknown>(res.json);
    },
    savedTracksSetLyrics: async (trackId, state, lyrics) => {
      const res = await LinerStorage.savedTracksSetLyrics({
        trackId,
        state,
        lyricsJson: lyrics !== undefined ? JSON.stringify(lyrics) : null,
      });
      return res.ok;
    },
    pathForFile: () => "",
  };

  window.linerElectron = api;
}

export async function saveAudioCacheBytesToAndroid(
  trackId: string,
  bytes: Uint8Array,
  mimeType: string,
): Promise<{ key: string; byteSize: number; ok: boolean }> {
  return LinerStorage.putAudioCache({
    trackId,
    base64: uint8ToBase64(bytes),
    mimeType,
  });
}

export async function deleteAudioCacheFileOnAndroid(
  trackId: string,
): Promise<void> {
  await LinerStorage.deleteAudioCache({ trackId }).catch(() => undefined);
}
