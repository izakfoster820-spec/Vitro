# Vitro v1.0 — Technical Audit & Architecture Blueprint

> **Audience:** the autonomous coding agent that builds Vitro, and the product owner who approves it.
> **Input:** `Vitro v1.0 — Product & Technical Specification` (the "Spec") + locked product-owner decisions.
> **Repository:** `izakfoster820-spec/Vitro` (branch `main`, initialized from `ag-starter`).
> **Application ID / Namespace:** `com.izakfoster.vitro`.
> **Status:** Approved Blueprint (5 review patches verified & applied). Every **Resolution** below overrides the Spec where they conflict.
> **Date of platform facts:** December 2026 (Kotlin 2.5.0, AGP 9.x, Compose 1.13, Play requires `targetSdk = 36`).

---

## Locked Decisions

| # | Decision | Locked Value |
|---|---|---|
| 1 | **Application ID / Namespace** | `com.izakfoster.vitro` |
| 2 | **Wallpaper Process & Sync** | Isolated `:wallpaper` process. Cross-process sync via **atomic JSON file writes** (`tmp` + `fsync` + atomic `rename`) + **explicit package-scoped reload broadcast** (`com.izakfoster.vitro.action.RELOAD_CONFIG`) with `FileObserver` + gate-open backstop. **Strictly no `SharedPreferences` (never `MODE_MULTI_PROCESS`).** |
| 3 | **Strict `.vtr` Shader Contract** | Author-declared uniforms (`#version 300 es`, no injection → exact line numbers), strict prefixes (`u*` engine, `p*` params, `t*` textures), optional `preview.webp` (auto-generated at import if absent), strict `manifest.json` (`"schema": 1`, unknown keys rejected). |
| 4 | **Black Hole (`EVENT HORIZON`) Package** | Confirmed **strictly single-pass**, **no frame history**, and **2D equirectangular skybox** (no cubemap). Existing local web prototype will be ported strictly to this v1.0 contract. |
| 5 | **Android SDK Targets** | `minSdk = 30` (Android 11), `compileSdk = 36`, `targetSdk = 36` (Android 16 — satisfies Play's Aug 31, 2026 requirement while covering Android 11–16). |

---

## Contents

- [Stage 1: Technical audit](#stage-1--technical-audit)
- [Stage 2: Architecture blueprint](#stage-2--architecture-blueprint)
  - [1. System architecture, repo conventions & package structure](#1-system-architecture-repo-conventions--package-structure)
  - [2. The `.vtr` package contract](#2-the-vtr-package-contract)
  - [3. Render pipeline specification](#3-render-pipeline-specification)
  - [4. Signals: lock, motion, power](#4-signals-lock-motion-power)
  - [5. Studio preview vs. system wallpaper sync](#5-studio-preview-vs-system-wallpaper-sync)
  - [6. Diagnostics & error handling](#6-diagnostics--error-handling)
  - [7. UI direction guardrails](#7-ui-direction-guardrails)
- [Stage 3: Strike-based execution roadmap](#stage-3--strike-based-execution-roadmap)

---

# Stage 1 — Technical Audit

Severity: 🔴 **Critical** (ships broken or bricks the wallpaper) · 🟠 **High** (visible defect on many devices) · 🟡 **Medium** (spec gap or ambiguity).

## A. `WallpaperService` + `EGL14` lifecycle

| # | Finding | Sev | Resolution adopted |
|---|---|---|---|
| A1 | **The system reverts crashing wallpapers.** AOSP `WallpaperManagerService` treats a wallpaper process that dies soon after binding (`MIN_WALLPAPER_CRASH_TIME`, 10 s) as broken and **resets the user to the default wallpaper**. The Spec puts untrusted-shader compilation, Studio, and the live wallpaper in one process. One driver segfault in Studio or the importer takes the live wallpaper down with it, and a package that crashes at load puts the wallpaper in a crash→revert loop. | 🔴 | (1) The `WallpaperService` runs in a **separate `:wallpaper` process** *(Locked Decision #2)*. Untrusted, unvalidated GLSL is never compiled there. (2) The render loop **never throws**: every frame runs inside `try/catch(Throwable)` and falls back to a built-in **Safe renderer**. (3) A **crash sentinel** file is written before a package's first frames and cleared after 3 s of healthy rendering. If the sentinel is found on engine start, that package is skipped and Safe mode is used. See §3.8. |
| A2 | **Surface teardown has to be synchronous.** `Engine.onSurfaceDestroyed()` must not return until the render thread has stopped using the `EGLSurface`, or the driver writes into a freed `ANativeWindow` (native crash, see A1). `onSurfaceRedrawNeeded()` expects a finished frame before it returns; otherwise you get black or stale wallpaper during app-launch and unlock transitions. | 🔴 | `RenderThread.detachSurfaceBlocking()` and `RenderThread.drawFrameBlocking(timeout = 250 ms)` are called from those callbacks (§3.1). |
| A3 | **More than one engine can exist at a time.** The system preview (`isPreview() == true`) runs next to the live engine. On API 34+ the lock and home screens can run separate engines (`getWallpaperFlags()`). The Spec assumes a single renderer. | 🟠 | One `RenderThread` + EGL context **per engine**. This is the simplest correct model with no cross-thread GL sharing. The preview engine is capped at the Balanced tier. All engines read the same active config. |
| A4 | **Visibility isn't reliable on some OEMs.** On some skins `onVisibilityChanged(false)` doesn't fire on screen-off, which breaks the "0% GPU" goal. | 🟠 | Render gate = `visible && interactive && surfaceValid`. `interactive` comes from `ACTION_SCREEN_ON/OFF` plus `PowerManager.isInteractive` at gate changes. |
| A5 | **The system picker gets around the empty-state flow.** A user can choose Vitro from *Settings → Wallpaper → Live wallpapers* with zero packages installed. The Library empty state never shows. | 🟠 | The engine has a built-in **Safe renderer**: a quiet obsidian gradient. It is engine chrome, not a bundled wallpaper, so the empty-APK policy still holds. The wallpaper XML declares `android:settingsActivity` → Vitro Library. |
| A6 | **`targetSdk = 35` is out of date.** Since **31 Aug 2026**, Google Play requires new apps and updates to target **API 36**. | 🟡 | `compileSdk = 36`, `targetSdk = 36`, `minSdk = 30`. What API 36 brings (mandatory edge-to-edge, predictive back on by default, orientation/resizability locks ignored on ≥ 600 dp screens) is already required by the Spec's adaptive UI. |
| A7 | **Direct Boot.** Packages live in credential-encrypted `filesDir`, which can't be read before the first unlock after a reboot. | 🟡 | The service is **not** `directBootAware`. Known limitation: the first lock screen after a reboot shows the system default, and no unlock pulse plays on that first unlock. |
| A8 | **`WallpaperColors` is missing from the Spec.** Without `onComputeColors()`, Material You theming and status-bar contrast hints are wrong. | 🟡 | `onComputeColors()` returns `WallpaperColors.fromBitmap(preview)`, and `notifyColorsChanged()` is called on package change. This is a few lines of code. |
| A9 | **Context loss.** It's rare, but it happens after GPU resets, including resets caused by heavy shaders. The Spec says nothing about recovery. | 🟠 | Full recovery path with a retry budget (§3.7). |
| A10 | **Multi-process `Application.onCreate()` runs in BOTH processes.** Running importer staging cleanup unconditionally in `Application.onCreate()` lets a `:wallpaper` restart delete an active `.staging/<uuid>/` directory mid-import. | 🟠 | `VitroApp.onCreate()` stays lazy and process-aware. `PackageStore.startupCleanup()` runs **only** in the default UI process (`Application.getProcessName() == packageName`), never in `:wallpaper` (§1.1, §2.5). |

## B. Graphics: GLES version, HDR, bloom, tiers

| # | Finding | Sev | Resolution adopted |
|---|---|---|---|
| B1 | **"GLES 3.2 with fallback to 3.0" is a false choice.** Packages are `#version 300 es`, so no 3.2 feature is ever used. The engine's only real need is a **color-renderable half-float target**, which still requires `EXT_color_buffer_float` (or `EXT_color_buffer_half_float` for `RGBA16F`) even on ES 3.2 (not core in ES 3.2 Table 8.10). | 🟡 | **ES 3.0 is the baseline** (`<uses-feature android:glEsVersion="0x00030000" required="true"/>`). Request an ES 3 context. Choose the HDR format by **capability + runtime FBO probe** (§3.3): `RGBA16F → R11F_G11F_B10F → RGBA8 (LDR fallback)`. |
| B2 | **"sRGB output to the EGLSurface"** depends on `EGL_KHR_gl_colorspace`, which is unevenly supported on wallpaper surfaces. | 🟠 | Plain RGBA8888/RGBX window surface. Linear→sRGB encoding and **dithering** happen in the composite shader. Output is the same on every GPU, and gradients don't band (critical for space scenes). |
| B3 | **"Balanced = 45–60 FPS" isn't defined, and fixed caps judder.** A 60 FPS cap on a 90 Hz panel paces 1-2-1-2. A 45 FPS cap on 120 Hz does too. | 🟠 | **Divisor pacing:** effective FPS = the largest `refreshRate / n` that is ≤ the tier cap. A 60 cap gives 60 on 60/120 Hz, 45 on 90 Hz, and 48 on 144 Hz. This is where the Spec's "45–60" actually comes from. Add `Surface.setFrameRate()` as a hint (API 30 = minSdk) and don't depend on it. |
| B4 | **The Spec overestimates bloom cost.** Dual-Kawase running on ≤ ½-res mips costs less than one full-res read. The **scene pass** (raymarching) is almost all of the cost. Also, "55% scale" applies per axis, so it's **~30% of the pixels**. That is the real battery lever. | 🟡 | Tier table in §3.4. All tiers start bloom at **½-res** (avoiding direct 1×→¼× starfield/photon-ring firefly aliasing and sharing one prefilter path), scaling mip depth by tier (`3 / 5 / 6` levels = `5 / 9 / 11` passes). |
| B5 | **NaN/Inf poisoning.** One NaN pixel from a package gets spread by Kawase into a black blob that covers the screen. AI-written shaders produce NaNs often (`pow(neg, x)`, `normalize(0)`). | 🟠 | Bloom prefilter sanitizes: `isnan/isinf → 0`, clamp to `[0, 64]`. The composite also clamps the scene sample. |
| B6 | **`uTime` loses float32 precision.** At 86 400 s, float32 resolution is about 7.8 ms, roughly half a frame, so animation jitters. | 🟡 | `uTime` counts **visible** seconds. It wraps to 0 **only at an invisibility boundary** once ≥ 3600 s, so the user never sees the jump. Hard wrap at 14 400 s as a backstop. |
| B7 | **Thermal is a blind spot.** A black-hole raymarch running Ultra at 60 FPS on a home screen will throttle the SoC. Only battery is covered. | 🟠 | `PowerGovernor` also watches `PowerManager` thermal status. `MODERATE` drops one tier below the user tier. `SEVERE` or higher forces Battery. |
| B8 | **"Ultra = 100%" on 1440p panels** means 4.5 MP of raymarching at 60 FPS, which no phone sustains. | 🟡 | The scene buffer's **short edge is capped at 1440 px** on every tier. Composite always renders at native resolution. |
| B9 | **Tile-based GPU bandwidth (Mali/Adreno/Xclipse).** | 🟡 | No depth/stencil, no MSAA, fullscreen **triangle** (no VBO). `glInvalidateFramebuffer` on every FBO that is fully overwritten. No `glReadPixels` or `glFinish` on the frame path. |
| B10 | **Memory while invisible.** An RGBA16F scene buffer is 8 B/px. With bloom chain and textures, several engines (A3) add up to 100+ MB. | 🟡 | Keep the EGL context and programs while invisible so unlock can draw instantly. **Free FBOs on `onTrimMemory(≥ TRIM_MEMORY_BACKGROUND)`** and reallocate lazily. |

## C. Unlock signals (`uLockState`, `uUnlockPulse`)

| # | Finding | Sev | Resolution adopted |
|---|---|---|---|
| C1 | **The wallpaper is often not visible on the lock screen.** Many OEM skins use their own static lock-screen wallpaper, or allow third-party live wallpapers only on the home screen. If the pulse starts at `ACTION_USER_PRESENT`, it's half over, or finished, by the time the home screen shows. | 🔴 | The pulse is **armed** by `USER_PRESENT` and **fires on the first visible frame** within 3 s of it. If the wallpaper is already visible (it is shown on the keyguard), it fires right away. If the user unlocks straight into an app, the arm expires and `uLockState` snaps to 1 with no pulse. See §4.1. |
| C2 | **`KeyguardManager` is a poll, not an event.** `USER_PRESENT` and `SCREEN_ON/OFF` can't be registered in the manifest (API 26+). | 🟠 | Register them dynamically **once in `VitroWallpaperService.onCreate`** and send them to engines. `isKeyguardLocked()` is polled only at gate transitions, never per frame (it's a binder call). |
| C3 | **Duplicate or missed broadcasts** (Smart Lock, face unlock, OEM double-sends). Frame drops stretch animations that are driven per frame. | 🟠 | Pure `LockSignal` state machine with a 2 s debounce. Uniform values are **computed from monotonic timestamps**, not accumulated per frame, so a dropped frame never changes the curve. |
| C4 | **Choreography can't be tested.** Creators have no way to see their unlock transition except by locking the phone. | 🟡 | Studio gets a single **"Simulate unlock"** action that drives the same state machine. |

## D. Gyroscope + launcher scroll

| # | Finding | Sev | Resolution adopted |
|---|---|---|---|
| D1 | **Integrating the raw gyroscope drifts.** | 🟠 | Use `TYPE_GAME_ROTATION_VECTOR` (gyro and accelerometer fused by the OS, no magnetometer jumps). Compare against a reference quaternion that **slerps toward the current orientation** (τ = 3 s). That is the gentle auto-recentering. Fallbacks: `ROTATION_VECTOR` → accelerometer tilt → `uGyro = 0`. Remap for display rotation. |
| D2 | **`onOffsetsChanged` is unreliable.** Several popular launchers send a constant offset or none at all. It means nothing in preview mode. | 🟡 | `uScroll` defaults to **0.5**. It's live only after the launcher sends a real `xOffsetStep > 0` change. Settings toggle "Launcher scroll" forces 0.5 when off. |
| D3 | **"Fusion" in the engine conflicts with the Spec's own choreography rule.** | 🟡 | The **engine does not fuse.** `uGyro` and `uScroll` are separate, normalized uniforms, and the package composes its own camera. This matches the Spec's unlock rule ("the engine never hardcodes camera moves"). |
| D4 | **Framing, zoom and tilt** appear in the Spec's out-of-scope section as "configured inside Studio", but **no uniform carries them**. | 🟡 | They are **package params** (for example `pCamDistance`, `pTilt`). The engine has no framing transform, because a 2D transform can't reframe a raymarched 3D scene. |

## E. `.vtr` import, security, sandboxing, Scoped Storage

| # | Finding | Sev | Resolution adopted |
|---|---|---|---|
| E1 | **A clean `glCompileShader` doesn't make a shader safe to run.** Shaders that compile can hang the GPU (unbounded loops, 500-step raymarches), trigger the driver watchdog and context loss, or crash the vendor compiler. **No real GL sandbox exists on Android.** | 🔴 | Defense in depth: (1) compile, link and reflect in the **UI process** on an off-screen pbuffer context, with a **validator sentinel**. (2) A **trial render**, starting small, that measures frame time and generates the thumbnail. (3) Process isolation (A1). (4) A runtime **watchdog** (§3.8). |
| E2 | **ZIP threats are under-specified.** The Spec names zip-slip and size only. Duplicate entries ("zip confusion"), lying header sizes, entry-count bombs, symlink-like names, and backslash paths are missing. | 🔴 | Copy the stream to staging (with a cap), then open with `java.util.zip.ZipFile`, whose central directory is authoritative. Strict path whitelist, **reject duplicates**, count real bytes while streaming. Limits in §2.4. |
| E3 | **Image decompression bombs.** A 50 KB PNG can declare 30 000 × 30 000 px. | 🟠 | Decode bounds first (`inJustDecodeBounds`). Enforce max dimension and the total decoded-memory budget **before** the full decode. |
| E4 | **"Open with Vitro" by file extension doesn't work.** Browsers, file managers and messengers send opaque `content://` URIs without extensions, so `pathPattern=".*\\.vtr"` never matches. | 🟠 | Intent filters for `VIEW` and `SEND` with MIME `application/zip`, `application/x-zip-compressed`, `application/octet-stream`, `application/vnd.vitro.package`. **Sniff** the content (ZIP magic + `manifest.json`) and give a friendly error for anything else. Copy the URI's bytes **right away** in the receiving Activity, because the grant ends with it. |
| E5 | **Filtering the SAF picker by MIME hides `.vtr` files**, which usually show up as `octet-stream`. | 🟡 | `ACTION_OPEN_DOCUMENT`, `type = "*/*"`, `EXTRA_ALLOW_MULTIPLE`. No storage permissions at all. Export via `ACTION_CREATE_DOCUMENT`. |
| E6 | **Package identity is undefined.** Collisions, updates, and deleting the active package aren't covered. AI-made packages will collide ("blackhole"). | 🟠 | `id` is required and charset-restricted. If the same `id` is already installed, show a replace dialog with name and version for both. The swap is atomic (§2.5). Deleting the active package needs confirmation; afterwards the wallpaper falls back to Safe. Presets that point to a missing package show as "orphaned" and can be deleted. |
| E7 | **Validation depends on the device and driver.** Mali rejects GLSL that Adreno accepts, and a driver OTA can break an installed package. | 🟠 | Packages are **compiled again at every load** (no program-binary cache in v1). A load failure → keep the previous program (or Safe) and report status to the UI (§5.4). **`#extension` directives are banned** for portability. |

## F. Contract sufficiency (Black Hole + AI/community packages)

| # | Finding | Sev | Resolution adopted |
|---|---|---|---|
| F1 | **"Engine injects uniforms" makes `scene.frag` invalid as a standalone file** (it won't pass `glslangValidator` or an AI linter), and it shifts compiler line numbers. | 🟠 | **The author declares, the engine verifies** *(Locked Decision #3)*. `scene.frag` is a complete, valid GLSL ES 3.00 file. After linking, the engine **reflects** the active uniforms and rejects wrong types or undeclared names. Line numbers in compiler logs then point at the author's file. |
| F2 | **A required `preview.webp` can't be met by AI generators**, which output text, not images. | 🟠 | `preview.webp` is **optional** *(Locked Decision #3)*. If it's missing, the trial render produces one (§2.5). |
| F3 | **Textures make AI packages impossible.** | 🟡 | Textures are optional. The creator guide (docs only) recommends procedural noise for AI-made packages. |
| F4 | **Color spaces are undefined** for `color` params and textures. Without that, the same package looks different from one implementation to the next. | 🟠 | `color` params are written as sRGB hex and **uploaded as linear `vec3`**. Each texture declares `colorSpace: srgb \| linear`, decoded unpremultiplied and uploaded via explicit `GLES30.glTexImage2D` sized formats (`GL_SRGB8_ALPHA8` for `srgb`, `GL_RGBA8` for `linear`; never `GLUtils.texImage2D`) (§3.5). |
| F5 | **The manifest has no versioning and isn't strict.** A typo such as `"defualt"` fails silently, and AI output drifts. | 🟠 | `"schema": 1`. **Unknown keys are rejected** within a schema version *(Locked Decision #3)*. A newer `schema` → "Requires a newer Vitro". |
| F6 | **The preset schema** (`uniformOverrides` only) leaves out post settings, and storing enums by index breaks when options are reordered. | 🟡 | Presets also store `post`. Enum values are stored by **label**. Unknown keys are dropped and out-of-range values are clamped when values are resolved (§2.7). |
| F7 | **Black Hole (`EVENT HORIZON`) porting constraints.** No multi-pass, no history buffer, no cubemaps. | 🟡 | **Confirmed single-pass, no frame history, 2D equirectangular skybox** *(Locked Decision #4)*. Contract stays strictly `sampler2D`. The creator guide (`docs/VTR_SPEC.md` & `CREATOR_PROMPT.md`) notes the equirectangular `atan` seam with mipmaps (use `textureGrad`/`textureLod`). |
| F8 | **Engine uniform names and future param names can collide.** | 🟡 | Namespaces *(Locked Decision #3)*: engine = `u*`, package params = `p*`, textures = `t*`. A regex enforces them. |

## G. Product and UX contradictions

| # | Finding | Resolution adopted |
|---|---|---|
| G1 | "Studio live edits propagate to the active wallpaper." While Studio is open full-screen, the wallpaper is **invisible and paused**, so streaming live edits to it does nothing. | **Commit on Apply.** Studio renders its own preview. **Set as Wallpaper** writes one atomic config and dispatches `ACTION_RELOAD_CONFIG` (§5). |
| G2 | "Glass surfaces" over a live GL preview. Compose can't blur `SurfaceView` content behind a composable (`RenderEffect` is also API 31 > minSdk 30). | Glass = translucent tint + hairline border + subtle grain. **No backdrop blur and no Haze-style dependency in v1.** |
| G3 | The Studio FPS counter measures the **in-app preview**, not the wallpaper process. | Label it "Preview FPS". The wallpaper's health shows up as status (§5.4). |
| G4 | **Setting the wallpaper programmatically is impossible** for third-party apps (`SET_WALLPAPER_COMPONENT` is privileged). | If Vitro is already the active live wallpaper (`WallpaperManager.getWallpaperInfo()`), *Set as Wallpaper* writes `active.json` + broadcasts reload with no system UI. Otherwise launch `ACTION_CHANGE_LIVE_WALLPAPER`, falling back to `ACTION_LIVE_WALLPAPER_CHOOSER`. |
| G5 | "No home-screen touch." | `setTouchEventsEnabled(false)` explicitly (saves input dispatch). |

---

# Stage 2 — Architecture Blueprint

## 1. System architecture, repo conventions & package structure

### 1.1 Process model

```mermaid
flowchart LR
  subgraph UI["Process: com.izakfoster.vitro (default)"]
    A[MainActivity / Compose UI] --> VM[ViewModels]
    VM --> REPO[Stores: Packages / Presets / Settings / ActiveConfig]
    VM --> IMP[PackageImporter + GlValidator]
    VM --> SP[Studio RenderThread]
  end
  subgraph WP["Process: com.izakfoster.vitro:wallpaper"]
    S[VitroWallpaperService] --> E1[VitroEngine live]
    S --> E2[VitroEngine preview]
    E1 --> RT1[RenderThread]
    E2 --> RT2[RenderThread]
    S --> SIG[SystemSignals: screen/user-present/battery/thermal]
    S --> CS[ConfigSync: RELOAD_CONFIG receiver + FileObserver]
  end
  REPO -- "1. atomic JSON in filesDir/state\n2. explicit ACTION_RELOAD_CONFIG broadcast" --> CS
  WP -- "1. atomic state/wallpaper_status.json\n2. explicit ACTION_STATUS_UPDATED broadcast" --> REPO
```

**Rules**
- Both processes run **the same classes** from one APK. They share **atomic JSON files** under `filesDir/state/` paired with **explicit package-scoped internal broadcasts** (`Intent.setPackage(packageName)`, `RECEIVER_NOT_EXPORTED`). **No `SharedPreferences` (and NEVER `MODE_MULTI_PROCESS`), no AIDL, no bound IPC, no ContentProvider.**
- `VitroApp.onCreate()` stays minimal and lazy. Any importer cleanup (`PackageStore.startupCleanup()`) runs **only** in the default UI process (`Application.getProcessName() == packageName`), never in `:wallpaper`.
- Unvalidated GLSL is compiled **only** in the default UI process (importer). The `:wallpaper` process compiles only packages that are already installed.
- No foreground services, wakelocks, alarms, or WorkManager. The system binding keeps the wallpaper process alive.

### 1.2 Repository (`ag-starter`) conventions & Gradle layout

**Existing template files (DO NOT delete, rename, or duplicate):**
- `GEMINI.md` — Project Governance (Karpathy Guidelines) + On-Demand Skills table + `## Project Context (Fill per project)`. Strike 0 fills **only** the 3 `[TBD]` lines in `Project Context`.
- `DESIGN_SPEC.md` — Visual design brief template. Strike 5 fills this with Vitro's Dark Obsidian Glass tokens before implementing production UI screens (obeying `GEMINI.md`'s UI trigger).
- `.agent/skills/` — `grill-me.md`, `writing-plans.md` (plans convention: `docs/plans/YYYY-MM-DD-<name>.md`), `frontend-design.md`, `gemini-frontend-design/SKILL.md`, and `web-ui-libraries/SKILL.md` (**strictly forbidden** in Kotlin/Compose per both `GEMINI.md` and `DESIGN_SPEC.md`).

**Single `:app` module.** Boundaries are enforced by package and by the dependency rules below. Splitting into Gradle sub-modules isn't worth it at v1.0 size.

```
Vitro/
├── GEMINI.md                              # ag-starter governance (Project Context filled in Strike 0)
├── DESIGN_SPEC.md                         # Dark Obsidian Glass tokens (filled in Strike 5)
├── .agent/skills/                         # ag-starter skills (untouched)
├── docs/
│   ├── vitro_v1_blueprint.md              # this finalized blueprint
│   ├── DEPENDENCIES.md                    # pinned versions + rationale (Strike 0)
│   ├── VTR_SPEC.md                        # creator-facing contract from §2 (Strike 7)
│   ├── LINT_BASELINE.md                   # triaged lint warnings (Strike 7)
│   └── plans/                             # optional per-Strike checklists (writing-plans.md)
├── app/
│   └── src/
│       ├── main/java/com/izakfoster/vitro/ # see §1.3
│       ├── main/res/xml/vitro_wallpaper.xml
│       ├── test/                           # JVM unit tests + fixtures (resources/vtr/*)
│       ├── androidTest/                    # GL + integration tests (assets/vtr/*), never in the APK
│       └── debug/                          # debug-only GL harness activity
├── samples/hello-vitro/                    # reference package source (docs/CI only, NOT bundled)
├── gradle/libs.versions.toml
└── .github/workflows/{ci.yml, release.yml}
```

### 1.3 Packages (namespace `com.izakfoster.vitro`)

| Package | Responsibility | May depend on |
|---|---|---|
| `core` | `VitroPaths`, `AtomicFile` write helper (tmp + fsync + rename), `VitroActions` (internal broadcast action constants), shared `Json` instance, `Clock` interface | stdlib only |
| `pkg` | `.vtr` contract: `model/` (serializable `Manifest`, `ParamSpec`, `TextureSpec`, `PostSpec`), `VtrArchiveReader` (ZIP safety, **pure JVM**), `ManifestValidator` (**pure**), `ShaderSourceRules` (**pure**), `GlslLogParser` (**pure**), `PackageStore` (install/list/delete/export), `PackageImporter` (orchestration), `GlValidator` (compile/link/reflect/trial render) | `core`, `gl` (GlValidator only) |
| `data` | `PresetStore`, `SettingsStore`, `ActiveConfigStore`, `ConfigSync` (explicit `RELOAD_CONFIG` receiver + `FileObserver` + revision gate), `WallpaperStatusStore`, `ValueResolver` (**pure**) | `core`, `pkg.model` |
| `gl` | `EglCore`, `GlCaps`, `ShaderProgram` (+ reflection), `SceneProgram`, `TextureLoader`, `HdrTargets`, `BloomPass`, `CompositePass`, `SafePass`, `Renderer` (one frame, no threading), `RenderThread` (EGL lifecycle + pacing + messages), `TierProfile`, `FrameWatchdog` | `core`, `pkg.model` |
| `signals` | `LockSignal` (**pure** state machine), `MotionFilter` (**pure** quaternion math) + `MotionSource` (SensorManager), `ScrollSmoother` (**pure**), `PowerGovernor` (**pure** decision) + `PowerSource`, `UniformInputs` (immutable snapshot) | `core` |
| `wallpaper` | `VitroWallpaperService`, `VitroEngine`, `SystemSignals` (receivers, service-scoped), `CrashSentinel` | everything except `ui` |
| `ui` | `MainActivity` (`launchMode="singleTop"`, handles import intents in both `onCreate` and `onNewIntent`), `theme/`, `nav/`, `library/`, `studio/` (incl. `StudioViewModel`-owned `RenderThread`, `PreviewSurface`, `controls/`), `settings/`, `common/` (dialogs, empty state) | everything except `wallpaper` |

**Hard rules:** `gl`, `pkg`, `signals` and `data` never import `androidx.compose.*`. `wallpaper` never imports `ui`. DI is a hand-written `AppGraph` created lazily in `VitroApp`: **no Hilt/Koin**. Pure classes take a `Clock`, so their tests are deterministic.

---

## 2. The `.vtr` package contract

### 2.1 Archive layout

```text
<anything>.vtr            (ZIP; deflate or store)
├── manifest.json         REQUIRED
├── scene.frag            REQUIRED  GLSL ES 3.00, UTF-8, LF or CRLF
├── preview.webp          OPTIONAL  (auto-generated at import if absent)
└── textures/             OPTIONAL
    └── <name>.png|.webp  name: [a-z0-9_-]{1,48}
```
Silently ignored: `__MACOSX/**`, `**/.DS_Store`. **Any other entry → reject (E104).**

### 2.2 `manifest.json` schema (schema 1)

```json
{
  "schema": 1,
  "id": "event-horizon",
  "name": "Event Horizon",
  "version": "1.0.0",
  "author": "Studio Name",
  "description": "Kerr black hole with a relativistic accretion disk.",
  "license": "CC-BY-4.0",

  "post": {
    "exposure": 1.0,
    "tonemap": "aces",
    "bloom": { "enabled": true, "threshold": 1.0, "knee": 0.5, "intensity": 0.6, "radius": 0.85 }
  },

  "textures": [
    { "uniform": "tPlasma", "file": "textures/plasma.webp",
      "colorSpace": "srgb", "filter": "linear", "wrap": "repeat", "mipmaps": true }
  ],

  "params": [
    { "id": "pDiskGlow", "type": "float", "label": "Disk glow", "group": "Accretion",
      "default": 1.2, "min": 0.0, "max": 4.0, "step": 0.01 },
    { "id": "pDiskTint", "type": "color", "label": "Disk tint", "group": "Accretion", "default": "#FFB060" },
    { "id": "pLensing",  "type": "bool",  "label": "Lensing", "default": true },
    { "id": "pStyle",    "type": "enum",  "label": "Style", "default": "Interstellar",
      "options": ["Interstellar", "Cold", "Infrared"] }
  ],

  "presets": [
    { "name": "Gargantua", "values": { "pDiskGlow": 1.6, "pDiskTint": "#FFC890", "pStyle": "Interstellar" } }
  ]
}
```

**Field rules** (each violation has a stable error code; §6):

| Field | Rule |
|---|---|
| `schema` | Required, integer. `1` is supported. `> 1` → E201 "requires newer Vitro". |
| *any object* | Unknown keys → **E202** (strict `ignoreUnknownKeys = false`, catches AI typos). |
| `id` | Required, `^[a-z0-9][a-z0-9._-]{2,63}$`. Also used as the install directory name. |
| `name` | Required, 1–48 chars. `version` required, free-form ≤ 16 chars, shown to the user (compared only for display). `author`, `description` (≤ 280), `license` optional. |
| `post.exposure` | float `[0.1, 8]`, default 1.0 |
| `post.tonemap` | `"aces"` (default, Hill fit) \| `"filmic"` (Hable). |
| `post.bloom.*` | `enabled` bool (default true). `threshold [0, 16]` (1.0). `knee [0, 1]` (0.5). `intensity [0, 4]` (0.5). `radius [0, 1]` (0.85, the upsample blend between mips). |
| `textures[]` | ≤ 8. `uniform` `^t[A-Z][A-Za-z0-9]{0,30}$`, unique. `file` must exist under `textures/`. `colorSpace` `srgb`\|`linear` (required, no default). `filter` `linear`\|`nearest` (linear). `wrap` `repeat`\|`clamp`\|`mirror` (clamp). `mipmaps` bool (true; generated on GPU at upload). Strictly `sampler2D` (equirectangular 2D for skyboxes; no cubemaps). |
| `params[]` | ≤ 32. `id` `^p[A-Z][A-Za-z0-9]{0,30}$`, unique. `label` 1–32 chars. `group` optional ≤ 24 chars (UI section). |
| `float` | `default`, `min`, `max` required. `min < max`, `min ≤ default ≤ max`. `step` optional > 0. GLSL: `uniform float`. |
| `color` | `default` `^#[0-9A-Fa-f]{6}$` (sRGB). GLSL: `uniform vec3`, **linear RGB** after engine conversion. |
| `bool` | `default` bool. GLSL: `uniform bool` (set via `glUniform1i`). |
| `enum` | `options` 2–12 unique labels (≤ 24 chars). `default` must be one of them. GLSL: `uniform int` = option **index**. |
| `presets[]` | ≤ 16, `name` unique. `values` may only reference declared params, with valid typed values. Params left out use their defaults. |

### 2.3 `scene.frag` contract

The canonical header. `docs/VTR_SPEC.md` and `CREATOR_PROMPT.md` ship it word for word:

```glsl
#version 300 es
precision highp float;
precision highp int;

// ---- Vitro engine uniforms (declare only the ones you use) ----
uniform float uTime;        // visible seconds, [0, 14400); wraps only while invisible
uniform vec2  uResolution;  // scene buffer size in px (already tier-scaled)
uniform vec2  uGyro;        // [-1,1]^2  x=yaw(right +), y=pitch(up +); recentered, sensitivity applied
uniform float uScroll;      // [0,1]; 0.5 when unavailable/disabled/preview
uniform float uLockState;   // 0 = locked/screen off … 1 = unlocked (eased over 0.8 s)
uniform float uUnlockPulse; // 0→1→0 over 1.5 s on unlock, else 0
uniform int   uQuality;     // 0 Battery, 1 Balanced, 2 Ultra (EFFECTIVE tier)

// ---- Package params / textures: names must match manifest.json ----
uniform float pDiskGlow;
uniform vec3  pDiskTint;    // linear RGB
uniform sampler2D tPlasma;

in vec2 vUv;                // optional; [0,1]^2, origin bottom-left
out vec4 fragColor;         // REQUIRED; rgb = linear HDR radiance >= 0; alpha ignored

void main() { /* ... */ }
```

**Rules enforced** (`ShaderSourceRules` before compile, reflection after link):
1. The first non-empty line is exactly `#version 300 es` (E301). No other `#version` (E302). **No `#extension`** (E303). Source ≤ 128 KB (E304).
2. It compiles and links against the engine's fixed vertex shader (fullscreen triangle, `out vec2 vUv`) (E401/E402).
3. Reflection (`glGetActiveUniform` over **active** uniforms):
   - an engine name (`u*`) with the wrong type or unknown engine name → E501
   - a `p*`/`t*` name not in the manifest, or any other unprefixed name → **E502** (prevents uniforms that would silently stay 0)
   - a manifest type mismatch → E503
   - a manifest param or texture that the shader doesn't use → **warning** W510 (shown, import allowed)
4. Exactly one output: `fragColor` (location 0) (E504).

**Unlock choreography rule (unchanged from the Spec):** the engine supplies only signals. Each package decides how to use them.

### 2.4 Import limits

| Limit | Value | Code |
|---|---|---|
| Archive size (staged copy) | ≤ 64 MB | E101 |
| Total uncompressed (counted while streaming, not trusted from headers) | ≤ 128 MB | E102 |
| Entries | ≤ 48 | E103 |
| Path whitelist / `..` / absolute / `\` / duplicates | reject | E104/E105/E106 |
| Per-entry compression ratio | ≤ 200 : 1 | E107 |
| `manifest.json` | ≤ 64 KB, UTF-8 | E203 |
| Texture dimension | ≤ 4096 and ≤ device `GL_MAX_TEXTURE_SIZE`, checked from bounds before full decode | E601 |
| Total decoded texture memory (with mips, ×4/3) | ≤ 96 MB | E602 |
| Texture formats | PNG, WebP; 8-bit/channel (decoded to `ARGB_8888`, `inScaled = false`, `inPremultiplied = false`; `linear` textures decoded with `inPreferredColorSpace = null` so RGB is untouched when alpha < 255; uploaded via `ByteBuffer` + `GLES30.glTexImage2D` — never `GLUtils.texImage2D`) | E603 |

### 2.5 Import pipeline (atomic)

```mermaid
flowchart TD
  U[SAF Uri or VIEW/SEND Uri] --> C["Copy to cacheDir/import/uuid.vtr (cap 64 MB) — immediately, in Activity"]
  C --> Z[VtrArchiveReader: ZipFile + whitelist + byte-counted extract to filesDir/packages/.staging/uuid/]
  Z --> M[ManifestValidator]
  M --> R[ShaderSourceRules]
  R --> G["GlValidator on dedicated GL thread (pbuffer ctx) + validator sentinel"]
  G --> T[Texture bounds + decode budget]
  T --> TR["Trial render: 64² warm-up → fixed 360×640 (short edge ≤ 512 px), 12 frames, median ms; flips glReadPixels vertically → preview.webp if absent"]
  TR --> X{same id installed?}
  X -- no --> I["rename .staging/uuid → packages/id"]
  X -- yes --> D[User confirms Replace] --> I2["rename packages/id → .trash/id-ts; rename staging → packages/id; delete trash"]
  Z & M & R & G & T & TR -- failure --> F[delete staging + temp; ImportError dialog]
```

- **Every step is idempotent and cleans up.** On default UI process startup only (never in `:wallpaper`), `PackageStore.startupCleanup()` deletes leftover `.staging/*` and `.trash/*`.
- **Validator sentinel:** `state/validating.json = {id, file hash}` is written before `GlValidator` runs and deleted after it. If it's still there at the next UI app start, the previous attempt **crashed the process** (driver). Reject that archive hash with E701 "Crashed the GPU driver on this device".
- **Trial render & `preview.webp` capture:** runs at a fixed **360 × 640** portrait resolution (short edge ≤ 512 px) regardless of screen size, keeping tablet thumbnails compact and timing consistent across devices. `TrialBudget` thresholds are **injectable** (hardware defaults: median > 100 ms → **W711** warning "Very heavy on this device; expect < 10 FPS"; single frame > 1000 ms → **E712** reject). When `GlCaps.isSoftwareRenderer` matches `SwiftShader`, `Android Emulator`, or `llvmpipe`, the single-frame ceiling is automatically relaxed (e.g., 5000 ms) so instrumented CI tests don't flake while still allowing tests to inject a strict budget for `E712`. If `preview.webp` is absent, read back the post-processed composite frame via `glReadPixels`, **flip rows vertically** (OpenGL bottom-left origin → Bitmap top-left origin), and encode `preview.webp` inside `.staging/uuid/` before the atomic install rename.
- **Readers vs. replace:** the wallpaper process resolves `packages/<id>` once per load. If a file read fails (caught between the two renames), it retries once after 200 ms. Open file descriptors stay valid across rename and unlink. After replacing the currently active package, the UI bumps `active.json` revision and sends `ACTION_RELOAD_CONFIG`.
- **Multi-select:** imports run **one after another** in a queue, with one summary sheet at the end (✓ / ⚠ / ✗ per file).

### 2.6 On-disk layout (`filesDir`)

```
packages/<id>/manifest.json | scene.frag | preview.webp | textures/*
packages/.staging/  packages/.trash/
presets/<presetUuid>.json
state/settings.json            # written atomically by UI, read by wallpaper
state/active.json              # written atomically by UI, read by wallpaper
state/wallpaper_status.json    # written atomically by wallpaper, read by UI
state/validating.json          # importer sentinel (UI process only)
state/render_sentinel.json     # wallpaper sentinel (:wallpaper process only)
```
Backup: `dataExtractionRules`/`fullBackupContent` **include `presets/` and `state/settings.json` only** (packages can be big; restored presets for missing packages show as orphaned). No `shared_prefs/` files exist anywhere in Vitro.

### 2.7 Presets & value resolution

```json
{ "schema": 1, "id": "7c1f…", "name": "Night drive", "packageId": "event-horizon",
  "createdAt": 1766357100000,
  "uniformOverrides": { "pDiskGlow": 2.1, "pDiskTint": "#A0C8FF", "pStyle": "Cold" },
  "post": { "exposure": 1.1, "bloomIntensity": 0.8, "bloomThreshold": 1.0 } }
```
`ValueResolver.resolve(manifest, builtInPreset?, overrides?, post?) → ResolvedValues` is **pure**. Order: manifest defaults ← built-in preset ← user overrides. Unknown keys are dropped, wrong types are dropped, floats are clamped, unknown enum labels fall back to the default. **The same function runs in both processes.**

---

## 3. Render pipeline specification

### 3.1 Threading model

One `RenderThread` per surface consumer (each `VitroEngine`, plus the Studio preview). It's a `HandlerThread` with its own `Looper` and `Choreographer`, and it owns **one** `EglCore`. Nothing else touches GL.

```mermaid
sequenceDiagram
  participant M as Main thread (Engine callbacks)
  participant R as RenderThread
  M->>R: attachSurface(surface) [async]
  M->>R: resize(w,h) [async → realloc FBOs]
  M->>R: setGate(visible, interactive) [async → start/stop vsync callbacks]
  M->>R: drawFrameBlocking(250ms) [onSurfaceRedrawNeeded]
  M->>R: applyConfig(RenderConfig) [async, conflated]
  M->>R: detachSurfaceBlocking() [onSurfaceDestroyed — waits]
  M->>R: release() [onDestroy]
  Note over R: Inputs (gyro/scroll/lock) are read each frame<br/>from an @Volatile immutable UniformInputs snapshot
```

`RenderThread` public API (exact names, which later Strikes depend on):

```kotlin
class RenderThread(name: String, private val caps: GlCapsProvider) {
  fun attachSurface(surface: Surface, width: Int, height: Int)
  fun resize(width: Int, height: Int)
  fun setGate(open: Boolean)
  fun applyConfig(config: RenderConfig)          // package + values + effective tier; conflated
  fun drawFrameBlocking(timeoutMs: Long): Boolean
  fun detachSurfaceBlocking(timeoutMs: Long = 1000)
  fun release()
  var inputs: UniformInputs                       // @Volatile, written by any thread
  val stats: StateFlow<FrameStats>                // fps, frameMs, tier, hdrFormat, state
}
```

- **Surface detach preserves GL state:** `detachSurfaceBlocking()` binds `EglCore`'s persistent **1×1 pbuffer surface** (legal on 100% of EGL 1.4 drivers without requiring `EGL_KHR_surfaceless_context`) and destroys **only the window `EGLSurface`**. The `EGLContext`, compiled shader programs, and uploaded textures stay intact across rotation/fold and surface recreation; only `release()` tears down the `EGLContext` and thread.

### 3.2 EGL setup

- `EGL14`, config: `RENDERABLE_TYPE = EGL_OPENGL_ES3_BIT_KHR`, RGBA 8/8/8/8, depth 0, stencil 0, samples 0, `SURFACE_TYPE = WINDOW | PBUFFER`. Context `EGL_CONTEXT_CLIENT_VERSION = 3`.
- Wallpaper surface: `surfaceHolder.setFormat(PixelFormat.RGBX_8888)` (opaque, so the compositor skips blending). `eglSwapInterval(1)`.
- `GlCaps` (queried once per context): `GL_VERSION`, renderer string, `isSoftwareRenderer` (`SwiftShader`/`Android Emulator`/`llvmpipe`), `MAX_TEXTURE_SIZE`, extensions → **HDR format** (§3.3).

### 3.3 HDR target format ladder

| Priority | Format | Extension requirement |
|---|---|---|
| 1 | `RGBA16F` | `GL_EXT_color_buffer_float` **or** `GL_EXT_color_buffer_half_float` |
| 2 | `R11F_G11F_B10F` | `GL_EXT_color_buffer_float` (cheaper bandwidth; used if 1 fails completeness) |
| 3 | `RGBA8` "LDR fallback" | always. The scene is clipped at 1.0; bloom threshold is scaled by 0.8; shown in diagnostics |

Color-renderability of `RGBA16F` and `R11F_G11F_B10F` is **not** guaranteed by core OpenGL ES 3.2 alone (Table 8.10); `EXT_color_buffer_float` (or `EXT_color_buffer_half_float` for `RGBA16F`) is still required even on ES 3.2. Every candidate is verified via **`glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE`** as the authoritative source of truth. Half-float **filtering** is core in ES 3.0, so bilinear bloom sampling is always available.

### 3.4 Performance tiers (exact values)

| Tier | Scene scale (per axis) | FPS cap | Bloom start mip | Bloom levels (`N`) | Passes (`N` down + `N−1` up) | `uQuality` |
|---|---|---|---|---|---|---|
| **Battery** | 0.55 | 30 | ½ | 3 (½ … 1/8) | 5 (3 + 2) | 0 |
| **Balanced** | 0.75 | 60 | ½ | 5 (½ … 1/32) | 9 (5 + 4) | 1 |
| **Ultra** | 1.00 | 60 | ½ | 6 (½ … 1/64) | 11 (6 + 5) | 2 |

- All tiers start bloom at **½-res** so Battery avoids direct `1× → ¼×` starfield/photon-ring firefly aliasing and shares the exact same prefilter pass as Balanced/Ultra while saving FBO pass switches (5 passes total).
- Short edge of the scene buffer ≤ 1440 px (B8). Composite always renders at native surface size.
- Effective FPS = largest `displayHz / n ≤ cap` (B3). `displayHz` is measured from the Choreographer vsync period (median of 30) and recomputed when it changes (LTPO panels).
- **Effective tier** = `min(userTier, governorCap)` (§4.3). A tier change reallocates FBOs on the render thread. **No recompile and no context change.**

### 3.5 Per-frame pass list & texture upload contract

**`TextureLoader` rules:**
- **Never use `GLUtils.texImage2D`** (the 4-arg overload uploads unsized `GL_RGBA`, and `checkInternalFormat()` rejects `GL_RGBA8`).
- Decode with `BitmapFactory.Options`: `inScaled = false`, `inPremultiplied = false`, `inPreferredConfig = Bitmap.Config.ARGB_8888`.
  - `colorSpace: "linear"` (noise/LUT/data maps): `inPreferredColorSpace = null` (zero color-space conversion; RGB channels stay bit-exact even when alpha < 255).
  - `colorSpace: "srgb"`: `inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)`.
- Extract pixels via `Bitmap.copyPixelsToBuffer(directByteBuffer)` and upload with **`GLES30.glTexImage2D`** using explicit sized internal formats: **`GL_SRGB8_ALPHA8`** for `srgb`, **`GL_RGBA8`** for `linear` (`format = GL_RGBA`, `type = GL_UNSIGNED_BYTE`). Call `glGenerateMipmap(GL_TEXTURE_2D)` when `mipmaps = true`.

**Per-frame passes:**
1. **Scene** → HDR target at the scaled size. Bind the program, set engine uniforms (from `UniformInputs` + clock), params (`ResolvedValues`, pre-converted to linear), textures on units `0..n-1`. Draw the fullscreen triangle.
2. **Bloom prefilter + downsample 0** (`1× → ½×`, skipped entirely if `bloom.enabled == false` or `intensity == 0`): sanitize NaN/Inf, clamp ≤ 64, soft-knee threshold, 13-tap Dual-Kawase down.
3. **Downsample `1..N-1`** (Dual-Kawase 5-tap down).
4. **Upsample `N-1..1 → N-2..0`** (`N - 1` passes; Dual-Kawase 8-tap up, blended with the level above by `radius`).
5. **Composite** → default framebuffer at native size: `c = exposure × (scene + bloom × intensity)` → `aces` \| `filmic` → linear→sRGB encode → **±0.5/255 interleaved-gradient-noise dither** → write.
6. `glInvalidateFramebuffer` on the intermediate attachments after they're used → `eglSwapBuffers`.

The `exposure`, `bloomIntensity` and `bloomThreshold` used are the **resolved** values (package `post` defaults ← preset `post`).

### 3.6 Frame pacing & visibility

- Gate closed → remove Choreographer callbacks, unregister sensors (via the engine), **no GL calls at all**. The `uTime` clock is frozen.
- Gate open → **the first frame draws right away** with fresh inputs, so a stale frame from before the lock never shows. After that, render on vsync when `frameTimeNanos − lastPresent ≥ targetInterval − vsync/2`.
- `Surface.setFrameRate(effectiveFps, FRAME_RATE_COMPATIBILITY_DEFAULT)` is a hint only.

### 3.7 Context & surface loss recovery

| Signal | Action |
|---|---|
| `eglSwapBuffers` → `EGL_BAD_SURFACE` / `EGL_BAD_NATIVE_WINDOW` | Recreate only the window surface (if a surface is attached). |
| `EGL_CONTEXT_LOST` (or `GL_CONTEXT_LOST` from a robustness query) | Destroy everything → new context → `Renderer.init(LoadedPackage)` from the CPU-side package description (source + paths, reloaded from disk). |
| More than 3 rebuilds in 60 s | Switch to **Safe** pass. If that fails too, stop rendering and report `state=FAILED`. **Never throw.** |

`Renderer.init()` is idempotent and can rebuild every GL object from `LoadedPackage`. `glGetError` runs only in debug builds.

### 3.8 Runtime safety (wallpaper process)

- **Render sentinel:** before the first frame of a newly loaded package, write `render_sentinel.json = {packageId, revision}`. Clear it after 3 s of healthy frames. If it exists when the service is created → **don't load that package**, use Safe, and write `wallpaper_status = SAFE_MODE(reason=CRASHED_ON_LOAD)`.
- **`FrameWatchdog`:** achieved presented FPS (1 s window). If it stays below 5 FPS for 10 s **at the Battery tier** → stop the package, use Safe, status `SAFE_MODE(reason=TOO_HEAVY)`. *(No automatic quality scaling beyond the governor. Tier choice belongs to the user.)*
- **Package switch without a black flash:** a new package compiles and uploads on the render thread while the old one keeps drawing. Bitmaps are decoded on a background dispatcher first. It swaps in on success. On failure it keeps the old program and reports `ERROR(code, log)`.
- While a package is compiling at engine start, `drawFrameBlocking` draws the Safe pass, so no frame is ever missing.

---

## 4. Signals: lock, motion, power

### 4.1 `LockSignal` (pure, `Clock` injected)

Inputs: `screenOn()`, `screenOff()`, `userPresent()`, `visible(Boolean)`, `keyguardLocked(Boolean)` (polled at gate transitions), `simulateUnlock()`.

```mermaid
stateDiagram-v2
  [*] --> Off
  Off --> Locked: screenOn & keyguardLocked
  Off --> Armed: screenOn & !keyguardLocked
  Locked --> Armed: userPresent
  Armed --> Unlocking: visible (within 3 s of arm)
  Armed --> Unlocked: arm expired (unlocked into an app)
  Unlocking --> Unlocked: t ≥ 1.5 s
  Locked --> Off: screenOff
  Armed --> Off: screenOff
  Unlocking --> Off: screenOff
  Unlocked --> Off: screenOff
```

- `uLockState` = 0 in `Off`/`Locked`/`Armed`. It eases 0→1 with `smoothstep` over **0.8 s** from the moment it enters `Unlocking`, and stays 1 in `Unlocked`. *(No lock animation: on screen-off the wallpaper is invisible anyway.)*
- `uUnlockPulse(t)` for `t ∈ [0, 1.5 s]` from entering `Unlocking`: `smoothstep(0, 0.3, t) × (1 − smoothstep(0.3, 1.5, t))`, otherwise 0.
- A `userPresent` within 2 s of the previous one is ignored. Both values are **pure functions of `(state, enteredAtNanos, now)`**.
- Preview engines and Studio start in `Unlocked`. Studio "Simulate unlock" → `Armed` + `visible` → `Unlocking`.

### 4.2 Motion & scroll

- `MotionSource`: `TYPE_GAME_ROTATION_VECTOR` at `SENSOR_DELAY_GAME`. Registered **only while the gate is open and sensitivity > 0**.
- `MotionFilter` (pure): `q_rel = q_ref⁻¹ · q_now`. Yaw/pitch come from `q_rel`, remapped for display rotation, then divided by `maxAngle = 20° / sensitivity`, clamped to `[-1, 1]`, and low-passed (τ = 80 ms). Each update, `q_ref = slerp(q_ref, q_now, 1 − e^(−dt/3s))`. On gate open, `q_ref = q_now` (no jump).
- Settings: gyro sensitivity `0…2` (default 1; 0 = sensor off, `uGyro = 0`).
- `ScrollSmoother` (pure): critically damped spring toward the target `xOffset`, τ = 120 ms. The target stays 0.5 until the launcher proves it reports offsets (D2), and also when disabled or in preview.

### 4.3 `PowerGovernor` (pure decision + `PowerSource`)

Inputs: battery % and charging (sticky `ACTION_BATTERY_CHANGED`), `isPowerSaveMode` (`ACTION_POWER_SAVE_MODE_CHANGED`), thermal status (`addThermalStatusListener`), `autoBattery` setting.

| Condition | Governor cap |
|---|---|
| `autoBattery` and (level ≤ 20% and not charging, **or** power-save on) | Battery |
| …stays Battery until level ≥ **25%** or charging, **or** power-save off *(hysteresis prevents flapping at 20/21%)* | |
| thermal ≥ `SEVERE` | Battery |
| thermal = `MODERATE` | one tier below the user tier |
| otherwise | none |

The governor's reason ("Auto: battery 18%", "Thermal") shows in Studio diagnostics and in Settings.

---

## 5. Studio preview vs. system wallpaper sync

### 5.1 Principles
1. **Studio never streams to the wallpaper.** `StudioViewModel` (not Compose `remember`) owns the private Studio `RenderThread` and releases it in `onCleared()`; `PreviewSurface` (`AndroidExternalSurface`, SurfaceView-backed) simply attaches, resizes, and detaches its `Surface` so rotation/fold preserves the `EGLContext`, program, and textures. Edits update an in-memory `StudioState`, which is sent conflated to `RenderThread.applyConfig`. Nothing is written to disk while sliders move.
2. **Atomic JSON files + explicit reload signal — zero `SharedPreferences`.** Every config file is written via `AtomicFile` (`<name>.tmp` in the same directory → `FileOutputStream.fd.sync()` → atomic `rename`), carries a monotonically increasing `revision`, and is immediately followed by an explicit package-scoped internal broadcast.
3. The wallpaper process **reconciles in place** on reload. It is never torn down or restarted.

### 5.2 Files & Broadcast Actions

```json
// filesDir/state/active.json — written on "Set as Wallpaper" / "Apply" (or active package replace/delete)
{ "revision": 42, "packageId": "event-horizon", "sourcePresetId": "7c1f…",
  "values": { "pDiskGlow": 2.1, "pDiskTint": "#A0C8FF", "pStyle": "Cold" },
  "post": { "exposure": 1.1, "bloomIntensity": 0.8, "bloomThreshold": 1.0 } }

// filesDir/state/settings.json — written on every Settings change
{ "revision": 17, "tier": "BALANCED", "autoBattery": true,
  "gyroSensitivity": 1.0, "launcherScroll": true }
```
`active.json` stores the **resolved values inline**, so editing or deleting the source preset never changes or breaks the running wallpaper. `sourcePresetId` is only a label.

Internal broadcast contract (`core/VitroActions.kt`):
- `ACTION_RELOAD_CONFIG = "com.izakfoster.vitro.action.RELOAD_CONFIG"` — extras: `EXTRA_SCOPE` (`"active"` \| `"settings"`), `EXTRA_REVISION` (`Long`).
- `ACTION_STATUS_UPDATED = "com.izakfoster.vitro.action.STATUS_UPDATED"` — extras: `EXTRA_REVISION` (`Long`).
- **Android 14+ delivery requirement:** senders **MUST** call `intent.setPackage(context.packageName)`, and receivers **MUST** register dynamically via `ContextCompat.registerReceiver(..., ContextCompat.RECEIVER_NOT_EXPORTED)`. External apps cannot spoof or sniff these signals; same-UID cross-process delivery (`com.izakfoster.vitro` ↔ `com.izakfoster.vitro:wallpaper`) is guaranteed when `setPackage` is set.

### 5.3 Propagation

```mermaid
sequenceDiagram
  participant UI as Studio / Settings (UI process)
  participant FS as filesDir/state
  participant CS as ConfigSync (:wallpaper)
  participant RT as Engine RenderThreads
  UI->>FS: atomic write active.json (tmp + fsync + rename, rev 42)
  UI->>CS: sendBroadcast(ACTION_RELOAD_CONFIG, setPackage, rev=42)
  FS-->>CS: FileObserver(File, MOVED_TO) [secondary safety net]
  CS->>CS: debounce 50 ms, parse JSON, ignore if rev ≤ applied
  CS->>RT: applyConfig(RenderConfig) for every engine
  RT->>RT: diff: package changed → background load + swap / values only → uniforms / tier → realloc FBOs
  RT->>FS: atomic write wallpaper_status.json (appliedRevision=42, state, message)
  RT->>UI: sendBroadcast(ACTION_STATUS_UPDATED, setPackage, rev=42)
  UI->>UI: if Vitro not current wallpaper → ACTION_CHANGE_LIVE_WALLPAPER
```

- **Three-layer reliability, zero duplicate work:**
  1. **Primary:** explicit `ACTION_RELOAD_CONFIG` broadcast wakes `ConfigSync` immediately after the atomic rename completes.
  2. **Secondary:** `FileObserver(stateDir, FileObserver.MOVED_TO)` (API 29+ `File` overload — no deprecated `String` constructor; strong reference held by `ConfigSync`).
  3. **Backstop (cached-process broadcast deferral on Android 14+):** every gate-open does a cheap `lastModified` / `revision` check of `active.json` and `settings.json`, ensuring the very first visible frame always reflects the latest commit.
- Because `ConfigSync` deduplicates on `revision > appliedRevision`, receiving both the broadcast and the `MOVED_TO` event triggers exactly one reload.
- **Settings changes** follow the exact same path: a tier switch reallocates FBOs, sensitivity updates `MotionFilter`, and a scroll toggle updates `ScrollSmoother`.
- **Studio's own tier** = the same effective tier as the wallpaper (Settings + governor), so the preview is representative.

### 5.4 Reverse channel: `wallpaper_status.json`

`{ appliedRevision, state: OK | SAFE_MODE | ERROR | FAILED, reason, packageId, message, hdrFormat, glRenderer, updatedAt }`. Written atomically by `:wallpaper` followed by `ACTION_STATUS_UPDATED` (plus read on UI resume and observed via `FileObserver`). Library shows a quiet banner when the active wallpaper isn't `OK` (for example "Event Horizon failed to load on this device: tap for details").

---

## 6. Diagnostics & error handling

### 6.1 Error model

```kotlin
data class ImportError(
  val code: String,            // "E401"
  val stage: Stage,            // ARCHIVE, MANIFEST, SOURCE, COMPILE, LINK, REFLECT, TEXTURE, TRIAL
  val message: String,         // one plain sentence
  val file: String?,           // "manifest.json" | "scene.frag" | "textures/x.png"
  val line: Int?, val column: Int?,
  val excerpt: List<Pair<Int, String>>?,  // ±2 source lines around `line`
  val rawLog: String?          // full driver log, always kept
)
```
Code ranges: **E1xx** archive · **E2xx** manifest (JSON path included, e.g. `params[2].default`) · **E3xx** source rules · **E4xx** compile/link · **E5xx** reflection · **E6xx** textures · **E7xx** driver/trial · **W5xx/W7xx** warnings.

### 6.2 GLSL log parsing
`GlslLogParser` (pure) handles the common formats and keeps the raw log no matter what:
- Adreno / Mesa-style: `ERROR: 0:12: 'foo' : undeclared identifier`
- Mali: `0:12: L0001: …` and `ERROR: 0:12: …`
- PowerVR / generic: any `(\d+):(\d+)` pair or `line (\d+)`

Because authors declare their own uniforms (F1), **line numbers match the file with no offset**. Unit tests use recorded log samples for each vendor.

### 6.3 Error dialog contract
- Title = stage + code, then the message, then the **source excerpt with line numbers** and the error line highlighted.
- **"Copy report"** copies a compact Markdown block (code, message, excerpt, raw log, `GL_RENDERER`, Vitro version) for pasting back into an AI model. This is the main fix loop for AI-generated packages.
- Warnings (W510, W711) appear on the import summary and don't block.

### 6.4 Studio diagnostics (Studio only, toggle)
Overlay rendered by Compose (not GL), sampled from `RenderThread.stats` at 2 Hz: **Preview FPS**, frame ms (p50), effective tier + governor reason, scene buffer size, HDR format, `GL_RENDERER`. A **Simulate unlock** action sits next to the FPS toggle.

---

## 7. UI direction guardrails

**Repo skill alignment (`GEMINI.md`):**
- Before building production screens in Strike 5, read `.agent/skills/frontend-design.md` and populate `DESIGN_SPEC.md` with Vitro's Dark Obsidian Glass tokens.
- **Strictly ignore** `.agent/skills/web-ui-libraries/SKILL.md` (and web-only CSS/HTML instructions in `gemini-frontend-design/SKILL.md`): they apply to React/Web only and are forbidden in Kotlin/Compose.

**Fixed (the contract):**
- **Exactly 3 screens:** `Library` (start), `Studio` (detail of a package or preset), `Settings`. Dialogs and sheets (import summary, error, replace confirm, color picker, preset name) are **not** screens.
- **Dark Obsidian Glass, dark-only.** Canvas `#09090B`. Chrome is monochrome (neutral greys, hairline 1 dp borders at low alpha, translucent tinted surfaces). **The shader is the only source of color.** One semantic error color. No dynamic color (Material You off for the app UI).
- **Edge-to-edge**, predictive back supported, system bars transparent.
- **Adaptive:** decide with `currentWindowAdaptiveInfo()`. Compact width → full-bleed preview with a collapsible bottom sheet of controls. Medium/expanded width or landscape → preview + side controls pane. Must hold up across fold/unfold and rotation **without restarting or recompiling the preview renderer** (`StudioViewModel` owns the `RenderThread` and releases it in `onCleared()`; `detachSurfaceBlocking()` destroys only the window `EGLSurface` and keeps `EGLContext`/program/textures alive).
- **Dynamic controls from `manifest.json`:**
  `float` → slider with numeric readout (respects `step`). `color` → swatch opening an HSV picker sheet with hex input. `bool` → switch. `enum` → segmented control (≤ 4 options) or menu (> 4). Grouped by `group`, in manifest order. Each control has reset-to-default, plus a "Reset all". An automatic **Engine** group at the end: Exposure, Bloom intensity, Bloom threshold. Built-in manifest presets show as chips. Accessibility labels come from `label`.
- **Empty state:** zero packages → one calm explanation of what a `.vtr` is + a primary **Import** action. Studio and "Set as Wallpaper" can't be reached until a package exists.
- **Library:** packages grid (thumbnail, name, author) and a **Saved Presets** tab. Long-press or overflow → delete/export.
- **Settings:** tier, auto battery-saver, gyro sensitivity, launcher scroll, storage (per-package size, delete, export via `ACTION_CREATE_DOCUMENT`), and app version / GL info.

**Left to the implementer:** composition, spacing, typography choice (the system font is fine; at most one bundled variable font), motion details, iconography.

**Anti-slop guardrails (rejection criteria at review):**
no gradients, glows or neon on chrome · no emoji in UI copy · no card-inside-card nesting · no decorative or looping animation (motion only shows a state change, and honors the system animator scale) · no more than one primary action per screen region · no ALL-CAPS eyebrow labels above headings · no placeholder lorem or "Welcome to Vitro!" marketing copy · touch targets ≥ 48 dp · text contrast ≥ 4.5:1 on glass over a bright shader (add a tint scrim under the controls).

**Dependency guardrails:** no image-loading library (decode `preview.webp` with `ImageDecoder` into a small LRU), no color-picker library, no blur/glass library, no DI framework.

---

# Stage 3 — Strike-Based Execution Roadmap

Every Strike ends **green on CI** (`assembleDebug`, `testDebugUnitTest`, `lintDebug`) **plus** its own gate. A Strike is not done until its gate is shown with evidence (test output, screenshots, logs) in the PR description. Follow `GEMINI.md` Karpathy Guidelines throughout (Simplicity First, Surgical Changes, Goal-Driven Execution).

```mermaid
flowchart LR
  S0[S0 Foundation] --> S1[S1 Render core] --> S2[S2 .vtr importer] --> S3[S3 Wallpaper service + sync] --> S4[S4 Signals + governor] --> S5[S5 UI shell, Library, Settings] --> S6[S6 Studio + controls + diagnostics] --> S7[S7 Hardening + release]
```

---

### Strike 0: Repo & environment foundation

**Goal:** an empty, installable, themed Android app scaffolded directly inside `izakfoster820-spec/Vitro`, with locked dependencies, updated `GEMINI.md` project context, and green CI.

**Scope / files**
- **Surgical template update:** preserve `.agent/skills/*`, `DESIGN_SPEC.md`, and all existing rules in `GEMINI.md` untouched. Fill in **only** the 3 `[TBD]` placeholders under `## Project Context (Fill per project)` in `GEMINI.md` (Stack, Run/Verify Command, Out of Scope).
- Standard Android `.gitignore` (`.gradle/`, `build/`, `local.properties`, `.idea/`, `*.jks`, `*.keystore`, etc.).
- `settings.gradle.kts`, root `build.gradle.kts`, `gradle/libs.versions.toml`, Gradle wrapper (`gradlew`, `gradle/wrapper/*`), `app/build.gradle.kts` (`namespace = "com.izakfoster.vitro"`, `applicationId = "com.izakfoster.vitro"`, `minSdk = 30`, `targetSdk = 36`, `compileSdk = 36`, JVM toolchain 21).
- `app/src/main/AndroidManifest.xml`: `<uses-feature android:glEsVersion="0x00030000" android:required="true" />`, `VitroApp` (minimal/lazy), and `MainActivity` (`android:launchMode="singleTop"`) only (the `:wallpaper` service comes in S3).
- `ui/theme/ObsidianTheme.kt` (minimal color/type/shape tokens) and `MainActivity` showing an empty Library placeholder, edge-to-edge.
- `.github/workflows/ci.yml`: `actions/checkout`, `actions/setup-java` (Temurin 21), `gradle/actions/setup-gradle`, then `./gradlew assembleDebug testDebugUnitTest lintDebug`, and upload the debug APK artifact. A separate **`instrumented`** job using `reactivecircus/android-emulator-runner` (API 34, x86_64, `-gpu swiftshader_indirect`) runs `connectedDebugAndroidTest` (at S0: one smoke test).
- `docs/DEPENDENCIES.md`: every pinned version, the date checked, and the source (release notes URL).

**Starting candidates to verify (Dec 2026).** Pin exact patch versions only after checking AGP's compatibility table:

| Item | Candidate | Note |
|---|---|---|
| AGP | 9.5.x (latest **stable**) | AGP 9 has **built-in Kotlin**: don't apply `org.jetbrains.kotlin.android`. Check which KGP version AGP bundles or allows. |
| Kotlin | 2.5.0 | Apply only the `plugin.compose` and `plugin.serialization` plugins. |
| Compose BOM | latest 2026.11.xx / 2026.12.xx (Compose 1.13) | `ui`, `foundation`, `material3`, `ui-tooling-preview` (debug tooling) |
| `material3-adaptive` | from BOM / latest stable | `currentWindowAdaptiveInfo()` only, **no** navigation-suite |
| Navigation | `androidx.navigation3` (stable) | Use `navigation-compose` only if nav3 doesn't fit. **Not both.** |
| `activity-compose`, `lifecycle-runtime-compose`, `lifecycle-viewmodel-compose` | latest stable | |
| `kotlinx-serialization-json`, `kotlinx-coroutines-android` | versions matching Kotlin 2.5 | |
| Test | JUnit4, `kotlinx-coroutines-test`, AndroidX Test (runner, ext-junit), Compose UI test | No Robolectric unless a test truly needs it. |

**Out of scope:** any GL, wallpaper, or import code. Editing `.agent/skills/*` or `DESIGN_SPEC.md`. Release signing.

**Verification gate**
- CI green on a PR, both jobs (`build-and-unit` + `instrumented`).
- `docs/DEPENDENCIES.md` committed. `./gradlew dependencies` shows no unexpected transitive UI, image, blur, or DI libraries.
- `GEMINI.md` diff touches only the 3 `Project Context` lines.
- The APK installs and launches on API 30 and API 36 emulators (screenshots).

---

### Strike 1: Render core & HDR pipeline

**Goal:** `RenderThread` + `Renderer` render an arbitrary `#version 300 es` scene through the HDR → bloom → tonemap pipeline at the tier-correct scale and pace, with context-loss recovery.

**Scope / files:** `gl/EglCore.kt` (persistent 1×1 pbuffer + window surface swap), `GlCaps.kt`, `ShaderProgram.kt` (compile/link/log/**reflection** API: `activeUniforms(): List<UniformInfo(name, glType, location)>`), `SceneProgram.kt`, `TextureLoader.kt` (unpremultiplied decode + `ByteBuffer` + `GLES30.glTexImage2D` sized formats, never `GLUtils.texImage2D`), `HdrTargets.kt` (format ladder §3.3), `BloomPass.kt`, `CompositePass.kt`, `SafePass.kt`, `Renderer.kt`, `RenderThread.kt` (API exactly as §3.1), `TierProfile.kt` (table §3.4), `FrameWatchdog.kt`; `signals/UniformInputs.kt` (data class only); `core/Clock.kt`. Debug-only `app/src/debug/java/com/izakfoster/vitro/GlHarnessActivity.kt` hosting a `SurfaceView` with a hard-coded **debug-source-set** test shader and tier buttons.
`LoadedPackage` (in `pkg/model`) = `{ id, fragSource, textures: List<TextureSpec + absolutePath>, post }`, built by hand in S1 tests.

**Out of scope:** ZIP, manifest parsing, the wallpaper service, sensors, Compose UI.

**Verification gate**
- JVM tests: `TierProfile` values (`5 / 9 / 11` bloom passes), the divisor-pacing function `effectiveFps(displayHz, cap)` (60/90/120/144 Hz cases from §3.4), bloom level sizes per tier.
- Instrumented tests (emulator, pbuffer):
  1. A constant `fragColor = vec4(0.18)` shader with bloom off → `glReadPixels` of the composite equals `srgb(aces(0.18 × exposure))` ± 2/255.
  2. A NaN-emitting shader with bloom on → no pixel more than 8 px from the NaN region is black (proves sanitization).
  3. `HdrTargets` picks `RGBA16F` on the emulator and the forced-LDR path still renders.
  4. `TextureLoader` uploads a `linear` RGBA texture with `A = 0` and non-zero RGB and verifies shader readback preserves exact RGB (unpremultiplied), and an `srgb` texture linearizes in hardware (`GL_SRGB8_ALPHA8`).
  5. Simulated context loss (`release` + re-`attach`) rebuilds and renders the same pixel; `detachSurfaceBlocking` + re-`attachSurface` preserves the `EGLContext` and program without recompiling.
  6. `detachSurfaceBlocking` returns within 1 s while frames are being submitted.
- Manual on one physical device: the harness holds the target FPS for each tier, and a tier switch causes no GL errors (debug `glGetError` sweep) and no growth in `dumpsys meminfo` over 50 switches.

---

### Strike 2: `.vtr` contract, validator & atomic importer

**Goal:** any `.vtr` either installs atomically into `filesDir/packages/<id>/` or fails with a precise `ImportError`.

**Scope / files:** `pkg/model/*` (`kotlinx.serialization`, strict: `ignoreUnknownKeys = false`), `VtrArchiveReader.kt`, `ManifestValidator.kt`, `ShaderSourceRules.kt`, `GlslLogParser.kt`, `GlValidator.kt` (dedicated GL thread + pbuffer, compile/link/reflect §2.3, fixed `360×640` trial render with injectable/software-aware `TrialBudget`, vertically flipped `glReadPixels` → auto-generated `preview.webp` §2.5), `PackageStore.kt` (install/replace/list/delete/export-rezip, UI-process-only startup cleanup), `PackageImporter.kt` (pipeline + validator sentinel), `ImportError.kt`; `core/AtomicFile.kt`, `core/VitroPaths.kt`; `data/ValueResolver.kt`. `samples/hello-vitro/` (manifest + frag, used by tests and docs). Fixtures in `app/src/test/resources/vtr/` and `app/src/androidTest/assets/vtr/`, built from source dirs by a small test helper (no binary blobs except one PNG bomb):
`valid_min`, `valid_full` (all param types + textures + presets), `bad_json`, `unknown_key`, `bad_id`, `default_out_of_range`, `enum_default_missing`, `preset_unknown_param`, `schema_2`, `no_version_line`, `has_extension`, `compile_error_line_12`, `undeclared_uniform`, `type_mismatch_color_as_float`, `unused_param` (warning), `zip_slip`, `abs_path`, `backslash_path`, `duplicate_entry`, `too_many_entries`, `zip_bomb_ratio`, `png_dimension_bomb`, `texture_over_budget`, `extra_file`, `macosx_junk` (passes).

**Out of scope:** UI dialogs (S5), the wallpaper loading packages (S3).

**Verification gate**
- JVM: every fixture produces its **exact** code (table-driven test). `GlslLogParser` gets the right line from recorded Adreno, Mali, PowerVR and Mesa logs. `ValueResolver` cases (clamp, unknown key, enum by label, type mismatch).
- Instrumented: `valid_full` installs, a second import with the same id asks to replace and swaps atomically (directory contents verified), `compile_error_line_12` reports `line == 12` with an excerpt, a missing `preview.webp` produces a right-side-up `360×640` auto-generated thumbnail (verified via top-vs-bottom gradient shader), an injected low `TrialBudget` triggers `E712` deterministically, and a forced exception mid-pipeline leaves no `.staging`/`.trash` behind.
- Validator sentinel: a test writes `validating.json`, then calls `PackageStore.startupCleanup()` → that hash is flagged E701.
- **Port readiness note:** once the local web *EVENT HORIZON* prototype is ported to the locked single-pass + 2D equirectangular `.vtr` contract, validate it against this pipeline on Adreno and Mali hardware (tracked in Strike 7 release gate; does not block Strike 2 merge).

---

### Strike 3: `WallpaperService`, process isolation & config sync

**Goal:** Vitro works as a system live wallpaper in `com.izakfoster.vitro:wallpaper`, renders the active package, reloads on atomic config + explicit broadcast without restarting, uses zero `SharedPreferences`, and survives every failure case without crashing.

**Scope / files:** `core/VitroActions.kt`; `wallpaper/VitroWallpaperService.kt` (`android:process=":wallpaper"`, `BIND_WALLPAPER`), `VitroEngine.kt` (lifecycle → `RenderThread`, sync destroy/redraw, `setTouchEventsEnabled(false)`, `setOffsetNotificationsEnabled(true)`, `onComputeColors`, `onTrimMemory` → free FBOs), `CrashSentinel.kt`, `res/xml/vitro_wallpaper.xml` (thumbnail, description, `settingsActivity`); `data/SettingsStore.kt`, `ActiveConfigStore.kt`, `ConfigSync.kt` (explicit `ACTION_RELOAD_CONFIG` `BroadcastReceiver` with `RECEIVER_NOT_EXPORTED` + `FileObserver(File, MOVED_TO)` + gate-open `lastModified` backstop), `WallpaperStatusStore.kt` (atomic write + `ACTION_STATUS_UPDATED`), `PresetStore.kt`. Debug-only harness buttons: "Write active.json + signal reload for `<installed id>`", "Open live wallpaper picker".

**Out of scope:** sensors, lock signals, governor (S4: uniforms stay at neutral values: gyro 0, scroll 0.5, lock 1, pulse 0). Production UI.

**Verification gate**
- JVM: atomic write (a simulated crash between tmp and rename keeps the old file intact), stale-revision ignore, duplicate-signal dedupe (broadcast + `MOVED_TO` with same revision → single reload), `active.json` round-trip.
- Instrumented: cross-process test — UI process writes `active.json` and broadcasts `ACTION_RELOAD_CONFIG` with `setPackage`; `:wallpaper` observes `appliedRevision` in `wallpaper_status.json` within 1 s. Verify `shared_prefs/` directory does not exist.
- **Manual failure matrix** on a physical device (logcat evidence in the PR):
  1. Set Vitro with zero packages → Safe renderer, no crash.
  2. Switch packages via config + reload signal → no black frame (screen recording).
  3. Delete the active package directory → Safe + `wallpaper_status = SAFE_MODE`.
  4. A package whose shader fails to compile on load (hand-edited after install) → previous program kept + `ERROR`.
  5. `adb shell am crash` / kill the **UI** process → `:wallpaper` keeps rendering uninterrupted.
  6. A planted `render_sentinel.json` → next service start skips the package.
  7. Rotation/fold → resize with no context rebuild (log counter).
  8. Screen off → zero frames rendered (frame counter flat in logs).
  9. System preview + live engine at the same time → both render, no shared-GL crash.
- The system never reverts the wallpaper to default during the matrix.

---

### Strike 4: Signals: unlock, motion, scroll, power governor

**Goal:** every engine uniform is live, smooth and correct across lock flows, sensors and power states.

**Scope / files:** `signals/LockSignal.kt`, `MotionFilter.kt`, `MotionSource.kt`, `ScrollSmoother.kt`, `PowerGovernor.kt`, `PowerSource.kt`; `wallpaper/SystemSignals.kt` (service-scoped dynamic receivers using `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)` for `SCREEN_ON/OFF`, `USER_PRESENT`, `BATTERY_CHANGED`, `POWER_SAVE_MODE_CHANGED`; thermal listener), engine wiring of `UniformInputs`, and `uTime` wrap policy (B6) in `Renderer`.

**Out of scope:** UI for settings (S5). The Studio simulate button (S6) uses the same `LockSignal.simulateUnlock()` API defined here.

**Verification gate**
- JVM (fake clock), `LockSignal`:
  - (a) keyguard visible → unlock → pulse starts immediately
  - (b) unlock with the wallpaper hidden on keyguard → pulse starts on the first visible frame
  - (c) unlock into an app, then go home 10 s later → no pulse, `uLockState = 1`
  - (d) duplicate `USER_PRESENT` within 2 s → a single pulse
  - (e) screen off mid-pulse → state `Off`, values 0
  - (f) the pulse curve peaks at `t = 0.3 s` and is 0 at `1.5 s`
- `MotionFilter`: a held 15° tilt decays to < 5% of its peak after 10 s (recentering). No jump on gate re-open. Rotation remap for all four rotations.
- `ScrollSmoother`: a launcher sending a constant offset → stays 0.5.
- `PowerGovernor`: the full hysteresis table (20% → Battery, 22% stays, 25% restores, charging restores, thermal rules).
- Manual: 20 lock/unlock cycles with a test package that visualizes `uLockState`/`uUnlockPulse` as bars, recorded on **Pixel + Samsung One UI** (+ Xiaomi if available), with no missed or doubled pulses. The sensor is unregistered while invisible (`dumpsys sensorservice`). Battery saver toggles the tier live.

---

### Strike 5: UI shell, Library (import flows) & Settings

**Goal:** the production app UI except Studio. Users can import, manage and configure.

**Scope / files:**
- Read `.agent/skills/frontend-design.md` and populate `DESIGN_SPEC.md` with Vitro's Dark Obsidian Glass tokens (high-level visual direction only — no rigid pixel micromanagement; ignore web-only skills).
- `ui/nav/*` (3 destinations), `ui/library/LibraryScreen.kt` + `LibraryViewModel.kt` (packages grid, Saved Presets tab with orphan state, empty state, wallpaper-status banner), `ui/common/ImportSummarySheet.kt`, `ImportErrorDialog.kt` (excerpt + Copy report), `ReplaceConfirmDialog.kt`.
- `MainActivity` (`android:launchMode="singleTop"`): handle `VIEW`/`SEND`/`SEND_MULTIPLE` `.vtr` intents in **both `onCreate` and `onNewIntent`** (consuming each intent once so rotation doesn't re-trigger import), MIME set from E4, immediate staging copy, content sniffing, SAF `OpenMultipleDocuments("*/*")`, export via `CreateDocument`.
- `ui/settings/SettingsScreen.kt` + `SettingsViewModel.kt` (all §7 settings writing `settings.json` + broadcasting `ACTION_RELOAD_CONFIG`, storage list with sizes); `ui/theme/` finished (glass surface modifier: tint + hairline + grain); thumbnail LRU decoder (`ImageDecoder`).

**Out of scope:** Studio (S6). Visual polish beyond the guardrails.

**Verification gate**
- Compose UI tests: empty state shows and Import is reachable. An import of `compile_error_line_12` shows a dialog containing "12" and the excerpt. Replacing a package shows the confirm dialog. Settings changes are written atomically to `settings.json` and emit `ACTION_RELOAD_CONFIG`.
- Manual: "Open with" from Files, Chrome downloads, and one messenger share (both cold start and while Vitro is already open) → all reach the single `MainActivity` and importer without spawning a duplicate Activity. A non-`.vtr` file gets a friendly rejection. Screenshots of phone portrait, tablet landscape, and an unfolded foldable for each screen, reviewed against `DESIGN_SPEC.md` and the §7 anti-slop list.

---

### Strike 6: Studio, dynamic controls, presets & diagnostics

**Goal:** a full-screen live preview with controls generated from the manifest. Save Preset and Set as Wallpaper are wired end to end.

**Scope / files:** `ui/studio/StudioScreen.kt`, `StudioViewModel.kt` (owns Studio `RenderThread`, releases it in `onCleared()`, pushes conflated `StudioState` → `RenderThread.applyConfig`), `PreviewSurface.kt` (`AndroidExternalSurface` attaches/resizes/detaches `Surface` on ViewModel's `RenderThread`, preserving `EGLContext`/program/textures across configuration changes), `controls/ParamControls.kt` (float/color/bool/enum + Engine group + preset chips + reset), `controls/ColorPickerSheet.kt` (HSV + hex), `DiagnosticsOverlay.kt` (§6.4 + Simulate unlock), Set-as-Wallpaper flow (G4 detection → atomic write `active.json` + `ACTION_RELOAD_CONFIG` → picker intent only if Vitro isn't already active), Save Preset (name sheet → `PresetStore`), adaptive bottom-sheet vs. side-pane layouts.

**Out of scope:** any new engine feature, touch interaction on the preview, scroll simulation.

**Verification gate**
- Compose UI tests from `valid_full`: exactly one control per param with the right widget type, enum with > 4 options → menu, reset restores the default, saving a preset creates a file whose `uniformOverrides` match the edited values and stores the enum by label.
- Instrumented: after "Set as Wallpaper" with Vitro already active, `:wallpaper`'s `appliedRevision` matches within 1 s and no system UI appears.
- Manual: slider dragging keeps preview FPS within 10% of an idle preview (no disk I/O during drag, verified by StrictMode in debug). Rotate/fold mid-edit → state and renderer kept. Simulate unlock plays the package's choreography.

---

### Strike 7: Hardening, performance & release readiness

**Goal:** a shippable signed v1.0 on GitHub Releases with docs for creators.

**Scope / files:** R8 enabled for release (`proguard-rules.pro` only if a rule proves necessary), `.github/workflows/release.yml` (on tag `v*`: build, sign **if** keystore secrets exist (`VITRO_KEYSTORE_B64`, `VITRO_KEY_ALIAS`, `VITRO_KEY_PASSWORD`, `VITRO_STORE_PASSWORD`), otherwise upload an unsigned artifact; attach APK + SHA-256 to the GitHub Release), backup rules (§2.6), StrictMode in debug only, `README.md`, `docs/VTR_SPEC.md` (generated from §2: schema, header, limits, error codes), `CREATOR_PROMPT.md` (template for AI generation: canonical header, procedural-noise guidance, single-pass constraint, 2D equirectangular `atan` seam note, "paste the Copy report back" loop), `CHANGELOG.md`. No native libraries means 16 KB page alignment doesn't apply (confirm with `zipalign -c -P 16` anyway).

**Out of scope:** Play Store listing, new features, localization beyond English strings in `strings.xml`.

**Verification gate**
- The tagged RC produces a signed release APK in CI. It installs over nothing (clean) and over the RC-1 debug build (upgrade path for `filesDir` data).
- Device matrix (at least 1 Adreno, 1 Mali, 1 Xclipse or a tablet; API 30 + 34 + 36): the S3 failure matrix and S4 lock matrix pass again on release builds. The ported single-pass *EVENT HORIZON* `.vtr` runs at Battery/Balanced/Ultra with recorded effective FPS. A 1-hour home-screen soak at Balanced shows no memory growth (`dumpsys meminfo` start vs. end within 5%) and the governor engages under induced battery saver.
- Lint: zero errors. Warnings triaged in `docs/LINT_BASELINE.md`.
- APK contains **zero** `.vtr` packages (`unzip -l` check in CI) and zero `SharedPreferences` usage.
