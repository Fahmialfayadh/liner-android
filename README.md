<div align="center">

# Liner Android

**Android port of [Liner](https://github.com/tryliner/desktop) with syllable-synced lyrics, native Media3 playback, audio effects, and local file-backed caching.**

[![CI](https://img.shields.io/github/actions/workflow/status/Fahmialfayadh/liner-android/ci.yml?branch=main&style=flat-square&label=CI&labelColor=0d0d10&logo=githubactions&logoColor=white)](https://github.com/Fahmialfayadh/liner-android/actions/workflows/ci.yml) [![Release](https://img.shields.io/github/v/release/Fahmialfayadh/liner-android?style=flat-square&label=APK%20Release&labelColor=0d0d10&color=3ddc84)](https://github.com/Fahmialfayadh/liner-android/releases/latest) [![Platforms](https://img.shields.io/badge/platform-Android%208.0%2B-3ddc84?style=flat-square&labelColor=0d0d10)](./android) [![Capacitor](https://img.shields.io/badge/Capacitor-7-119eff?style=flat-square&labelColor=0d0d10)](./capacitor.config.ts) [![Media3](https://img.shields.io/badge/Media3-ExoPlayer-7a4dff?style=flat-square&labelColor=0d0d10)](./android/app/src/main/java/com/hkamori/liner/android/player/LinerMediaService.kt) [![License](https://img.shields.io/badge/license-source--available-534dff?style=flat-square&labelColor=0d0d10)](./LICENSE)

[Download APK](#download-apk) • [Overview](#overview) • [Architecture](#architecture) • [Building from Source](#building-from-source) • [Docs](#docs)

</div>

---

## Download APK

You do not need to clone this repository to use the app:

1. Open [Releases](https://github.com/Fahmialfayadh/liner-android/releases/latest) (or the latest run in [Actions](https://github.com/Fahmialfayadh/liner-android/actions/workflows/release.yml)) and download `liner-android.apk`.
2. Open the `.apk` file on your Android device (Android 8.0+) and allow installation from your browser or file manager if prompted.

---

## Overview

Liner Android is an unofficial mobile adaptation of [`tryliner/desktop`](https://github.com/tryliner/desktop), built with **Capacitor 7**, **Media3 `ExoPlayer`**, and a **Kotlin native bridge**. It connects to the official Liner API backend for music catalog, search, synchronized lyrics, and R2/fallback streaming while preserving local caching and background playback on Android.

- **Background Playback & Media Session**: Native `MediaSessionService` (`LinerMediaService`) with `ExoPlayer`, `AudioFocus`, noisy-headset auto-pause, lockscreen/notification controls, and native speed & pitch control (`PlaybackParameters`).
- **Native Equalizer & Reverb**: Custom Media3 `BaseAudioProcessor` (`LinerAudioEffectsProcessor`) providing a 10-band peaking equalizer with anti-clipping preamp and stereo Schroeder reverb, bypassed automatically when inactive.
- **Loopback Proxy & Header Engine**: Local `127.0.0.1` proxy (`LinerLoopbackProxy` + `LinerHttpClient`) supporting cross-origin requests, `POST` bodies, SSE lyrics streaming, `HTTP 206 Range` responses, and encrypted session persistence (`EncryptedSharedPreferences`).
- **Headless YouTube PoToken Worker**: Lazy background `WebView` worker (`PoTokenWebViewWorker`) for fallback stream resolution and deciphering.
- **File-Backed Audio Cache & Offline Downloads**: Audio payloads stored in app-private storage (`filesDir/audio-cache/`, `saved-tracks/`, `local-tracks/`) with LRU cache management, single-track cache download, and batch playlist/album download to cache.
- **Mobile-Adapted UI**: Bottom navigation bar, touch-friendly mini-player, fullscreen player with `Player` / `Lyrics` tabs, bottom-sheet Speed & Pitch and Equalizer pickers, and Android hardware Back navigation.

> [!NOTE]
> Liner Android connects to the official Liner API backend for music catalog, streaming playback, and synchronized lyrics. Desktop-only features from `tryliner/desktop` (such as Electron overlay windows, Discord Rich Presence, and local stem separation) are not included in this mobile port.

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
│   ├── player/
│   │   ├── LinerAudioEffectsProcessor.kt # Media3 10-band EQ & stereo reverb AudioProcessor
│   │   └── LinerMediaService.kt         # Media3 ExoPlayer + MediaSessionService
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

## Building from Source

### Prerequisites

- **Node.js** `v22+` and **pnpm** `v10+`
- **JDK 21**
- **Android SDK** (`platforms;android-35`, `build-tools;35.0.0`, `platform-tools`)

### Setup & Build

```bash
pnpm install

# Lint & unit tests
pnpm lint
NODE_OPTIONS=--no-experimental-webstorage pnpm test

# Build web assets, sync Capacitor, and assemble debug APK
pnpm android:apk
```

The generated APK is written to `android/app/build/outputs/apk/debug/app-debug.apk`. To install it on a connected device:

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

## Attribution & License

- Adapted from [`tryliner/desktop`](https://github.com/tryliner/desktop) under the terms of [LICENSE](./LICENSE).
- [`@braccato/core`](https://github.com/better-lyrics/braccato) & `@braccato/parsers` — Synced lyrics components and format parsers.
- [Solar Icons](https://solar-icons.com) & [MingCute Icons](https://www.mingcute.com) — Icon collections.
