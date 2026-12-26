import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { Track } from "@/shared/types";
import type { LinerPlaybackSnapshot } from "@/shared/platform/androidPlugins";

const mocks = vi.hoisted(() => {
  const playerListeners: Array<(ev: Record<string, unknown>) => void> = [];
  return {
    playerListeners,
    resolvePlaybackStream: vi.fn(),
    player: {
      load: vi.fn(async (_opts?: Record<string, unknown>) => undefined),
      play: vi.fn(async () => undefined),
      pause: vi.fn(async () => undefined),
      stop: vi.fn(async () => undefined),
      seekTo: vi.fn(async (_opts?: { positionMs: number }) => undefined),
      setVolume: vi.fn(async (_opts?: { volume: number }) => undefined),
      setPlaybackParameters: vi.fn(
        async (_opts?: { speed: number; pitch: number }) => undefined,
      ),
      setAudioEffects: vi.fn(
        async (_opts?: Record<string, unknown>) => undefined,
      ),
      setNextTrack: vi.fn(async (_opts?: Record<string, unknown>) => undefined),
      stageQueue: vi.fn(
        async (_opts?: {
          expectedCurrentTrackId?: string;
          items: Array<{ trackId: string; url: string }>;
        }) => undefined,
      ),
      clearNextTrack: vi.fn(async () => undefined),
      setRepeatMode: vi.fn(
        async (_opts?: { mode: "off" | "one" }) => undefined,
      ),
      getState: vi.fn(async (): Promise<LinerPlaybackSnapshot> => ({
        hasMediaItem: false,
        paused: true,
        playWhenReady: false,
        playbackState: 1,
        upcomingCount: 0,
      })),
      updateMetadata: vi.fn(
        async (_opts?: Record<string, unknown>) => undefined,
      ),
      addListener: vi.fn(
        async (name: string, cb: (ev: Record<string, unknown>) => void) => {
          if (name === "playerEvent") playerListeners.push(cb);
          return { remove: async () => undefined };
        },
      ),
    },
    storage: {
      hasAudioCache: vi.fn(async (_opts: { trackId: string }) => ({
        exists: false,
        byteSize: 0,
        key: "",
      })),
      putAudioCache: vi.fn(async (_opts?: Record<string, unknown>) => ({
        key: "0123456789abcdef0123",
        byteSize: 16,
        ok: true,
      })),
      deleteAudioCache: vi.fn(async (_opts?: { trackId: string }) => ({
        ok: true,
      })),
    },
  };
});

vi.mock("@/shared/platform/runtime", () => ({
  isAndroidApp: () => true,
  isElectronApp: () => false,
}));

vi.mock("@/shared/platform/androidPlugins", () => ({
  LinerPlayer: mocks.player,
  LinerStorage: mocks.storage,
}));

vi.mock("./streamResolver", () => ({
  resolvePlaybackStream: mocks.resolvePlaybackStream,
}));

import { PlayerRuntime } from "./playerRuntime";
import { usePlayerStore } from "../store/playerStore";

function makeTrack(id: string): Track {
  return {
    id,
    title: `Track ${id}`,
    artists: "Artist",
    durationMs: 180_000,
    coverUrl: "",
    playCount: 0,
  };
}

