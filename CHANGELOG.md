# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- Native Media3 10-band peaking equalizer and stereo Schroeder reverb audio processor (`#7`).
- Android battery optimization status check and system exemption shortcut in Settings -> Playback (`#10`).
- GitHub Actions CI workflow (lint, unit tests, Android web bundle) and automated APK release publishing (`#7`).

### Changed

- Isolated `LinerMediaService` in a dedicated `:playback` process (`stopWithTask="false"`) controlled over Media3 `MediaController` IPC so background playback stays independent of WebView memory pressure (`#10`).
- Deferred heavy UI bundles (`KawarpWrapper`, `GlobalTooltip`) and gated background lyrics sync intervals when `document.hidden` to reduce idle WebView usage (`#10`).

### Fixed

- Fixed background playback and queue stalling with the screen off by staging up to 10 upcoming tracks incrementally in `ExoPlayer`, removing single-track `preloadTrack` overwrites, syncing `repeat === "one"` natively, and adding unrecovered stream error fallback (`#10`).
- Fixed unresponsive timeline slider, transport controls, and cold-reload desync on resume by hosting auth and proxy stores in `LinerApplication`, reattaching from authoritative `MediaController` state (`playWhenReady`, `upcomingCount`, `playbackState`), resetting stale duration on native `trackchange`, and preserving `ExoPlayer` volume on pause (`#10`).
- Fixed Media3 foreground session registration on Android and removed local pnpm store configuration from CI workflows.

## [0.1.0] - 2026-12-25

### Added

- Initial Android port built with Capacitor 7, Media3 `ExoPlayer` foreground playback, local `127.0.0.1` loopback proxy, encrypted auth session storage, and headless YouTube PoToken worker.
- File-backed audio cache with single-track, playlist, and album download-to-cache support.
- Mobile-adapted navigation, mini-player, fullscreen player with synced lyrics tab, speed/pitch controls, and settings UI.

[Unreleased]: https://github.com/Fahmialfayadh/liner-android/compare/v0.1.0...HEAD
[0.1.0]: https://github.com/Fahmialfayadh/liner-android/releases/tag/v0.1.0
