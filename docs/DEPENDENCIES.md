# Vitro v1.0 — Pinned Dependencies

> **Verified on:** 2026-12-21 against Google Maven (`dl.google.com`) and Maven Central (`repo1.maven.org`).
> **SDK contract:** `minSdk = 30`, `compileSdk = 36`, `targetSdk = 36`, JVM Toolchain 21.
> **Explicitly excluded (blueprint §7 guardrails):** image-loading libraries (Coil/Glide), blur/glass libraries (Haze), third-party color pickers, DI frameworks (Hilt/Koin), `navigation-compose` (Navigation 3 only), `material3-adaptive-navigation-suite`, `SharedPreferences`, and web UI libraries.

| Component | Artifact / Plugin | Pinned Version | Compatibility & Rationale | Source |
|---|---|---|---|---|
| Gradle Wrapper | `gradle-9.6.1-bin.zip` | `9.6.1` | Latest stable 9.6.x patch meeting AGP 9.5's Gradle `9.6.0` minimum. | https://docs.gradle.org/9.6.1/release-notes.html |
| Android Gradle Plugin | `com.android.application` | `9.5.3` | Latest stable AGP 9.5.x; built-in Kotlin enabled (`org.jetbrains.kotlin.android` is not applied); requires Build Tools `36.0.0`. | https://developer.android.com/build/releases/agp-9-5-0-release-notes |
| Kotlin Compiler & Plugins | `org.jetbrains.kotlin.plugin.compose`, `org.jetbrains.kotlin.plugin.serialization` | `2.5.0` | Latest stable Kotlin 2.x; satisfies AGP 9.5.3's KGP `>= 2.2.10` constraint cleanly. | https://blog.jetbrains.com/kotlin/2026/12/kotlin-2-5-0-released/ |
| Jetpack Compose BOM | `androidx.compose:compose-bom` | `2026.06.01` | Latest stable Compose BOM compatible with `compileSdk = 36` (`ui` 1.11.4, `foundation` 1.11.4, `material3` 1.4.0 — all `minCompileSdk = 35`). Note: `2026.08.00`+ (`1.12`/`1.13`) requires `compileSdk = 37`/`37.1`, verified via AAR `aar-metadata.properties`. | https://developer.android.com/develop/ui/compose/bom/bom-mapping |
| Material 3 Adaptive | `androidx.compose.material3.adaptive:adaptive` | `1.2.0` (via Compose BOM) | Latest stable `compileSdk = 36`-compatible release (`minCompileSdk = 35`; `1.3.0` requires `37`). Provides `currentWindowAdaptiveInfo()` without `navigation-suite`. | https://developer.android.com/jetpack/androidx/releases/compose-material3-adaptive |
| Navigation 3 | `androidx.navigation3:navigation3-runtime`, `navigation3-ui` | `1.2.2` | Latest stable Navigation 3 (`minCompileSdk = 36`); sole navigation library (no `navigation-compose`). | https://developer.android.com/jetpack/androidx/releases/navigation3 |
| AndroidX Core KTX | `androidx.core:core-ktx` | `1.18.0` | Latest stable release with `minCompileSdk = 36` (`1.19.x`/`1.20.0` require `compileSdk = 37`). | https://developer.android.com/jetpack/androidx/releases/core |
| Activity Compose | `androidx.activity:activity-compose` | `1.13.1` | Latest stable (`minCompileSdk = 36`); provides `enableEdgeToEdge()` and predictive back integration. | https://developer.android.com/jetpack/androidx/releases/activity |
| Lifecycle Compose | `androidx.lifecycle:lifecycle-runtime-compose`, `lifecycle-viewmodel-compose` | `2.10.0` | Latest stable release with `minCompileSdk = 35` (`2.11.x` requires `compileSdk = 37`). | https://developer.android.com/jetpack/androidx/releases/lifecycle |
| Kotlinx Coroutines | `org.jetbrains.kotlinx:kotlinx-coroutines-android`, `kotlinx-coroutines-test` | `1.11.0` | Latest stable coroutines runtime and deterministic test dispatcher. | https://github.com/Kotlin/kotlinx.coroutines/releases |
| Kotlinx Serialization | `org.jetbrains.kotlinx:kotlinx-serialization-json` | `1.13.0` | Latest stable JSON serializer for strict `.vtr` manifests, presets, and atomic state files. | https://github.com/Kotlin/kotlinx.serialization/releases |
| Testing | `junit:junit` (`4.13.2`), `androidx.test:runner` (`1.7.0`), `androidx.test.ext:junit` (`1.3.0`), Compose `ui-test-junit4` / `ui-test-manifest` (from BOM) | pinned | Standard JVM + AndroidX instrumented + Compose UI test stack; no Robolectric. | https://developer.android.com/jetpack/androidx/releases/test |
