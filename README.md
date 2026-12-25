<div align="center">

# Liner Android

**Mobile music streaming player for Android with syllable-synced lyrics, native Media3 playback, and local file-backed audio caching.**

[![Platforms](https://img.shields.io/badge/platform-Android%208.0%2B-3ddc84?style=flat-square&labelColor=0d0d10)](./android) [![Capacitor](https://img.shields.io/badge/Capacitor-7-119eff?style=flat-square&labelColor=0d0d10)](./capacitor.config.ts) [![Media3](https://img.shields.io/badge/Media3-ExoPlayer-7a4dff?style=flat-square&labelColor=0d0d10)](./android/app/src/main/java/com/hkamori/liner/android/player/LinerMediaService.kt) [![License](https://img.shields.io/badge/license-source--available-534dff?style=flat-square&labelColor=0d0d10)](./LICENSE)

[Overview](#overview) • [Architecture](#architecture) • [Getting Started](#getting-started) • [Testing](#testing) • [Building](#building) • [Docs](#docs)

</div>

---

## Overview

Liner Android is a mobile port of the Liner client built with **Capacitor 7**, **Media3 `ExoPlayer`**, and a **Kotlin native bridge**. It connects to the Liner API backend for music catalog, search, synchronized lyrics, and R2/fallback streaming while preserving local caching and background audio playback on Android.

- **Background Playback & Media Session**: Native `MediaSessionService` (`LinerMediaService`) with `ExoPlayer`, `AudioFocus`, noisy-headset auto-pause, lockscreen/notification controls, and native speed & pitch control (`PlaybackParameters`).
- **Loopback Proxy & Header Engine**: Local `127.0.0.1` proxy (`LinerLoopbackProxy` + `LinerHttpClient`) supporting cross-origin requests, `POST` bodies, SSE lyrics streaming, `HTTP 206 Range` responses, and encrypted session persistence (`EncryptedSharedPreferences`).
- **Headless YouTube PoToken Worker**: Lazy background `WebView` worker (`PoTokenWebViewWorker`) for fallback stream resolution and deciphering.
- **File-Backed Audio Cache & Offline Downloads**: Audio payloads stored in app-private storage (`filesDir/audio-cache/`, `saved-tracks/`, `local-tracks/`) with LRU cache management, single-track cache download, and batch playlist/album download to cache.
- **Mobile-Adapted UI**: Bottom navigation bar, touch-friendly mini-player, fullscreen player with `Player` / `Lyrics` tabs, bottom-sheet Speed & Pitch picker, and Android hardware Back navigation.

> [!NOTE]
> Liner Android connects to the official Liner API backend for music catalog, streaming playback, and synchronized lyrics.

---

## Architecture

The web layer follows [Feature-Sliced Design](https://feature-sliced.design): imports only point down the layers (`app` → `widgets` → `features` → `entities` → `shared`).

```
liner-android/
├── android/app/src/main/java/com/hkamori/liner/android/
│   ├── MainActivity.kt                  # Capacitor activity, sync JS bridge, permissions, back handler
│   ├── bridge/LinerSyncJsInterface.kt   # Synchronous startup auth/proxy config bridge
│   ├── net/
│   │   ├── LinerHttpClient.kt           # OkHttp client & outbound header rules
│   │   └── LinerLoopbackProxy.kt        # Localhost HTTP/Range/SSE proxy for WebView & ExoPlayer
│   ├── player/LinerMediaService.kt      # Media3 ExoPlayer + MediaSessionService
│   ├── plugins/                         # Capacitor plugins (Player, Storage, System, PoToken)
│   ├── storage/                         # EncryptedSharedPreferences auth & file-backed media stores
│   └── youtube/PoTokenWebViewWorker.kt  # Lazy headless WebView for PoToken generation
├── src/
│   ├── app/                             # App shell, routes, providers, global styles
│   ├── features/                        # player, lyrics, library, search, collection, settings, …
│   ├── entities/                        # track, playlist, artist, user
│   ├── shared/
│   │   ├── platform/                    # Android runtime detection, fetch shim, Capacitor bridges
│   │   └── storage/                     # File-backed audio cache & IndexedDB index
│   ├── languages/                       # Translations for 11 languages
│   └── main.tsx                         # Entry point (initializes Android shims before React)
├── capacitor.config.ts
├── vite.android.config.ts
└── vite.potoken-android.config.ts
```

---

## Getting Started

### Prerequisites

- **Node.js** `v22+` and **pnpm** `v10+`
- **JDK 21**
- **Android SDK** (`platforms;android-35`, `build-tools;35.0.0`, `platform-tools`)

### Setup

```bash
pnpm install
```

---

## Testing

```bash
# Lint (oxlint)
pnpm lint

# Unit tests (Node 22+ requires disabling experimental webstorage for Vitest)
NODE_OPTIONS=--no-experimental-webstorage pnpm test
```

---

## Building

```bash
# Build PoToken worker + TypeScript check + Vite Android bundle
pnpm android:web

# Build web assets and sync into android/
pnpm android:sync

# Build debug APK (android/app/build/outputs/apk/debug/app-debug.apk)
pnpm android:apk
```

To install the debug APK on a connected Android device or emulator:

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

---

## Docs

- [Storage](./docs/STORAGE.md): where data lives and what "Clear cache" removes
- [Privacy](./docs/PRIVACY.md): data sent off the device
- [Translations](./docs/I18N.md): adding strings, plurals, and languages
- [FAQ](./docs/FAQ.md): common troubleshooting

---

## Special Thanks

- [`@braccato/core`](https://github.com/better-lyrics/braccato) & `@braccato/parsers` — Synced lyrics components and format parsers.
- [Solar Icons](https://solar-icons.com) & [MingCute Icons](https://www.mingcute.com) — Icon collections.
