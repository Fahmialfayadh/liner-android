import { mintWebPoToken } from "../../../electron/youtube/web-minter";
import { getTvSession } from "../../../electron/youtube/tv-session";
import { solveN } from "../../../electron/youtube/n-solver";
import { evalPlayerScript } from "../../../electron/youtube/player-eval";

interface PoTokenNativeBridge {
  fetchInterpreterSync: (url: string) => string;
  onResult: (id: number, valueJson: string, error: string) => void;
  onReady: () => void;
}

declare global {
  interface Window {
    __linerPoTokenBridge?: PoTokenNativeBridge;
    __linerPoTokenRun?: (id: number, method: string, payloadJson: string) => void;
  }
}

async function runMethod(
  method: string,
  payload: Record<string, unknown>,
): Promise<unknown> {
  if (method === "mint") return mintWebPoToken(String(payload.identifier ?? ""));
  if (method === "tv-session") return getTvSession();
  if (method === "solve-n") {
    return solveN(
      String(payload.playerId ?? ""),
      Array.isArray(payload.values) ? payload.values.map(String) : [],
    );
  }
  if (method === "player-eval") {
    const env = (payload.env ?? {}) as Record<string, unknown>;
    return evalPlayerScript(String(payload.script ?? ""), {
      n: String(env.n ?? ""),
      sp: String(env.sp ?? ""),
      sig: String(env.sig ?? ""),
    });
  }
  throw new Error(`unknown worker method ${method}`);
}

window.__linerPoTokenRun = (
  id: number,
  method: string,
  payloadJson: string,
) => {
  void (async () => {
    try {
      const payload = payloadJson
        ? (JSON.parse(payloadJson) as Record<string, unknown>)
        : {};
      const value = await runMethod(method, payload);
      window.__linerPoTokenBridge?.onResult(
        id,
        JSON.stringify(value ?? null),
        "",
      );
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      window.__linerPoTokenBridge?.onResult(id, "", message);
    }
  })();
};

window.__linerPoTokenBridge?.onReady();
