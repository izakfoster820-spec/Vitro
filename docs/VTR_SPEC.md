# Vitro `.vtr` Package Specification (Schema 1)

Authoritative creator reference for Vitro v1.1 `.vtr` live shader wallpaper packages (100% backward compatible with v1.0.0 packages).

## 1. Archive Layout

A `.vtr` package is a standard ZIP archive (deflate or store) with these root-level entries:

```text
<anything>.vtr            (ZIP; deflate or store)
├── manifest.json         REQUIRED
├── scene.frag            REQUIRED  GLSL ES 3.00, UTF-8, LF or CRLF
├── preview.webp          OPTIONAL  (auto-generated at import if absent)
├── assets/               OPTIONAL  (v1.1 slot textures)
│   └── <name>.png|.webp  name: [a-z0-9_-]{1,48}
└── textures/             OPTIONAL  (v1.0/v1.1 textures)
    └── <name>.png|.webp  name: [a-z0-9_-]{1,48}
```

- Silently ignored: `__MACOSX/**`, `**/.DS_Store`.
- **Any other entry is rejected (`E104`).** Do not wrap files inside an extra parent folder.
- Paths containing `..`, leading `/`, `\`, NUL bytes, or escaping extraction root are rejected (`E105`).
- Duplicate entries after normalization are rejected (`E106`).

## 2. `manifest.json` Schema (Schema 1)

Strict JSON decoding is enforced (`ignoreUnknownKeys = false`): **any unknown key in any object is rejected with `E202`.**

### Complete Example (v1.1.0 slot textures)

```json
{
  "schema": 1,
  "id": "event-horizon",
  "name": "Event Horizon",
  "version": "1.1.0",
  "author": "Studio Name",
  "description": "Kerr black hole with a relativistic accretion disk.",
  "license": "CC-BY-4.0",

  "post": {
    "exposure": 1.0,
    "tonemap": "aces",
    "bloom": { "enabled": true, "threshold": 1.0, "knee": 0.5, "intensity": 0.6, "radius": 0.85 }
  },

  "textures": [
    {
      "slot": 0,
      "path": "assets/girl_open.webp",
      "filter": "linear",
      "wrap": "clamp"
    }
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

### Field Rules

| Field | Rule | Default | Error Code |
|---|---|---|---|
| `schema` | Required integer. Only `1` is supported (`> 1` requires a newer Vitro). | — | `E201` |
| *any object* | Unknown keys are forbidden (`ignoreUnknownKeys = false`). | — | `E202` |
| `id` | Required string matching `^[a-z0-9][a-z0-9._-]{2,63}$`. Also used as the install directory name. | — | `E204` |
| `name` | Required non-blank string, 1–48 characters. | — | `E204` |
| `version` | Required non-blank string, 1–16 characters (display only). | — | `E204` |
| `author` | Optional string. | omitted | `E204` |
| `description` | Optional string, ≤ 280 characters. | omitted | `E204` |
| `license` | Optional string. | omitted | `E204` |
| `post.exposure` | Finite float in `[0.1, 8.0]`. | `1.0` | `E205` |
| `post.tonemap` | `"aces"` (Hill fit) or `"filmic"` (Hable). | `"aces"` | `E205` |
| `post.bloom.enabled` | Boolean. | `true` | `E205` |
| `post.bloom.threshold` | Finite float in `[0.0, 16.0]`. | `1.0` | `E205` |
| `post.bloom.knee` | Finite float in `[0.0, 1.0]`. | `0.5` | `E205` |
| `post.bloom.intensity` | Finite float in `[0.0, 4.0]`. | `0.5` | `E205` |
| `post.bloom.radius` | Finite float in `[0.0, 1.0]` (upsample blend between mips). | `0.85` | `E205` |
| `textures[]` (v1.1 slot) | Optional array, ≤ 4 entries. Bound as `uTex0`..`uTex3` (`sampler2D`) and `uTex0Size`..`uTex3Size` (`vec2`). Cannot mix slot and legacy schemas in one manifest. | `[]` | `E209` |
| `textures[].slot` | Required unique integer in `0..3`. | — | `E209` |
| `textures[].path` | Required path directly under `assets/` or `textures/` (`.png` or `.webp`), must exist in archive and pass traversal checks. | — | `E209` |
| `textures[].colorSpace` | Optional in v1.1 slot mode: `"srgb"` or `"linear"`. | `"srgb"` | `E209` |
| `textures[].filter` | `"linear"` or `"nearest"`. | `"linear"` | `E209` |
| `textures[].wrap` | `"clamp"`, `"repeat"`, or `"mirror"`. | `"clamp"` | `E209` |
| `textures[].mipmaps` | Optional boolean (generated on GPU at upload). Defaults to `false` for slot textures to save VRAM on mid-range GPUs. | `false` | `E209` |
| `textures[]` (v1.0 legacy) | Backward-compatible array, ≤ 8 entries: required `uniform` (`^t[A-Z][A-Za-z0-9]{0,30}$`), `file` (`textures/<name>.png\|.webp`), required `colorSpace` (`"srgb"` \| `"linear"`), optional `filter` (`"linear"`), `wrap` (`"clamp"`), `mipmaps` (`true`). | `[]` | `E209` |
| `params[]` | Array, ≤ 32 entries. | `[]` | `E206` |
| `params[].id` | Required, unique, matches `^p[A-Z][A-Za-z0-9]{0,30}$`. | — | `E206` |
| `params[].label` | Required non-blank string, 1–32 characters. | — | `E206` |
| `params[].group` | Optional non-blank string, 1–24 characters (Studio UI section). | omitted | `E206` |
| `float` param | `default`, `min`, `max` required finite numbers (`min < max`, `min <= default <= max`); optional `step > 0`. GLSL: `uniform float`. | — | `E206` |
| `color` param | `default` required sRGB hex matching `^#[0-9A-Fa-f]{6}$`. GLSL: `uniform vec3` (engine converts to **linear RGB**). | — | `E206` |
| `bool` param | `default` required boolean. GLSL: `uniform bool` (uploaded via `glUniform1i`). | — | `E206` |
| `enum` param | `options` required array of 2–12 unique non-blank strings (1–24 chars); `default` must match an option. GLSL: `uniform int` = 0-based option index. | — | `E207` |
| `presets[]` | Array, ≤ 16 entries; `name` required, unique, non-blank, 1–48 chars; `values` object may only reference declared params with valid typed values (omitted params use defaults). | `[]` | `E208` |

## 3. `scene.frag` Contract

### Canonical Header

```glsl
#version 300 es
precision highp float;
precision highp int;

// ---- Vitro engine uniforms (declare only the ones you use) ----
uniform float uTime;         // visible seconds, [0, 14400); wraps only while invisible
uniform float uScreenOnTime; // seconds since screen wake (ACTION_SCREEN_ON / visible after off), [0, 3600]
uniform vec2  uResolution;   // scene buffer size in px (already tier-scaled)
uniform vec2  uGyro;         // [-1,1]^2  x=yaw(right +), y=pitch(up +); recentered, sensitivity applied
uniform vec2  uPhysics;      // [-1,1]^2  slightly overdamped spring-damper driven by gyro velocity
uniform float uScroll;       // [0,1]; 0.5 when unavailable/disabled/preview
uniform float uLockState;    // 0 = locked/screen off … 1 = unlocked (eased over 0.8 s)
uniform float uUnlockPulse;  // 0→1→0 over 1.5 s on unlock, else 0
uniform int   uQuality;      // 0 Battery, 1 Balanced, 2 Ultra (EFFECTIVE tier)

// ---- Optional v1.1 slot textures (declare only slots listed in manifest.json) ----
// uniform sampler2D uTex0;     // slots 0..3
// uniform vec2      uTex0Size; // pixel dimensions (w, h); (0, 0) when unbound

// ---- Package params / legacy v1.0 textures: names must match manifest.json ----
uniform float pDiskGlow;
uniform vec3  pDiskTint;     // linear RGB
// uniform sampler2D tPlasma; // legacy v1.0 mode only

in vec2 vUv;                 // optional; [0,1]^2, origin bottom-left
out vec4 fragColor;          // REQUIRED; rgb = linear HDR radiance >= 0; alpha ignored

void main() { /* ... */ }
```

### Enforced Source & Reflection Rules

1. First non-empty line must be exactly `#version 300 es` (`E301`). No duplicate `#version` (`E302`). **No `#extension`** directives (`E303`). Valid UTF-8, ≤ 128 KB (`E304`).
2. Must compile and link against Vitro's fixed fullscreen-triangle vertex shader providing `out vec2 vUv` (`E401`, `E402`).
3. Uniform reflection (`glGetActiveUniform` across **active** uniforms):
   - Unknown `u*` engine uniform or wrong type (`uTex0`..`uTex3` must be `sampler2D`; `uTex0Size`..`uTex3Size` must be `vec2`) → `E501`.
   - `uTexN`/`uTexNSize` referencing an undeclared slot, `p*`/`t*` uniform missing from `manifest.json`, or any uniform without a valid `u*`/`p*`/`t*` prefix → `E502`.
   - Manifest parameter/texture GLSL type mismatch → `E503`.
   - Declared `p*` parameter or legacy `t*` texture unused in `scene.frag` → non-blocking warning **`W510`**.
   - **Slot-based `uTex0`..`uTex3` and `uTex0Size`..`uTex3Size` are always optional in shaders and never trigger `W510`.**
4. Exactly one fragment output: `out vec4 fragColor;` bound to location 0 (`E504`).

### Unlock & Wake Choreography

Vitro supplies signals (`uLockState`, `uUnlockPulse`, `uScreenOnTime`, `uPhysics`). Each package decides how (or whether) to respond:
- `uScreenOnTime` resets to `0.0` on `ACTION_SCREEN_ON` or when returning to visibility after screen-off, increments smoothly while visible, and clamps to `3600.0`. In Studio, **Simulate wake** resets `uScreenOnTime` to preview wake animations.
- `uPhysics` runs a zero-allocation CPU-side spring-damper driven by gyroscope velocity (`deltaGyro / dt`), tuned slightly overdamped (`ζ = 1.10`) for natural settling without rubbery bounce, clamped to `[-1.0, 1.0]`.

## 4. Textures: `srgb` vs. `linear` & Equirectangular Seams

### Color Space & Decode Rules

- **`srgb`** (default for v1.1 slot textures): Use for albedo, artwork, plasma, skyboxes, and color ramps authored in sRGB. Uploaded as `GL_SRGB8_ALPHA8` so hardware sampling yields linear values.
- **`linear`**: Use for data textures (noise, LUTs, normal/roughness/height maps, masks). Decoded with `inPreferredColorSpace = null`, `inScaled = false`, `inPremultiplied = false` so RGB channels stay untouched even when `alpha < 255`. Uploaded as `GL_RGBA8`.
- Uploaded directly via `ByteBuffer` + `GLES30.glTexImage2D` (never `GLUtils.texImage2D`).
- All textures are 8-bit per channel PNG or WebP (`E603`).

### 2D Equirectangular Skybox `atan` Mipmap Seam

Vitro strictly supports `sampler2D` (no cubemaps). When mapping a 3D direction `dir` onto a 2D equirectangular texture using `u = atan(dir.z, dir.x) / (2.0 * PI) + 0.5`, `u` wraps discontinuously across `-π ↔ +π`. With `mipmaps: true`, standard `texture()` computes huge screen-space `dFdx`/`dFdy` across that seam and selects the blurriest mip level, creating a visible vertical stripe.

Avoid the seam with `textureGrad()` using continuous unwrapped derivatives (or sample an explicit mip with `textureLod()`):

```glsl
vec2 dirToEquirect(vec3 d) {
    float u = atan(d.z, d.x) * 0.15915494 + 0.5;
    float v = asin(clamp(d.y, -1.0, 1.0)) * 0.31830989 + 0.5;
    return vec2(u, v);
}

vec3 sampleEquirect(sampler2D tex, vec3 d) {
    vec2 uv = dirToEquirect(d);
    vec2 dx = dFdx(uv);
    vec2 dy = dFdy(uv);
    // Unwrap horizontal derivative spike across the 0 <-> 1 seam
    dx.x -= floor(dx.x + 0.5);
    dy.x -= floor(dy.x + 0.5);
    return textureGrad(tex, uv, dx, dy).rgb;
}
```

## 5. Import Limits & Trial Render Budget

| Limit | Value | Code |
|---|---|---|
| Staged archive size | ≤ 64 MB | `E101` |
| Total uncompressed size (stream-counted) | ≤ 128 MB | `E102` |
| Archive entries | ≤ 48 | `E103` |
| Per-entry compression ratio | ≤ 200 : 1 | `E107` |
| `manifest.json` size | ≤ 64 KB, UTF-8 | `E203` |
| `scene.frag` size | ≤ 128 KB, UTF-8 | `E304` |
| Texture dimension | ≤ `min(2048, GL_MAX_TEXTURE_SIZE)` | `E601` |
| Texture file size (per asset) | ≤ 16 MB | `E602` |
| Total decoded texture memory (with mips ×4/3 when enabled) | ≤ 64 MB | `E602` |
| Texture format | PNG or WebP, 8-bit/channel | `E603` |
| Trial render resolution & frames | `360 × 640` (after 64×64 warm-up), 12 frames | — |
| Trial render median warning | `> 100 ms` (5× relaxed on software renderers) | `W711` |
| Trial render single-frame ceiling | `> 1000 ms` (5× relaxed on software renderers) | `E712` |

If `preview.webp` is absent from the archive, Vitro captures the post-processed composite frame from the `360 × 640` trial render, flips rows vertically from OpenGL bottom-left to Bitmap top-left origin, and writes `preview.webp` into the staging folder before the atomic install rename.

## 6. Error & Warning Code Reference

| Code | Stage | Severity | Meaning |
|---|---|---|---|
| `E100` | `ARCHIVE` | Error | Missing, unreadable, corrupt ZIP archive, or I/O failure while reading/hashing. |
| `E101` | `ARCHIVE` | Error | Archive exceeds the 64 MB staged size limit. |
| `E102` | `ARCHIVE` | Error | Streamed uncompressed total exceeds 128 MB. |
| `E103` | `ARCHIVE` | Error | Archive contains more than 48 entries. |
| `E104` | `ARCHIVE` | Error | Unexpected entry path outside the `.vtr` whitelist. |
| `E105` | `ARCHIVE` | Error | Unsafe path (`..`, absolute path, `\`, or escapes extraction directory). |
| `E106` | `ARCHIVE` | Error | Duplicate entry after path normalization. |
| `E107` | `ARCHIVE` | Error | Entry compression ratio exceeds 200:1. |
| `E108` | `ARCHIVE` | Error | Required file (`manifest.json` or `scene.frag`) missing from archive. |
| `E200` | `MANIFEST` | Error | Invalid JSON syntax, non-object root, or manifest serialization decode failure. |
| `E201` | `MANIFEST` | Error | Missing, invalid, or unsupported `schema` version (`> 1` requires newer Vitro). |
| `E202` | `MANIFEST` | Error | Unknown key in any manifest object (`ignoreUnknownKeys = false`). |
| `E203` | `MANIFEST` | Error | `manifest.json` exceeds 64 KB or is not valid UTF-8. |
| `E204` | `MANIFEST` | Error | Invalid top-level metadata (`id`, `name`, `version`, `author`, `description`, `license`). |
| `E205` | `MANIFEST` | Error | Invalid `post` or `post.bloom` configuration or out-of-range value. |
| `E206` | `MANIFEST` | Error | Invalid `params[]` array, common field, or `float`/`color`/`bool` parameter definition. |
| `E207` | `MANIFEST` | Error | Invalid `enum` parameter (`options` count/uniqueness/length or `default` not in `options`). |
| `E208` | `MANIFEST` | Error | Invalid `presets[]` entry (count, name, unknown param ref, or invalid typed value). |
| `E209` | `MANIFEST` | Error | Invalid `textures[]` entry (count, mixed slot/legacy schema, `slot` 0..3/duplicate, missing/unsafe `path`/`file`, `uniform`, `colorSpace`, `filter`, `wrap`, `mipmaps`). |
| `E301` | `SOURCE` | Error | Empty `scene.frag` or first non-empty line is not exactly `#version 300 es`. |
| `E302` | `SOURCE` | Error | Duplicate `#version` directive. |
| `E303` | `SOURCE` | Error | Prohibited `#extension` directive. |
| `E304` | `SOURCE` | Error | `scene.frag` exceeds 128 KB or is not valid UTF-8. |
| `E401` | `COMPILE` | Error | GLSL vertex or fragment shader compilation failed (includes parsed line/excerpt). |
| `E402` | `LINK` | Error | Shader program linking failed. |
| `E501` | `REFLECT` | Error | Unknown `u*` engine uniform or wrong GLSL type (including `uScreenOnTime`, `uPhysics`, `uTex0`..`uTex3`, `uTex0Size`..`uTex3Size`). |
| `E502` | `REFLECT` | Error | Undeclared `uTexN`/`uTexNSize` slot, undeclared `p*`/`t*` uniform, or uniform without a valid `u*`/`p*`/`t*` prefix. |
| `E503` | `REFLECT` | Error | Active `p*`/`t*` uniform GLSL type does not match `manifest.json`. |
| `E504` | `REFLECT` | Error | Fragment output must be exactly one `out vec4 fragColor;` bound to location 0. |
| `E601` | `TEXTURE` | Error | Texture dimensions exceed `min(2048, GL_MAX_TEXTURE_SIZE)`. |
| `E602` | `TEXTURE` | Error | Texture file exceeds 16 MB or total decoded texture memory (with mips ×4/3 when enabled) exceeds 64 MB. |
| `E603` | `TEXTURE` | Error | Texture file missing, unsafe path, invalid PNG/WebP, non-8-bit/channel, invalid dimensions, or decode failure. |
| `E700` | `TRIAL` | Error | Unexpected import error or atomic package replace failure. |
| `E701` | `TRIAL` | Error | Archive hash previously crashed the GPU driver (`state/validating.json` sentinel). |
| `E702` | `TRIAL` | Error | GL validation context init failure, interruption, or trial render setup failure. |
| `E712` | `TRIAL` | Error | Trial render single frame exceeded `maxSingleFrameMs` (default 1000 ms; 5× relaxed on software renderers). |
| `W510` | `REFLECT` | Warning | Declared parameter or legacy `t*` texture is unused in `scene.frag` (import allowed; never emitted for `uTex0`..`uTex3`). |
| `W711` | `TRIAL` | Warning | Trial render median frame time exceeded `warnMedianMs` (default 100 ms; 5× relaxed on software renderers; import allowed). |

## 7. Reference Sample (`samples/hello-vitro/`)

A minimal procedural HDR reference package lives in [`samples/hello-vitro/`](../samples/hello-vitro/) (kept outside the app APK per the empty-APK policy). It demonstrates:
- `manifest.json` schema 1 with `post.bloom`, `float`/`color`/`bool`/`enum` params, and 2 built-in presets.
- `scene.frag` using `uTime`, `uResolution`, `uGyro`, `uScroll`, `uLockState`, `uUnlockPulse`, and `uQuality`.

Package it from inside `samples/hello-vitro/`:

```bash
zip -r ../../hello-vitro.vtr manifest.json scene.frag
```
