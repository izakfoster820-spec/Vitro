# Stage 2.4 — Minimal Schema 2 + Multi-Path Spike Contract

This document defines the bounded Stage 2.4 prototype contract for `schema: 2` `.vtr` packages containing two rendering paths (`high` and `lite`), backward-compatible adaptation of `schema: 1` packages, the pure JVM `SelectionPolicy` / `ResolvedRenderConfig` boundary, and elimination of `uQuality` double degradation.

Baseline: `origin/stage-2 @ 590c8670a5092ffe5070e5ca9dbd8619ef1e6bbc`  
Scope: Prototype spike only — production lifecycle, runtime path switching, thermal integration, `FrameWatchdog` expansion, and Stage 2.3b measurements remain deferred.

## 1. Minimal Schema 2 Manifest Example

```json
{
  "schema": 2,
  "id": "schema2-spike",
  "name": "Schema 2 Spike",
  "version": "1.0.0",
  "post": {
    "exposure": 1.0,
    "tonemap": "aces",
    "bloom": {
      "enabled": true,
      "threshold": 1.0,
      "knee": 0.5,
      "intensity": 0.4,
      "radius": 0.85
    }
  },
  "params": [
    {
      "id": "pAccent",
      "type": "color",
      "label": "Accent",
      "default": "#7CF6FF"
    }
  ],
  "paths": {
    "high": { "shader": "paths/high.frag" },
    "lite": { "shader": "paths/lite.frag" }
  }
}
```

## 2. Field-by-Field Contract

Existing Schema 1 root fields (`id`, `name`, `version`, `author`, `description`, `license`, `post`, `textures`, `params`, `presets`) keep their exact Schema 1 semantics and strict validation rules.

| Field | Type / Constraint | Validation Behavior |
| :--- | :--- | :--- |
| `schema` | Required integer (`1` or `2`) | Checked **first** before unknown-key validation. Missing/non-int, `< 1`, or `> 2` fails with `E201` at `schema`. |
| `paths` | Required JSON object in `schema: 2`; **forbidden** in `schema: 1` | In `schema: 1`, rejected as unknown key (`E202` at `paths`). In `schema: 2`, missing or non-object fails with `E210` at `paths`. Allowed keys: `"high"`, `"lite"` only (any other key fails with `E202` at `paths.<key>`). |
| `paths.high` | Required JSON object in `schema: 2` | Missing or non-object fails with `E210` at `paths.high`. Allowed key: `"shader"` only (any other key fails with `E202` at `paths.high.<key>`). |
| `paths.lite` | Required JSON object in `schema: 2` | Missing or non-object fails with `E210` at `paths.lite`. Allowed key: `"shader"` only (any other key fails with `E202` at `paths.lite.<key>`). |
| `paths.<name>.shader` | Required string matching `^paths/[a-z0-9_-]{1,48}\.frag$` | Invalid type/pattern fails with `E210` at `paths.<name>.shader`. When `availableFiles` is supplied, missing file fails with `E210`. `paths.lite.shader` must be distinct from `paths.high.shader` (`E210` at `paths.lite.shader`). |

### Archive Rules (`VtrArchiveReader`)

- Directory `paths/` is whitelisted alongside `textures/` and `assets/`.
- Files matching `^paths/[a-z0-9_-]{1,48}\.frag$` are whitelisted alongside `manifest.json`, `scene.frag`, `preview.webp`, and `^(assets|textures)/[a-z0-9_-]{1,48}\.(png|webp)$`.
- Archive extraction requires `manifest.json` and at least one shader (`scene.frag` or a `paths/*.frag` file), reporting `E108` otherwise.
- `ManifestValidator` enforces schema-specific archive rules when `availableFiles` is provided:
  - `schema: 1` requires `scene.frag` (`E108`) and rejects any `paths/*` entry (`E104`).
  - `schema: 2` requires both declared `paths.high.shader` and `paths.lite.shader` (`E210`) and rejects `scene.frag` or any undeclared `paths/*` entry (`E104`).

### Deliberately Omitted Speculative Fields

To keep this spike minimal, Schema 2 does **not** add:

- `minRenderScale` (not demonstrably necessary for the spike)
- Per-path `post`, `params`, or `textures` overrides
- Plugin systems, dynamic graphs, scripting, or dependency resolution
- Version negotiation fields or multi-pass metadata

## 3. Schema 1 Compatibility Behavior

