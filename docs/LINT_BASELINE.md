# Vitro v1.0 — Lint Baseline

> **Verified with:** `./gradlew lintDebug` (AGP `9.5.3`, Gradle `9.6.1`, Kotlin `2.5.0`, `compileSdk = 36`, `targetSdk = 36`).
> **Summary:** **0 errors**, **0 Kotlin/Java/XML code warnings**, **7 informational / dependency-version notices** (all intentional pins documented in [`docs/DEPENDENCIES.md`](DEPENDENCIES.md)).

## Triage Table

| Severity | Rule ID | Location | Notice | Disposition |
|---|---|---|---|---|
| Info / Note | `OldTargetApi` | `app/build.gradle.kts:14` | `targetSdk = 36` (newer version `37` exists) | Accepted — pinned to `compileSdk = 36` / `targetSdk = 36` per Vitro v1.0 SDK contract. |
| Info / Note | `AndroidGradlePluginVersion` | `gradle/wrapper/gradle-wrapper.properties:3` | Gradle `9.6.1` (newer version `9.9.4` exists) | Accepted — pinned stable Gradle `9.6.1` verified with AGP `9.5.3`. |
| Info / Note | `GradleDependency` | `app/build.gradle.kts:9` | `compileSdk = 36` (newer version `37` exists) | Accepted — pinned per Vitro v1.0 SDK contract; revisit in post-1.0 SDK bump. |
| Info / Note | `GradleDependency` | `gradle/libs.versions.toml:5` | `androidx.compose:compose-bom` `2026.06.01` → `2026.12.00` | Accepted — `2026.08.00`+ requires `compileSdk = 37`. |
| Info / Note | `GradleDependency` | `gradle/libs.versions.toml:8` | `androidx.core:core-ktx` `1.18.0` → `1.20.0` | Accepted — `1.19.x`+ requires `compileSdk = 37`. |
| Info / Note | `GradleDependency` | `gradle/libs.versions.toml:10` | `androidx.lifecycle:lifecycle-runtime-compose` `2.10.0` → `2.11.1` | Accepted — `2.11.x` requires `compileSdk = 37`. |
| Info / Note | `GradleDependency` | `gradle/libs.versions.toml:10` | `androidx.lifecycle:lifecycle-viewmodel-compose` `2.10.0` → `2.11.1` | Accepted — `2.11.x` requires `compileSdk = 37`. |

## Policy

- `lint { abortOnError = true }` remains enabled in `app/build.gradle.kts`.
- Any new lint error or code warning introduced in future changes must be fixed rather than added to this baseline.
- Dependency/SDK upgrade notices above will be cleared together when moving Vitro past `compileSdk = 36` in a future minor release.
