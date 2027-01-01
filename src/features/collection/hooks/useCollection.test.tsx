// @vitest-environment jsdom
import React from "react";
import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { createRoot, Root } from "react-dom/client";
import { act } from "react";
import { useCollection } from "./useCollection";
import { api } from "@/shared/api";
import { queryCache } from "@/shared/cache/queryCache";

(globalThis as any).IS_REACT_ACT_ENVIRONMENT = true;

vi.mock("@/shared/api", () => ({
  api: {
    getPlaylist: vi.fn(),
    getAlbum: vi.fn(),
    getDailyMixes: vi.fn(),
  },
  getAuthSession: () => ({ accessToken: "test-token", user: { id: "u1" } }),
  mediaUrl: (url: string) => url,
  toClientTrack: (track: any) => ({
    id: track.id,
    title: track.title,
    artists: "",
    coverUrl: "",
    durationMs: track.durationMs || 0,
    playCount: 0,
  }),
}));

vi.mock("@/features/home/hooks/useDailyMixes", () => ({
  getDailyMixArtists: () => [],
}));

const flush = () =>
  act(async () => {
    await new Promise((r) => setTimeout(r, 0));
  });

describe("useCollection offline copy", () => {
  let container: HTMLDivElement;
  let root: Root;
  let result: ReturnType<typeof useCollection> | undefined;

  function Probe() {
    result = useCollection("playlist", "pub1");
    return null;
  }

  beforeEach(() => {
    container = document.createElement("div");
    document.body.appendChild(container);
    root = createRoot(container);
    vi.clearAllMocks();
    localStorage.clear();
    queryCache.clear();
    result = undefined;
    (api.getPlaylist as any).mockResolvedValue({
      type: "playlist",
      title: "Public Mix",
      author: "Someone",
      description: null,
      cover: null,
      tracks: [
        { id: "t1", title: "One", durationMs: 1000 },
        { id: "t2", title: "Two", durationMs: 2000 },
      ],
    });
  });

  afterEach(() => {
    act(() => root.unmount());
    document.body.removeChild(container);
  });

  it("opens the saved copy when the network is gone, after the in-memory cache is cleared", async () => {
    act(() => root.render(<Probe />));
    await flush();
    expect(result?.data?.title).toBe("Public Mix");
    expect(result?.data?.tracks).toHaveLength(2);
    act(() => root.unmount());

    // restart: in-memory cache gone, network unreachable
    queryCache.clear();
    (api.getPlaylist as any).mockRejectedValue(new Error("offline"));
    root = createRoot(container);
    act(() => root.render(<Probe />));

    expect(result?.loading).toBe(false);
    expect(result?.data?.tracks).toHaveLength(2);
    await flush();

    expect(result?.data?.title).toBe("Public Mix");
    expect(result?.data?.tracks).toHaveLength(2);
  });
});