describe("Android native background playback & queue staging", () => {
  let runtime: PlayerRuntime;

  beforeEach(() => {
    mocks.playerListeners.length = 0;
    vi.clearAllMocks();
    usePlayerStore.setState({
      status: "idle",
      currentTrack: null,
      queue: [],
      currentIndex: -1,
      positionMs: 0,
      durationMs: 0,
      volume: 0.85,
      repeat: "off",
      error: null,
      dispatch: vi.fn(),
    });
    runtime = new PlayerRuntime();
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("stages full upcoming queue without preloadTrack wiping it back to 1 track", async () => {
    const t1 = makeTrack("yt:track-1");
    const t2 = makeTrack("yt:track-2");
    const t3 = makeTrack("yt:track-3");
    const t4 = makeTrack("yt:track-4");

    mocks.storage.hasAudioCache.mockImplementation(
      async ({ trackId }: { trackId: string }) => {
        if (trackId === t1.id) {
          return { exists: true, byteSize: 1024, key: "aaaaaaaaaaaaaaaaaaaa" };
        }
        return { exists: false, byteSize: 0, key: "" };
      },
    );

    mocks.resolvePlaybackStream.mockImplementation(async (t: Track) => ({
      url: `https://example.com/${t.id}.webm`,
      mimeType: "audio/webm",
      codec: "opus",
      bitrate: 128_000,
      expiresAtMs: null,
    }));

    vi.spyOn(globalThis, "fetch").mockResolvedValue(
      new Response(
        new Uint8Array([
          0x1a, 0x45, 0xdf, 0xa3, 1, 2, 3, 4, 0, 0, 0, 0, 0, 0, 0, 0,
        ]),
        { status: 200, headers: { "content-type": "audio/webm" } },
      ),
    );

    usePlayerStore.setState({
      queue: [t1, t2, t3, t4],
      currentTrack: t1,
      currentIndex: 0,
    });

    // Simulate PlayerEngine calling stageQueueTracks + preloadTrack before loadAndPlay finishes
    void runtime.stageQueueTracks([t2, t3, t4]);

    // Trigger loadAndPlay and immediately emit canplay so it resolves fast
    const loadPromise = runtime.loadAndPlay(t1);
    await vi.waitFor(() => expect(mocks.player.load).toHaveBeenCalledTimes(1));
    for (const cb of mocks.playerListeners) {
      cb({ type: "canplay", readyState: 4, paused: true });
    }
    await loadPromise;

    await vi.waitFor(() => {
      const calls = mocks.player.stageQueue.mock.calls;
      const lastArg = calls[calls.length - 1]?.[0];
      expect(lastArg?.expectedCurrentTrackId).toBe(t1.id);
      expect(lastArg?.items.map((i) => i.trackId)).toEqual([
        t2.id,
        t3.id,
        t4.id,
      ]);
    });

    // Now preloadTrack(t2) completes and caches t2 — it MUST NOT call setNextTrack
    // and MUST keep t2, t3, t4 staged.
    await runtime.preloadTrack(t2);
    expect(mocks.player.setNextTrack).not.toHaveBeenCalled();

    const finalStageArg =
      mocks.player.stageQueue.mock.calls[
        mocks.player.stageQueue.mock.calls.length - 1
      ]?.[0];
    expect(finalStageArg?.items.map((i) => i.trackId)).toEqual([
      t2.id,
      t3.id,
      t4.id,
    ]);
  });

  it("never drops ExoPlayer volume to 0 on pause so lockscreen resume is audible", () => {
    runtime.pause();
    expect(mocks.player.pause).toHaveBeenCalledTimes(1);
    const zeroVolCalls = mocks.player.setVolume.mock.calls.filter(
      ([arg]) => arg?.volume === 0,
    );
    expect(zeroVolCalls).toHaveLength(0);
  });

  it("dispatches SKIP_NEXT on native ended even when duration is NaN or mismatched", async () => {
    const t1 = makeTrack("yt:vbr-track");
    const dispatch = vi.fn();
    usePlayerStore.setState({
      queue: [t1],
      currentTrack: t1,
      currentIndex: 0,
      status: "playing",
      dispatch,
    });

    mocks.player.getState.mockResolvedValueOnce({
      hasMediaItem: true,
      trackId: t1.id,
      url: "https://example.com/vbr.webm",
      currentTimeSec: 170,
      durationSec: 180,
      paused: false,
      playWhenReady: true,
      playbackState: 3,
      upcomingCount: 0,
    });
    await runtime.syncNativePlayback(false);

    // Emit native ended 4 seconds before header duration (common with VBR/Opus)
    for (const cb of mocks.playerListeners) {
      cb({
        type: "ended",
        currentTimeSec: 176,
        durationSec: 180,
        paused: true,
        readyState: 4,
      });
    }

    expect(dispatch).toHaveBeenCalledWith({
      type: "SKIP_NEXT",
      isAutoEnd: true,
    });
  });

  it("advances on visibility reopen when ExoPlayer reached STATE_ENDED with playWhenReady=true even if store.status was paused", async () => {
    const t1 = makeTrack("yt:s1");
    const t2 = makeTrack("yt:s2");
    const t3 = makeTrack("yt:s3");
    const dispatch = vi.fn();
    const onNativeTrackChange = vi.fn();
    runtime.onNativeTrackChange = onNativeTrackChange;

    usePlayerStore.setState({
      queue: [t1, t2, t3],
      currentTrack: t1,
      currentIndex: 0,
      status: "paused", // even if an earlier event flipped store.status to paused
      dispatch,
    });

    mocks.player.getState.mockResolvedValueOnce({
      hasMediaItem: true,
      trackId: t2.id,
      url: "https://example.com/s2.webm",
      currentTimeSec: 180,
      durationSec: 180,
      paused: true,
      playWhenReady: true,
      playbackState: 4, // Player.STATE_ENDED
      upcomingCount: 0,
    });

    const synced = await runtime.syncNativePlayback(true);
    expect(synced).toBe(true);
    expect(onNativeTrackChange).toHaveBeenCalledWith(t2.id, { paused: false });
    expect(dispatch).toHaveBeenCalledWith({
      type: "SKIP_NEXT",
      isAutoEnd: true,
    });
  });

  it("stays paused on visibility reopen when ExoPlayer reached STATE_ENDED with playWhenReady=false", async () => {
    const t1 = makeTrack("yt:s1");
    const dispatch = vi.fn();
    usePlayerStore.setState({
      queue: [t1],
      currentTrack: t1,
      currentIndex: 0,
      status: "paused",
      dispatch,
    });

    mocks.player.getState.mockResolvedValueOnce({
      hasMediaItem: true,
      trackId: t1.id,
      url: "https://example.com/s1.webm",
      currentTimeSec: 180,
      durationSec: 180,
      paused: true,
      playWhenReady: false,
      playbackState: 4,
      upcomingCount: 0,
    });

    await runtime.syncNativePlayback(true);
    expect(dispatch).not.toHaveBeenCalled();
    expect(usePlayerStore.getState().status).toBe("paused");
  });
});
