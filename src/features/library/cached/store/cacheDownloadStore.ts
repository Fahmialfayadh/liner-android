import { useCallback, useMemo, useSyncExternalStore } from "react";
import { create } from "zustand";
import { audioCache, linerDb } from "@/shared/storage";
import { isStandaloneAudioFile } from "@/shared/storage/audioFormat";
import { isLocalTrackId } from "@/shared/media/local";
import { isSavedTrack } from "@/shared/media/saved";
import { resolvePlaybackStream } from "@/features/player/engine/streamResolver";
import { downloadAudioBytes } from "@/shared/youtube";
import { preloadCoverArt } from "@/features/covers/lib/coverArt";
import { findLyrics } from "@/features/library/saved/engine/savedTrackFetcher";
import { storeLyrics } from "@/features/lyrics";
import { refreshStorageAnalytics } from "@/shared/utils/cacheManager";
import { createTranslatorSync, getStoredLocale } from "@/languages";
import { dismissToast, showToast } from "@/shared/ui";
import type { Track } from "@/shared/types";

const BATCH_CONCURRENCY = 2;
const MAX_CACHEABLE_DURATION_MS = 20 * 60 * 1000;

export interface CacheBatchProgress {
  key: string;
  title: string;
  total: number;
  completed: number;
  failed: number;
}

interface CacheDownloadState {
  tracksInFlight: Record<string, true>;
  batches: Record<string, CacheBatchProgress>;
}

export const useCacheDownloadStore = create<CacheDownloadState>(() => ({
  tracksInFlight: {},
  batches: {},
}));

const inflightTracks = new Map<string, Promise<boolean>>();
const batchControllers = new Map<string, AbortController>();

function translate() {
  return createTranslatorSync(getStoredLocale());
}

export function isTrackEligibleForCache(track: Pick<Track, "id" | "durationMs">): boolean {
  if (!track.id || isLocalTrackId(track.id) || isSavedTrack(track.id)) {
    return false;
  }
  if (track.durationMs && track.durationMs > MAX_CACHEABLE_DURATION_MS) {
    return false;
  }
  return true;
}

async function cacheTrackBestEffortExtras(track: Track): Promise<void> {
  if (track.coverUrl) {
    void preloadCoverArt(track.coverUrl).catch(() => undefined);
  }
  try {
    const found = await findLyrics(track);
    if (found?.state === "found" && found.candidate) {
      const c = found.candidate;
      await storeLyrics(track.id, c, [
        {
          provider: c.provider,
          syncLevel: c.syncLevel,
          quality: c.quality.total,
          candidate: c,
        },
      ]);
    }
  } catch {
    // Lyrics caching is optional best-effort
  }
}

async function runSingleTrackDownload(
  track: Track,
  signal?: AbortSignal,
): Promise<boolean> {
  if (!isTrackEligibleForCache(track)) return false;
  if (audioCache.isCached(track.id) || (await audioCache.hasAudio(track.id))) {
    await linerDb.putTrack(track).catch(() => undefined);
    return true;
  }

  const generation = audioCache.currentGeneration();
  const controller = new AbortController();
  const onAbort = () => controller.abort(signal?.reason);
  if (signal?.aborted) return false;
  signal?.addEventListener("abort", onAbort, { once: true });

  try {
    const stream = await resolvePlaybackStream(track, controller.signal);
    try {
      if (controller.signal.aborted) return false;

      let blob: Blob | null = null;
      if (stream.blob) {
        blob = stream.blob;
      } else if (stream.completed) {
        blob = await stream.completed;
      } else {
        const bytes = await downloadAudioBytes(stream.url, {
          contentLength: stream.contentLength,
          signal: controller.signal,
        });
        if (!bytes || controller.signal.aborted) return false;
        const mimeType = stream.mimeType || "audio/webm";
        if (!mimeType.startsWith("audio/") && !mimeType.startsWith("video/")) {
          return false;
        }
        if (!isStandaloneAudioFile(bytes.subarray(0, 16))) {
          return false;
        }
        blob = new Blob([bytes], { type: mimeType });
      }

      if (!blob || blob.size === 0 || controller.signal.aborted) return false;
      if (generation !== audioCache.currentGeneration()) return false;

      await linerDb.putTrack(track);
      const saved = await audioCache.saveAudioBlob(
        track.id,
        blob,
        blob.type || stream.mimeType || "audio/webm",
        generation,
      );
      if (!saved) return false;

      void cacheTrackBestEffortExtras(track);
      return true;
    } finally {
      stream.release?.();
    }
  } finally {
    signal?.removeEventListener("abort", onAbort);
  }
}

