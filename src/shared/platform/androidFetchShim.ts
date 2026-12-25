import { isAndroidApp } from "./runtime";

export interface ProxyConfig {
  port: number;
  token: string;
}

const PROXIED_DOMAINS = [
  "tryliner.fun",
  "liner.wtf",
  "youtube.com",
  "googlevideo.com",
  "ytimg.com",
  "ggpht.com",
  "googleusercontent.com",
  "soundcloud.com",
  "sndcdn.com",
  "soundcloud.cloud",
  "spotify.com",
  "spotifycdn.com",
  "spotify.link",
  "scdn.co",
  "deezer.com",
  "dzcdn.net",
  "music.apple.com",
  "mzstatic.com",
  "genius.com",
  "r2.cloudflarestorage.com",
];

let cachedProxyConfig: ProxyConfig | null = null;
let installed = false;

export function getProxyConfig(): ProxyConfig | null {
  if (!isAndroidApp()) return null;
  if (cachedProxyConfig) return cachedProxyConfig;
  try {
    const raw = window.__linerNativeSync?.getProxyConfigSync();
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<ProxyConfig>;
    if (typeof parsed.port === "number" && parsed.port > 0 && parsed.token) {
      cachedProxyConfig = { port: parsed.port, token: parsed.token };
      return cachedProxyConfig;
    }
  } catch {
    return null;
  }
  return null;
}

function shouldProxyHost(hostname: string): boolean {
  const host = hostname.toLowerCase();
  return PROXIED_DOMAINS.some(
    (domain) => host === domain || host.endsWith(`.${domain}`),
  );
}

export function resolveLocalMediaHttpUrl(rawUrl: string): string {
  if (!rawUrl.startsWith("liner-local://")) return rawUrl;
  const cfg = getProxyConfig();
  if (!cfg) return rawUrl;
  try {
    const parsed = new URL(rawUrl);
    const bucket = encodeURIComponent(parsed.hostname);
    const id = parsed.pathname.replace(/^\/+/, "");
    return `http://127.0.0.1:${cfg.port}/__local/${bucket}/${id}?t=${encodeURIComponent(cfg.token)}`;
  } catch {
    return rawUrl;
  }
}

export function rewriteUrlForProxy(rawUrl: string): string | null {
  const cfg = getProxyConfig();
  if (!cfg) return null;
  if (rawUrl.startsWith("liner-local://")) {
    return resolveLocalMediaHttpUrl(rawUrl);
  }
  let parsed: URL;
  try {
    parsed = new URL(rawUrl);
  } catch {
    return null;
  }
  if (parsed.protocol !== "https:" && parsed.protocol !== "http:") return null;
  if (parsed.hostname === "127.0.0.1" && parsed.port === String(cfg.port)) {
    return null;
  }
  if (!shouldProxyHost(parsed.hostname)) return null;
  return `http://127.0.0.1:${cfg.port}/__proxy?url=${encodeURIComponent(parsed.toString())}`;
}

export function installAndroidFetchShim(): void {
  if (installed || !isAndroidApp() || typeof window === "undefined") return;
  const originalFetch = window.fetch.bind(window);

  window.fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
    const cfg = getProxyConfig();
    if (!cfg) return originalFetch(input, init);

    const isRequest = input instanceof Request;
    const rawUrl = isRequest
      ? input.url
      : input instanceof URL
        ? input.toString()
        : String(input);

    const proxiedUrl = rewriteUrlForProxy(rawUrl);
    if (!proxiedUrl) return originalFetch(input, init);

    const headers = new Headers(
      init?.headers ?? (isRequest ? input.headers : undefined),
    );
    headers.set("x-liner-proxy-token", cfg.token);

    if (isRequest && !init) {
      return originalFetch(
        new Request(proxiedUrl, {
          method: input.method,
          headers,
          body:
            input.method === "GET" || input.method === "HEAD"
              ? undefined
              : input.body,
          signal: input.signal,
          redirect: input.redirect,
          mode: "cors",
          credentials: "omit",
        }),
      );
    }

    const method = (
      init?.method ?? (isRequest ? input.method : "GET")
    ).toUpperCase();
    const nextInit: RequestInit = {
      ...init,
      method,
      headers,
      mode: "cors",
      credentials: "omit",
    };
    if (isRequest && nextInit.body === undefined && method !== "GET" && method !== "HEAD") {
      nextInit.body = input.body;
    }
    if (isRequest && !nextInit.signal) {
      nextInit.signal = input.signal;
    }
    return originalFetch(proxiedUrl, nextInit);
  };

  installed = true;
}
