import { describe, expect, it, vi } from "vitest";

const mocks = vi.hoisted(() => ({
  load: vi.fn(async () => undefined),
  play: vi.fn(async () => undefined),
  pause: vi.fn(async () => undefined),
  stop: vi.fn(async () => undefined),
  seekTo: vi.fn(async () => undefined),
  setVolume: vi.fn(async () => undefined),
  setPlaybackParameters: vi.fn(async () => undefined),
  updateMetadata: vi.fn(async () => undefined),
  addListener: vi.fn(
    async (
      _name: string,
      _cb: (ev: Record<string, unknown>) => void,
    ) => ({ remove: async () => undefined }),
  ),
}));

vi.mock("@/shared/platform/androidPlugins", () => ({
  LinerPlayer: mocks,
}));

import { NativeAudioElement } from "./nativeAudioElement";

describe("NativeAudioElement", () => {
  it("delegates load, play, pause, seek, volume, and speed/pitch to LinerPlayer", async () => {
    const el = new NativeAudioElement();
    el.setNativeMetadata({
      trackId: "yt:abc",
      title: "Track One",
      artist: "Artist One",
      album: "Album One",
    });
    el.src = "liner-local://cache-audio/0123456789abcdef0123";
    el.load();
    await el.play();
    el.pause();
    el.currentTime = 12.345;
    el.volume = 0.5;
    el.preservesPitch = false;
    el.playbackRate = 1.25;

    expect(mocks.load).toHaveBeenCalledWith(
      expect.objectContaining({
        url: "liner-local://cache-audio/0123456789abcdef0123",
        trackId: "yt:abc",
        title: "Track One",
        artist: "Artist One",
      }),
    );
    expect(mocks.play).toHaveBeenCalled();
    expect(mocks.pause).toHaveBeenCalled();
    expect(mocks.seekTo).toHaveBeenCalledWith({ positionMs: 12345 });
    expect(mocks.setVolume).toHaveBeenCalledWith({ volume: 0.5 });
    expect(mocks.setPlaybackParameters).toHaveBeenLastCalledWith({
      speed: 1.25,
      pitch: 1.25,
    });
  });

  it("ignores stale native pause events during play guard", async () => {
    let listener: ((ev: Record<string, unknown>) => void) | undefined;
    mocks.addListener.mockImplementationOnce(async (_name, cb) => {
      listener = cb;
      return { remove: async () => undefined };
    });

    const el = new NativeAudioElement();
    const onPause = vi.fn();
    el.addEventListener("pause", onPause);
    el.src = "liner-local://cache-audio/0123456789abcdef0123";
    await el.play();

    listener?.({ type: "pause", paused: true, currentTimeSec: 0 });
    expect(el.paused).toBe(false);
    expect(onPause).not.toHaveBeenCalled();

    listener?.({ type: "playing", paused: false, currentTimeSec: 1.2 });
    expect(el.paused).toBe(false);
  });
});
