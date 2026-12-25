interface PoTokenNativeBridge {
  fetchInterpreterSync: (url: string) => string;
  onResult: (id: number, valueJson: string, error: string) => void;
  onReady: () => void;
}

declare global {
  interface Window {
    __linerPoTokenBridge?: PoTokenNativeBridge;
  }
}

export const ipcRenderer = {
  async invoke(channel: string, arg?: unknown): Promise<unknown> {
    if (channel === "potoken:interpreter" && typeof arg === "string") {
      const bridge = window.__linerPoTokenBridge;
      if (!bridge) throw new Error("PoToken native bridge unavailable");
      const raw = bridge.fetchInterpreterSync(arg);
      const parsed = JSON.parse(raw) as { ok: boolean; body?: string; error?: string };
      if (!parsed.ok) {
        throw new Error(parsed.error || "interpreter download failed");
      }
      return parsed.body ?? "";
    }
    throw new Error(`Unsupported IPC channel in Android worker: ${channel}`);
  },
};
