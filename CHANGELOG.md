# Changelog

All notable changes to Vitro are documented in this file.

## [1.0.0] — Unreleased (Ready for QA)

First release-ready milestone (`versionName = "1.0.0-alpha01"`, awaiting physical-device QA and `EVENT HORIZON` validation before tagging `v1.0.0`).

### Added
- **Empty-APK live wallpaper app:** Ships zero bundled `.vtr` packages with calm Library empty state and SAF / `VIEW` / `SEND` / `SEND_MULTIPLE` import flows.
- **Process-isolated wallpaper engine (`:wallpaper`):** `VitroWallpaperService` renders in its own process with EGL14 + OpenGL ES 3.0, crash sentinel recovery, and surface/context loss handling.
- **HDR post-processing pipeline:** Single-pass fullscreen triangle rendering into HDR render-target format ladder, Dual-Kawase bloom, configurable exposure, and ACES (Hill) or Filmic (Hable) tonemapping across Battery, Balanced, and Ultra tiers.
- **Strict `.vtr` v1 package contract & atomic importer:** Whitelisted ZIP extraction, streaming byte limits, strict `manifest.json` schema 1 validation (`ignoreUnknownKeys = false`), GLSL source checks, offscreen pbuffer compile/link/reflection, texture decode budgets, validator crash sentinel, 360×640 trial render, automatic vertically flipped `preview.webp` generation, and atomic replace via `.staging/` and `.trash/`.
- **Signals & power governance:** `LockSignal` (`uLockState`, `uUnlockPulse`), recentered gyroscope (`uGyro`), launcher scroll (`uScroll`), and `PowerGovernor` effective quality scaling.
- **Cross-process atomic JSON IPC:** Zero `SharedPreferences` — `settings.json`, `active.json`, and `wallpaper_status.json` written atomically with package-scoped reload broadcasts.
- **Dark Obsidian Glass UI:** Dark-only monochrome Material 3 + Adaptive Compose interface (`currentWindowAdaptiveInfo()`), Navigation 3, Library, Settings, Studio live preview, manifest-driven parameter controls, user presets (including orphaned-preset handling), error diagnostics with source excerpts and Copy report Markdown, and live diagnostics overlay.
- **Hardening & release readiness (Strike 7):**
  - R8 minification and resource shrinking enabled for `release` builds with verified manifest and `kotlinx.serialization` preservation.
  - Explicit Android backup rules (`backup_rules.xml` for API 30, `data_extraction_rules.xml` for API 31+) including only `filesDir/presets/` and `filesDir/state/settings.json`.
  - Debug-only log-only `StrictMode` on the main UI process (`isMainProcess && BuildConfig.DEBUG`).
  - CI checks covering `assembleRelease`, zero `.vtr` in debug and release APKs, zero unexpected `.so` libraries in release APK (only Compose's transitive 16 KB-aligned `libandroidx.graphics.path.so`, verified via `zipalign -c -P 16 4`), and zero `SharedPreferences` usages in `app/src/main`.
  - Tag-triggered and manual release workflow (`.github/workflows/release.yml`) with `zipalign -c -P 16 4`, optional `apksigner` signing, SHA-256 checksums, and GitHub Release publishing.
  - Creator documentation: `README.md`, `docs/VTR_SPEC.md`, `CREATOR_PROMPT.md`, and `docs/LINT_BASELINE.md`.