- Existing Schema 1 packages (including `samples/event-horizon/event-horizon.vtr` and `samples/aether-bloom/aether-bloom.vtr`) remain completely untouched and valid as-is.
- Schema 1 strictly rejects `"paths"` with `E202` and keeps unknown root key checks intact.
- Schema 1 is adapted internally by `PackagePathAdapter` into a single-path `MultiPathPackage` containing `RenderPathId.DEFAULT` with `QualityMode.TIER_LEGACY`.
- `PackageStore.loadPackage(id)` continues to serve Schema 1 packages unchanged. `PackageStore.loadMultiPathPackage(id)` loads both Schema 1 (adapted) and Schema 2 packages into the shared `MultiPathPackage` representation.

## 4. Eliminating `uQuality` Double Degradation

In legacy Schema 1 `samples/aether-bloom/scene.frag:559`:

```glsl
int effDetail = clamp(pDetail + (uQuality - 1), 0, 2);
```

When a user selects a lower `pDetail` (e.g., `Low` / `0`) or a lighter variant while `TierProfile.BATTERY` supplies `uQuality = 0`, quality is reduced twice independently (path/preset detail **and** tier `uQuality`).

In the Stage 2.4 contract:

- **Tier** owns resource ceilings only (`fpsCap`, `renderScale`, `bloomLevels`, `maxSceneShortEdgePx`).
- **Path** owns scene implementation and its own detail level (`HIGH -> SceneQuality.HIGH (2)`, `LITE -> SceneQuality.LITE (0)`).
- **SelectionPolicy** resolves `sceneQuality` **exactly once** into `ResolvedRenderConfig`:
  - For `QualityMode.PATH_OWNED` (`schema: 2`), `sceneQuality = chosenPath.defaultSceneQuality`. Tier ceilings never subtract from or override `sceneQuality`.
  - For `QualityMode.TIER_LEGACY` (adapted `schema: 1`), `sceneQuality = effectiveTier.uQuality` (`0` / `1` / `2`), preserving Event Horizon and Aether Bloom visual behavior unchanged.
- **Renderer** executes `config.loadedPackage`, `config.ceilings`, and `config.sceneQuality` verbatim without re-deriving quality or inspecting schema versions.

## 5. Architecture Boundary Summary

| Component | Responsibility |
| :--- | :--- |
| `TierProfile` / `RenderCeilings` | Resource/performance ceilings (`fpsCap`, `renderScale`, `bloomLevels`, `maxSceneShortEdgePx`). |
| `RenderPath` / `MultiPathPackage` | Package-owned shader source(s), `qualityMode`, and `defaultSceneQuality`. |
| `SelectionPolicy` | Pure JVM policy combining `DeviceCapabilities`, selected `TierProfile`, `PathPreference`, `RuntimeHealth`, `PolicyFlags`, and `MultiPathPackage` into `SelectionResult`. Zero Android/EGL/OpenGL/GPU timing/Studio Preview inputs. |
| `ResolvedRenderConfig` | Immutable resolved output (`packageId`, `selectedPath`, `effectiveTier`, `ceilings`, `sceneQuality`, `loadedPackage`, `overrideReason`). |
| `Renderer` | Executes `ResolvedRenderConfig` via `loadResolvedConfig(...)`, `onSurfaceResized(..., ceilings)`, `renderFrame(..., config)`, and pure-JVM `planFrame(...)`. Zero schema, Tier-selection, or Path-selection logic. |

### Binding Power/Adaptation Policy Encoded in `SelectionPolicy`

1. Technical Safety and Thermal `SEVERE`/`CRITICAL` override manual selection to `BATTERY` + `LITE` even when `autoAdaptive` is `false`.
2. Auto Battery caps the maximum permitted Tier to `BATTERY` even when `autoAdaptive` is `false`, and never changes the selected Path.
3. Thermal `MODERATE` influences Tier and Path adaptation only when `autoAdaptive` is `true`.
4. Thermal `LIGHT` does not trigger adaptation.

### Deferred Items

Not implemented in Stage 2.4: Stage 2.3b device experiments, `fpsCapOverride` hooks, compile/visibility duration measurements, Studio vs Live logging, production `PowerGovernor` / `WallpaperCoordinator` / `FrameWatchdog` / `RenderThread` / `StudioViewModel` / Apply flow changes, runtime Path switching safety, thermal OS integration, and package migration.