export async function downloadTrackToCache(
  track: Track,
  options: { silent?: boolean; signal?: AbortSignal } = {},
): Promise<boolean> {
  if (!isTrackEligibleForCache(track)) return false;

  if (audioCache.isCached(track.id)) {
    if (!options.silent) {
      const t = translate();
      showToast(t("common.saved_to_cache"), "checkmark", {
        description: track.artists
          ? `${track.title} — ${track.artists}`
          : track.title,
      });
    }
    return true;
  }

  const existing = inflightTracks.get(track.id);
  if (existing) return existing;

  const toastId = `cache-track-${track.id}`;
  const description = track.artists
    ? `${track.title} — ${track.artists}`
    : track.title;

  if (!options.silent) {
    const t = translate();
    showToast(t("common.downloading_to_cache"), "loader", {
      id: toastId,
      description,
    });
  }

  useCacheDownloadStore.setState((state) => ({
    tracksInFlight: { ...state.tracksInFlight, [track.id]: true },
  }));

  const task = runSingleTrackDownload(track, options.signal)
    .then((ok) => {
      if (!options.silent) {
        const t = translate();
        dismissToast(toastId);
        if (ok) {
          showToast(t("common.saved_to_cache"), "checkmark", { description });
        } else if (!options.signal?.aborted) {
          showToast(t("common.cache_download_failed"), "error", {
            description,
          });
        }
      }
      if (ok) {
        void refreshStorageAnalytics(true).catch(() => null);
      }
      return ok;
    })
    .catch(() => {
      if (!options.silent && !options.signal?.aborted) {
        const t = translate();
        dismissToast(toastId);
        showToast(t("common.cache_download_failed"), "error", { description });
      }
      return false;
    })
    .finally(() => {
      inflightTracks.delete(track.id);
      useCacheDownloadStore.setState((state) => {
        const next = { ...state.tracksInFlight };
        delete next[track.id];
        return { tracksInFlight: next };
      });
    });

  inflightTracks.set(track.id, task);
  return task;
}

export function cancelCollectionCache(batchKey: string): void {
  const controller = batchControllers.get(batchKey);
  if (!controller) return;
  const batch = useCacheDownloadStore.getState().batches[batchKey];
  batchControllers.delete(batchKey);
  controller.abort();
  useCacheDownloadStore.setState((state) => {
    const next = { ...state.batches };
    delete next[batchKey];
    return { batches: next };
  });
  if (batch) {
    const t = translate();
    showToast(t("common.cache_cancelled"), "info", {
      description: batch.title,
    });
  }
}

export async function downloadCollectionToCache(
  batchKey: string,
  title: string,
  tracks: Track[],
): Promise<void> {
  if (batchControllers.has(batchKey)) return;

  const eligible = tracks.filter(isTrackEligibleForCache);
  const seen = new Set<string>();
  const pending = eligible.filter((track) => {
    if (seen.has(track.id)) return false;
    seen.add(track.id);
    return !audioCache.isCached(track.id);
  });

  const t = translate();
  if (pending.length === 0) {
    if (eligible.length > 0) {
      showToast(t("common.all_cached"), "checkmark", { description: title });
    }
    return;
  }

  const controller = new AbortController();
  batchControllers.set(batchKey, controller);

  useCacheDownloadStore.setState((state) => ({
    batches: {
      ...state.batches,
      [batchKey]: {
        key: batchKey,
        title,
        total: pending.length,
        completed: 0,
        failed: 0,
      },
    },
  }));

  let cursor = 0;
  let succeeded = 0;
  let failed = 0;

  const worker = async () => {
    while (!controller.signal.aborted) {
      const index = cursor++;
      if (index >= pending.length) break;
      const track = pending[index]!;
      const ok = await downloadTrackToCache(track, {
        silent: true,
        signal: controller.signal,
      });
      if (controller.signal.aborted) break;
      if (ok) succeeded += 1;
      else failed += 1;

      useCacheDownloadStore.setState((state) => {
        const current = state.batches[batchKey];
        if (!current) return state;
        return {
          batches: {
            ...state.batches,
            [batchKey]: {
              ...current,
              completed: succeeded + failed,
              failed,
            },
          },
        };
      });
    }
  };

  try {
    const workers = Array.from(
      { length: Math.min(BATCH_CONCURRENCY, pending.length) },
      () => worker(),
    );
    await Promise.all(workers);
  } finally {
    const wasActive = batchControllers.delete(batchKey);
    useCacheDownloadStore.setState((state) => {
      if (!state.batches[batchKey]) return state;
      const next = { ...state.batches };
      delete next[batchKey];
      return { batches: next };
    });

    if (wasActive && !controller.signal.aborted) {
      void refreshStorageAnalytics(true).catch(() => null);
      const tr = translate();
      if (succeeded > 0) {
        showToast(
          tr("common.cached_tracks_done", { count: succeeded }),
          "checkmark",
          { description: title },
        );
      } else if (failed > 0) {
        showToast(tr("common.cache_download_failed"), "error", {
          description: title,
        });
      }
    }
  }
}

export function useIsTrackCaching(trackId: string | undefined): boolean {
  return useCacheDownloadStore((state) =>
    Boolean(trackId && state.tracksInFlight[trackId]),
  );
}

export function useCacheBatch(
  batchKey: string | undefined,
): CacheBatchProgress | null {
  return useCacheDownloadStore((state) =>
    batchKey ? (state.batches[batchKey] ?? null) : null,
  );
}

const subscribeCachedIds = (listener: () => void) =>
  audioCache.subscribeCachedIds(listener);

export function useCollectionCacheStatus(tracks: Track[]): {
  cacheableCount: number;
  cachedCount: number;
  allCached: boolean;
} {
  const eligibleIds = useMemo(() => {
    const ids = new Set<string>();
    for (const track of tracks) {
      if (isTrackEligibleForCache(track)) ids.add(track.id);
    }
    return Array.from(ids);
  }, [tracks]);

  const getSnapshot = useCallback(() => {
    let count = 0;
    for (const id of eligibleIds) {
      if (audioCache.isCached(id)) count += 1;
    }
    return count;
  }, [eligibleIds]);

  const cachedCount = useSyncExternalStore(
    subscribeCachedIds,
    getSnapshot,
    () => 0,
  );

  return {
    cacheableCount: eligibleIds.length,
    cachedCount,
    allCached: eligibleIds.length > 0 && cachedCount >= eligibleIds.length,
  };
}
