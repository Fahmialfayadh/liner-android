import { useEffect, useState } from "react";

export interface LinerNativeSyncBridge {
  getProxyConfigSync: () => string;
  getAuthSessionSync: () => string;
  getYoutubeAuthSessionSync: () => string;
  getAppVersionSync: () => string;
  getDeviceModelSync: () => string;
  setEdgeKeySync: (key: string) => void;
  takePendingDeeplinkSync: () => string;
  resolveLocalMediaUrlSync: (rawUrl: string) => string;
}

declare global {
  interface Window {
    __linerNativeSync?: LinerNativeSyncBridge;
  }
}

export function isAndroidApp(): boolean {
  if (typeof window === "undefined") return false;
  return Boolean(window.__linerNativeSync);
}

const MOBILE_QUERY = "(max-width: 767px)";

export function useIsMobileShell(): boolean {
  const [isMobile, setIsMobile] = useState(() => {
    if (typeof window === "undefined") return false;
    if (isAndroidApp()) return true;
    return window.matchMedia?.(MOBILE_QUERY).matches ?? false;
  });

  useEffect(() => {
    if (typeof window === "undefined" || isAndroidApp()) {
      setIsMobile(isAndroidApp());
      return;
    }
    const mq = window.matchMedia(MOBILE_QUERY);
    const update = () => setIsMobile(mq.matches);
    update();
    mq.addEventListener("change", update);
    return () => mq.removeEventListener("change", update);
  }, []);

  return isMobile;
}
