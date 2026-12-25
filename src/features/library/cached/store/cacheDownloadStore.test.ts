import { beforeEach, describe, expect, it, vi } from "vitest";
import type { Track } from "@/shared/types";

const mocks = vi.hoisted(() => {
  const cached = new Set<string>();
  return {
    cached,
    putTrack: vi.fn(async () => undefined),
    saveAudioBlob: vi.fn(async (id: string) => {
      cached.add(id);
      return true;
    }),
    resolvePlaybackStream: vi.fn(),
    downloadAudioBytes: vi.fn(),
    preloadCoverArt: vi.fn(async () => undefined),
    findLyrics: vi.fn(async () => null),
    storeLyrics: vi.fn(async () => undefined),
    refreshStorageAnalytics: vi.fn(async () => undefined),
    showToast: vi.fn(),
    dismissToast: vi.fn(),
  };
});

vi.mock("@/shared/storage", () => ({
  linerDb: {
    putTrack: mocks.putTrack,
  },
  audioCache: {
    currentGeneration: () => 1,
    isCached: (id: string) => mocks.cached.has(id),
    hasAudio: async (id: string) => mocks.cached.has(id),
    saveAudioBlob: mocks.saveAudioBlob,
    subscribeCachedIds: () => () => undefined,
  },
}));

vi.mock("@/features/player/engine/streamResolver", () => ({
  resolvePlaybackStream: mocks.resolvePlaybackStream,
}));

vi.mock("@/shared/youtube", () => ({
  downloadAudioBytes: mocks.downloadAudioBytes,
}));

vi.mock("@/features/covers/lib/coverArt", () => ({
  preloadCoverArt: mocks.preloadCoverArt,
}));

vi.mock("@/features/library/saved/engine/savedTrackFetcher", () => ({
  findLyrics: mocks.findLyrics,
}));

vi.mock("@/features/lyrics", () => ({
  storeLyrics: mocks.storeLyrics,
}));

vi.mock("@/shared/utils/cacheManager", () => ({
  refreshStorageAnalytics: mocks.refreshStorageAnalytics,
}));

vi.mock("@/shared/ui", () => ({
  showToast: mocks.showToast,
  dismissToast: mocks.dismissToast,
}));

import {
  downloadCollectionToCache,
  downloadTrackToCache,
} from "./cacheDownloadStore";

// Valid OggS magic header so isStandaloneAudioFile passes
const OGG_BYTES = new Uint8Array([
  0x4f, 0x67, 0x67, 0x53, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4,
]);

function sampleTrack(id: string, title = "Song"): Track {
  return {
    id,
    title,
    artists: "Artist",
    coverUrl: "https://example.com/c.jpg",
    durationMs: 180_000,
    playCount: 0,
  };
}

describe("cacheDownloadStore", () => {
  beforeEach(() => {
    mocks.cached.clear();
    vi.clearAllMocks();
    mocks.resolvePlaybackStream.mockResolvedValue({
      url: "https://cdn.example.com/audio.ogg",
      mimeType: "audio/ogg",
      codec: "opus",
      bitrate: 128000,
      expiresAtMs: null,
    });
    mocks.downloadAudioBytes.mockResolvedValue(OGG_BYTES);
  });

  it("downloads a single track into linerDb and audioCache", async () => {
    const track = sampleTrack("yt:track-1", "First");
    const ok = await downloadTrackToCache(track);

    expect(ok).toBe(true);
    expect(mocks.putTrack).toHaveBeenCalledWith(track);
    expect(mocks.saveAudioBlob).toHaveBeenCalledTimes(1);
    expect(mocks.cached.has("yt:track-1")).toBe(true);
  });

  it("downloads uncached tracks in a playlist batch and skips already cached tracks", async () => {
    mocks.cached.add("yt:already");
    const tracks = [
      sampleTrack("yt:already", "Already"),
      sampleTrack("yt:new-1", "New 1"),
      sampleTrack("yt:new-2", "New 2"),
      sampleTrack("local:abc", "Local Ignored"),
    ];

    await downloadCollectionToCache("playlist:p1", "My Playlist", tracks);

    expect(mocks.saveAudioBlob).toHaveBeenCalledTimes(2);
    expect(mocks.cached.has("yt:new-1")).toBe(true);
    expect(mocks.cached.has("yt:new-2")).toBe(true);
  });
});
