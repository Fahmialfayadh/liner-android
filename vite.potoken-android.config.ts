import { defineConfig } from "vite";
import path from "path";

export default defineConfig({
  resolve: {
    alias: {
      electron: path.resolve(
        import.meta.dirname,
        "./src/shared/platform/potokenBotguardElectronShim.ts",
      ),
    },
  },
  build: {
    outDir: "dist-potoken",
    emptyOutDir: true,
    minify: true,
    lib: {
      entry: path.resolve(
        import.meta.dirname,
        "./src/shared/platform/potokenAndroidWorker.ts",
      ),
      name: "LinerPoTokenWorker",
      formats: ["iife"],
      fileName: () => "potoken-worker.js",
    },
    target: "es2022",
  },
});
