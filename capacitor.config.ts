import type { CapacitorConfig } from "@capacitor/cli";

const config: CapacitorConfig = {
  appId: "com.hkamori.liner.android",
  appName: "Liner",
  webDir: "dist",
  server: {
    androidScheme: "https",
    cleartext: true,
  },
  android: {
    allowMixedContent: true,
    backgroundColor: "#000000",
    captureInput: false,
    webContentsDebuggingEnabled: true,
  },
};

export default config;
