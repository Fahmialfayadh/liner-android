import { afterEach, describe, expect, it, vi } from "vitest";
import {
  resolveLocalMediaHttpUrl,
  rewriteUrlForProxy,
} from "./androidFetchShim";

describe("androidFetchShim", () => {
  afterEach(() => {
    delete window.__linerNativeSync;
    vi.restoreAllMocks();
  });

  it("returns null outside Android runtime", () => {
    expect(rewriteUrlForProxy("https://api.tryliner.fun/v1/search")).toBeNull();
    expect(resolveLocalMediaHttpUrl("liner-local://audio/abc123")).toBe(
      "liner-local://audio/abc123",
    );
  });

  it("rewrites Liner, YouTube, SoundCloud, and liner-local URLs when bridge exists", () => {
    window.__linerNativeSync = {
      getProxyConfigSync: () => JSON.stringify({ port: 43210, token: "tok123" }),
      getAuthSessionSync: () => "",
      getYoutubeAuthSessionSync: () => "",
      getAppVersionSync: () => "2.2.0",
      getDeviceModelSync: () => "Pixel",
      setEdgeKeySync: () => undefined,
      takePendingDeeplinkSync: () => "",
      resolveLocalMediaUrlSync: (u) => u,
    };

    expect(rewriteUrlForProxy("https://api.tryliner.fun/v1/me")).toBe(
      "http://127.0.0.1:43210/__proxy?url=https%3A%2F%2Fapi.tryliner.fun%2Fv1%2Fme",
    );
    expect(
      rewriteUrlForProxy("https://rr1---sn.googlevideo.com/videoplayback?id=1"),
    ).toBe(
      "http://127.0.0.1:43210/__proxy?url=https%3A%2F%2Frr1---sn.googlevideo.com%2Fvideoplayback%3Fid%3D1",
    );
    expect(rewriteUrlForProxy("https://api-v2.soundcloud.com/tracks/1")).toBe(
      "http://127.0.0.1:43210/__proxy?url=https%3A%2F%2Fapi-v2.soundcloud.com%2Ftracks%2F1",
    );
    expect(rewriteUrlForProxy("liner-local://cache-audio/deadbeef")).toBe(
      "http://127.0.0.1:43210/__local/cache-audio/deadbeef?t=tok123",
    );
    expect(rewriteUrlForProxy("https://example.com/unrelated")).toBeNull();
    expect(rewriteUrlForProxy("http://127.0.0.1:43210/__proxy?url=x")).toBeNull();
  });
});
