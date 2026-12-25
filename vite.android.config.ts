import { defineConfig, type Plugin } from "vite";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";
import icons from "unplugin-icons/vite";
import path from "path";
import pkg from "./package.json" with { type: "json" };

function androidCspPlugin(): Plugin {
  const csp = [
    "default-src 'self'",
    "script-src 'self' 'wasm-unsafe-eval'",
    "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com",
    "font-src 'self' data: https://fonts.gstatic.com",
    "img-src 'self' * http: https: http://127.0.0.1:* data: blob: liner-local:",
    "media-src 'self' * http: https: http://127.0.0.1:* data: blob: liner-local:",
    "connect-src 'self' * http: https: http://127.0.0.1:* ws: wss: data: blob: liner-local:",
    "frame-src https://*.tryliner.fun https://*.liner.wtf",
    "worker-src 'self' blob:",
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'none'",
  ].join("; ");

  return {
    name: "liner-android-csp",
    transformIndexHtml() {
      return [
        {
          tag: "meta",
          attrs: {
            "http-equiv": "Content-Security-Policy",
            content: csp,
          },
          injectTo: "head-prepend",
        },
      ];
    },
  };
}

export default defineConfig({
  base: "./",
  define: {
    __APP_VERSION__: JSON.stringify(pkg.version),
    __LINER_ANDROID__: JSON.stringify(true),
  },
  plugins: [
    react(),
    tailwindcss(),
    icons({ compiler: "jsx", jsx: "react" }),
    androidCspPlugin(),
  ],
  clearScreen: false,
  resolve: {
    alias: {
      "@": path.resolve(import.meta.dirname, "./src"),
      "next/navigation": path.resolve(
        import.meta.dirname,
        "./src/lib/navigation.tsx",
      ),
      "next/link": path.resolve(
        import.meta.dirname,
        "./src/lib/navigation.tsx",
      ),
      "next/image": path.resolve(
        import.meta.dirname,
        "./src/components/ui/AppImage.tsx",
      ),
    },
  },
  build: {
    outDir: "dist",
    emptyOutDir: true,
    chunkSizeWarningLimit: 2048,
    target: "es2022",
  },
});
