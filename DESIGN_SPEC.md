# Design Specification

## 1. Subject & Direction
- **Product / Subject Matter:** Vitro is a native Android live shader wallpaper library and studio powered by OpenGL ES 3.0 (`#version 300 es`). Users import `.vtr` shader packages, inspect errors with actionable line-level diagnostics, configure performance/motion settings, and manage installed packages and saved presets.
- **Target Audience & Screen:** Android 11+ (`minSdk = 30`) phone portrait, tablet landscape, and unfolded foldables (`currentWindowAdaptiveInfo()`). Built in native Kotlin + Jetpack Compose (Material 3).
- **Aesthetic Direction / Vibe:** **Dark Obsidian Glass** — dark-only monochrome obsidian chrome with translucent tinted surfaces, hairline 1 dp low-alpha borders, and subtle static film grain. Shader artwork and preview thumbnails are the sole source of color. Dynamic color (Material You) is disabled.
- **Visual Direction:** Quiet, high-precision technical utility. No decorative chrome, no neon/glow accents, no backdrop blur, no Haze.

## 2. Color Palette (Named Hex Values)
- **Canvas:** `#09090B` (primary app background, dark-only)
- **Surface:** `#121216` (opaque low-elevation surface, sheets, dialogs)
- **Surface Elevated:** `#1A1A20` (interactive resting state, input wells, segmented track)
- **Glass Tint:** `#CC121216` (80% alpha translucent obsidian glass surface)
- **Glass Scrim:** `#B309090B` (70% alpha contrast backing behind overlays/controls)
- **Hairline Border:** `#1FFFFFFF` (12% white, 1 dp)
- **Hairline Border Strong:** `#33FFFFFF` (20% white, 1 dp for focused/selected edges)
- **Primary Text / High-Emphasis Action:** `#F4F4F5` (contrast ≥ 16:1 on `#121216`)
- **Secondary Text:** `#A1A1AA` (contrast ≥ 6.6:1 on `#121216`, ≥ 7.3:1 on `#09090B`)
- **Muted Text:** `#71717A` (non-essential structural ticks/separators only; body/label text uses Secondary or Primary for ≥ 4.5:1)
- **Semantic (Success / Warning / Error):**
  - Success: `#22C55E` (dark-surface text `#86EFAC`)
  - Warning: `#F59E0B` (dark-surface text `#FCD34D`, container `#24F59E0B`)
  - Error: `#EF4444` (dark-surface text `#FCA5A5`, container `#26EF4444`)

## 3. Typography
- **UI Chrome & Body Font:** System `FontFamily.SansSerif` with clear weight and size hierarchy (`Medium` for headings/controls/labels, `Normal` for body copy).
- **Monospace Font:** System `FontFamily.Monospace` strictly for GLSL source excerpts, error codes, and numeric slider readouts.
- **Type Scale:**
  - `headlineMedium`: `26.sp` / `32.sp` line height / `-0.4.sp` tracking (`Medium`)
  - `headlineSmall`: `20.sp` / `26.sp` line height / `-0.2.sp` tracking (`Medium`)
  - `titleMedium`: `16.sp` / `22.sp` line height (`Medium`)
  - `titleSmall`: `14.sp` / `20.sp` line height (`Medium`)
  - `bodyMedium`: `15.sp` / `22.sp` line height (`Normal`)
  - `bodySmall`: `13.sp` / `18.sp` line height (`Normal`)
  - `labelLarge`: `14.sp` / `20.sp` line height (`Medium`)
  - `labelMedium`: `12.sp` / `16.sp` line height (`Medium`)
  - `ObsidianMonoStyle`: `12.sp` / `18.sp` line height (`Monospace`, `Normal`)
- **Alignment & Casing:** Left-aligned by default (avoid centered body paragraphs except compact empty-state copy). Sentence case everywhere — no ALL-CAPS eyebrow labels above headings.

## 4. Layout & Spacing
- **Spacing Unit:** 4 dp / 8 dp grid.
- **Adaptive Margins & Grid:** Decisions come from `currentWindowAdaptiveInfo()`.
  - Compact width: `16.dp` horizontal padding, `2` package grid columns.
  - Medium width: `24.dp` horizontal padding, `3` package grid columns, `680.dp` max width for Settings column.
  - Expanded width: `32.dp` horizontal padding, `4` package grid columns, `680.dp` max width for Settings column.
- **Corner Radius:** Small `10.dp` (chips, code excerpts, controls) | Medium `14.dp` (tiles, banners, menus) | Large `20.dp` (dialogs, bottom sheets).
- **Elevation / Depth:** Flat translucent surfaces (`ObsidianTokens.GlassTint`) with a tiled static 64×64 monochrome noise grain (`alpha = 0.032f`) and 1 dp hairline border (`ObsidianTokens.HairlineBorder`). Zero backdrop blur, zero Haze, zero drop shadows, zero card-inside-card nesting.
- **Focal Element:** Shader preview artwork (`preview.webp` thumbnails in Library; live GL surface in Studio). Everything surrounding it stays monochrome and quiet.

## 5. Visual Constraints & Anti-Patterns (§7 Anti-Slop Guardrails)
- No gradients, glows, or neon on UI chrome.
- No emoji in UI copy or as UI icons (use the single consistent `VitroIcons` 24 dp stroke vector set).
- No card-inside-card nesting (use spacing and 1 dp horizontal dividers inside containers).
- No decorative or looping animations (motion only communicates a state change and respects the system animator scale).
- At most one primary action per screen region.
- No ALL-CAPS eyebrow labels above headings.
- No placeholder lorem ipsum or marketing copy (no "Welcome to Vitro!").
- Touch targets ≥ `48.dp` on all interactive controls.
- Text contrast ≥ `4.5:1` on glass over dark or bright imagery (apply `GlassScrim` under overlaid text).
- No dynamic color (Material You disabled) and no third-party UI libraries (no Coil, Glide, Haze, Hilt, Koin, or color-picker libraries).
- Implement complete UI states: Empty (calm `.vtr` explanation + single primary Import button), Loading/Importing progress, Error (`ImportErrorDialog` with source excerpt + Copy report), Warning (`W510`/`W711` on `ImportSummarySheet`), Orphaned presets, and long-text truncation (`TextOverflow.Ellipsis`).

## 6. Web Frontend
- For React / TypeScript / Web UIs, follow `.agent/skills/web-ui-libraries/SKILL.md` (`21st` MCP + React Bits).
- **Strictly forbidden** in Kotlin or Jetpack Compose projects like Vitro.