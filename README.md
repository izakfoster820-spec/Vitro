# Vitro

Native Android live shader wallpaper library and studio powered by OpenGL ES 3.0 (`#version 300 es`), Kotlin, and Jetpack Compose.

Vitro imports self-contained `.vtr` shader packages, validates them on-device with line-level GLSL diagnostics, exposes live manifest-driven controls and presets in Studio, and renders the active wallpaper in an isolated `:wallpaper` process.

## Empty-APK Policy

Vitro ships **zero bundled `.vtr` packages** inside debug and release APKs. The Library starts calm and empty with a single Import action. Users import `.vtr` archives via the system document picker (`SAF`) or `VIEW`/`SEND` intents. CI enforces zero `.vtr` entries in both debug and release APKs.

A reference sample package source lives outside the app bundle in [`samples/hello-vitro/`](samples/hello-vitro/).

## Architecture Highlights

- **Process isolation (`:wallpaper`):** `VitroWallpaperService` runs in a dedicated `:wallpaper` process with a minimal lazy `VitroApp` entry point and crash sentinel protection. The UI process owns importing, GL validation, and cleanup.
- **Zero `SharedPreferences`:** Cross-process state uses atomic write-and-rename JSON files under `filesDir/state/` (`settings.json`, `active.json`, `wallpaper_status.json`) paired with package-scoped reload broadcasts. CI enforces zero `SharedPreferences` or `MODE_MULTI_PROCESS` references in `app/src/main`.
- **HDR OpenGL ES 3.0 pipeline:** Single-pass fullscreen triangle rendering into an HDR target format ladder, Dual-Kawase bloom, configurable exposure, and ACES (Hill) or Filmic (Hable) tonemapping with Battery / Balanced / Ultra tiers and a power governor.
- **Strict `.vtr` contract & atomic importer:** Whitelisted ZIP extraction, byte-counted decompression, strict `manifest.json` schema 1 validation (`ignoreUnknownKeys = false`), GLSL source rule checks, offscreen pbuffer compilation/reflection, texture decode budgets, and a 360×640 trial render with automatic `preview.webp` capture.
- **Dark Obsidian Glass UI:** Dark-only monochrome Material 3 + Adaptive Compose interface (`currentWindowAdaptiveInfo()`), Navigation 3, no dynamic color, no blur/Haze, and zero third-party image, color-picker, or DI libraries.
- **Release hardening:** R8 minification and resource shrinking on release builds, explicit Android backup rules including only `presets/` and `state/settings.json`, debug-only log-only `StrictMode` on the main UI process, zero app-authored native libraries (only AndroidX Compose's transitive 16 KB-aligned `libandroidx.graphics.path.so`), and `zipalign -c -P 16 4` verification.

## Requirements

- Android 11+ (`minSdk = 30`), `compileSdk = 36`, `targetSdk = 36`
- OpenGL ES 3.0+ device support
- JDK 21 (Gradle Wrapper `9.6.1`, AGP `9.5.3`, Kotlin `2.5.0`)

## Build & Verify

```bash
# Build debug & release APKs, run JVM unit tests, and run lint
./gradlew assembleDebug assembleRelease testDebugUnitTest lintDebug

# Build and run instrumented tests (requires emulator or device)
./gradlew connectedDebugAndroidTest
```

Release artifacts are produced at `app/build/outputs/apk/release/app-release-unsigned.apk`. Tagged releases (`v*`) run through [`.github/workflows/release.yml`](.github/workflows/release.yml), which verifies tests, lint, empty-APK policy, 16 KB `zipalign`, optional `apksigner` signing via repository secrets (`VITRO_KEYSTORE_B64`, `VITRO_KEY_ALIAS`, `VITRO_KEY_PASSWORD`, `VITRO_STORE_PASSWORD`), and attaches the APK plus `.sha256` checksum to the GitHub Release.

## Documentation

- [`docs/VTR_SPEC.md`](docs/VTR_SPEC.md) — Authoritative `.vtr` package contract (archive layout, `manifest.json` schema 1, canonical `#version 300 es` header, limits, error codes `E100`–`E712` & warnings `W510`/`W711`).
- [`CREATOR_PROMPT.md`](CREATOR_PROMPT.md) — Copy-paste prompt template for generating valid single-pass `.vtr` packages with AI models.
- [`samples/hello-vitro/`](samples/hello-vitro/) — Minimal reference package demonstrating uniforms, params, presets, and HDR bloom.
- [`docs/DEPENDENCIES.md`](docs/DEPENDENCIES.md) — Pinned dependencies and excluded libraries.
- [`docs/LINT_BASELINE.md`](docs/LINT_BASELINE.md) — Triaged non-error lint notices (zero lint errors, zero code warnings).
- [`CHANGELOG.md`](CHANGELOG.md) — Release notes and v1.0.0 QA status.
- [`DESIGN_SPEC.md`](DESIGN_SPEC.md) — Dark Obsidian Glass UI specification.
