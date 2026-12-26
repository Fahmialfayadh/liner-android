import { describe, expect, it, vi } from "vitest";

const mocks = vi.hoisted(() => ({
  load: vi.fn(async () => undefined),
  play: vi.fn(async () => undefined),
  pause: vi.fn(async () => undefined),
  stop: vi.fn(async () => undefined),
  seekTo: vi.fn(async () => undefined),
  setVolume: vi.fn(async () => undefined),
  setPlaybackParameters: vi.fn(async () => undefined),
  setAudioEffects: vi.fn(async () => undefined),
  setNextTrack: vi.fn(async () => undefined),
  stageQueue: vi.fn(async () => undefined),
  clearNextTrack: vi.fn(async () => undefined),
  setRepeatMode: vi.fn(async () => undefined),
  getState: vi.fn(async () => ({ hasMediaItem: false, paused: true })),
  updateMetadata: vi.fn(async () => undefined),
  addListener: vi.fn(
    async (_name: string, _cb: (ev: Record<string, unknown>) => void) => ({
      remove: async () => undefined,
    }),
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

  it("reattaches from native playback snapshot without calling load()", () => {
    const el = new NativeAudioElement();
    mocks.load.mockClear();

    const attached = el.reattachFromNativeState({
      hasMediaItem: true,
      url: "liner-local://cache-audio/0123456789abcdef0123",
      trackId: "yt:resume",
      title: "Resumed Track",
      artist: "Artist",
      album: "Album",
      currentTimeSec: 42.5,
      durationSec: 180,
      bufferedEndSec: 120,
      paused: false,
      readyState: 4,
    });

    expect(attached).toBe(true);
    expect(mocks.load).not.toHaveBeenCalled();
    expect(el.src).toBe("liner-local://cache-audio/0123456789abcdef0123");
    expect(el.currentTime).toBe(42.5);
    expect(el.duration).toBe(180);
    expect(el.paused).toBe(false);
    expect(el.readyState).toBe(4);
  });

  it("emits CustomEvent trackchange with detail.trackId", () => {
    let listener: ((ev: Record<string, unknown>) => void) | undefined;
    mocks.addListener.mockImplementationOnce(async (_name, cb) => {
      listener = cb;
      return { remove: async () => undefined };
    });

    const el = new NativeAudioElement();
    let receivedId: string | undefined;
    el.addEventListener("trackchange", (ev) => {
      receivedId = (ev as CustomEvent<{ trackId?: string }>).detail?.trackId;
    });

    listener?.({
      type: "trackchange",
      trackId: "yt:next-track",
      currentTimeSec: 0,
      durationSec: 200,
      paused: false,
    });

    expect(receivedId).toBe("yt:next-track");
    expect(el.currentTime).toBe(0);
    expect(el.duration).toBe(200);
    expect(el.paused).toBe(false);
  });

  it("resets stale duration and updates src on trackchange without durationSec, then emits durationchange on later timeupdate", () => {
    let listener: ((ev: Record<string, unknown>) => void) | undefined;
    mocks.addListener.mockImplementationOnce(async (_name, cb) => {
      listener = cb;
      return { remove: async () => undefined };
    });

    const el = new NativeAudioElement();
    const onDurationChange = vi.fn();
    el.addEventListener("durationchange", onDurationChange);

    el.src = "liner-local://cache-audio/0123456789abcdef0123";
    listener?.({
      type: "durationchange",
      durationSec: 300,
      currentTimeSec: 10,
      paused: false,
    });
    expect(el.duration).toBe(300);

    // Native gapless transition without durationSec yet must NOT keep 300s from previous track
    listener?.({
      type: "trackchange",
      trackId: "yt:shorter-track",
      url: "https://example.com/shorter.webm",
      currentTimeSec: 0,
      paused: false,
    });

    expect(el.src).toBe("https://example.com/shorter.webm");
    expect(Number.isNaN(el.duration)).toBe(true);

    // Later timeupdate supplies the real duration and notifies durationchange listeners
    onDurationChange.mockClear();
    listener?.({
      type: "timeupdate",
      currentTimeSec: 0.5,
      durationSec: 180,
      paused: false,
    });
    expect(el.duration).toBe(180);
    expect(onDurationChange).toHaveBeenCalledTimes(1);
  });

  it("reattaches from snapshot even when url is absent and uses atomic autoplay load", async () => {
    const el = new NativeAudioElement();
    mocks.load.mockClear();
    mocks.play.mockClear();

    const attached = el.reattachFromNativeState({
      hasMediaItem: true,
      trackId: "yt:fallback-id",
      paused: false,
      currentTimeSec: 15,
    });
    expect(attached).toBe(true);
    expect(el.src).toBe("liner-native://yt:fallback-id");
    expect(Number.isNaN(el.duration)).toBe(true);

    el.src = "https://example.com/track.webm";
    await el.play();
    expect(mocks.load).toHaveBeenCalledWith(
      expect.objectContaining({
        url: "https://example.com/track.webm",
        autoplay: true,
      }),
    );
    expect(mocks.play).not.toHaveBeenCalled();

    el.setNativeRepeatMode("one");
    expect(mocks.setRepeatMode).toHaveBeenCalledWith({ mode: "one" });
  });
});
