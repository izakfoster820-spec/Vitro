# Design Specification

## 1. Subject & Direction
- **Product / Subject Matter:** Vitro is a native Android live shader wallpaper library and studio powered by OpenGL ES 3.0 (`#version 300 es`). Users import `.vtr` shader packages, inspect errors with actionable line-level diagnostics, configure performance/motion settings, and manage installed packages and saved presets.
- **Target Audience & Screen:** Android 11+ (`minSdk = 30`) phone portrait, tablet landscape, and unfolded foldables (`currentWindowAdaptiveInfo()`). Built in native Kotlin + Jetpack Compose (Material 3).
- **Aesthetic Direction / Vibe:** **Dark Obsidian Glass** — dark-only monochrome obsidian chrome with translucent tinted surfaces, hairline 1 dp low-alpha borders, and subtle static film grain. Shader artwork and preview thumbnails are the sole source of color. Dynamic color (Material You) is disabled.
- **Visual Direction:** Quiet, high-precision technical utility. No decorative chrome, no neon/glow accents, no backdrop blur, no Haze.

## 2. Color Palette (Named Hex Values)
- **3-Step Monochrome Tonal Depth:**
  - **Canvas:** `#09090B` (root app background, dark-only, opaque across every destination)
  - **Control Track:** `#0D0E12` (recessed track for segmented pill switchers, switches, and hex input wells)
  - **Surface:** `#111216` (obsidian glass section containers, sheets, dialogs)
  - **Surface Elevated:** `#1C1D24` (resting interactive controls, secondary buttons, dropdown menus)
  - **Surface Selected:** `#22232A` (elevated smoky obsidian glass active fill for segmented pills, preset chips, and active HUD toggles — paired with `Hairline Border Strong` and `Specular Highlight`; replaces harsh solid `#FFFFFF` blocks)
- **Translucent Glass & Overlays:**
  - **Glass Tint:** `#E0111216` (88% alpha translucent obsidian glass)
  - **Glass Scrim:** `#CC09090B` (80% alpha contrast backing behind preview HUD pills, active badges, and `DiagnosticsOverlay`)
- **Hairlines & Specular Highlight:**
  - **Hairline Subtle / Border:** `#14FFFFFF` (8% white, `1.dp` container borders and internal row dividers)
  - **Hairline Control:** `#29FFFFFF` (16% white, `1.dp` resting interactive control borders)
  - **Hairline Border Strong:** `#38FFFFFF` (22% white, `1.dp` active/selected borders)
  - **Specular Highlight:** `#24FFFFFF` (`1.px` top-edge inner highlight on elevated smoky obsidian glass)
- **Primary CTA & Slider Tracks:**
  - **Primary CTA:** `#EAECEF` fill with `#09090B` label/icon — reserved **strictly** for the single primary action per screen (`Import`, `Set as wallpaper`, dialog confirm)
  - **Slider Track Active / Inactive:** `#D4D6DC` active fill over `#1FFFFFFF` (12% white) inactive track
- **Text:**
  - **Primary Text:** `#F4F4F6` (contrast ≥ 16:1 on `#111216`)
  - **Secondary Text:** `#A1A1AA` (contrast ≥ 6.6:1 on `#111216`, ≥ 7.3:1 on `#09090B`)
  - **Muted Text:** `#71717A` (non-essential structural ticks/dimmed default reset icons only; body/label text uses Secondary or Primary for ≥ 4.5:1)
- **Semantic (Success / Warning / Error):**
  - Success: `#22C55E` (dark-surface text `#86EFAC`)
  - Warning: `#F59E0B` (dark-surface text `#FCD34D`, container `#24F59E0B`)
  - Error: `#EF4444` (dark-surface text `#FCA5A5`, container `#26EF4444`)

## 3. Typography
- **UI Chrome & Body Font:** System `FontFamily.SansSerif` with clear weight and size hierarchy (`Medium` for headings/controls/labels, `Normal` for body copy). Counts in tab labels (`Packages (N)`) use `fontFeatureSettings = "tnum"` (`ObsidianTabularLabelStyle`).
- **Monospace Font:** System `FontFamily.Monospace` with `fontFeatureSettings = "tnum"` (`ObsidianMonoStyle`) strictly for GLSL source excerpts, error codes, hex values, storage sizes, diagnostics metrics, and numeric slider readouts so numbers never jitter horizontally while scrubbing.
- **Smart Numeric Formatting:** Float readouts adapt decimal precision to `step` and parameter range (`1.00`, `0.55`, `16.0`, or integer when `step >= 1f`; `1.0×` for gyroscope sensitivity — never 4 trailing zeros).
- **Type Scale:**
  - `headlineMedium`: `26.sp` / `32.sp` line height / `-0.4.sp` tracking (`Medium`)
  - `headlineSmall`: `20.sp` / `26.sp` line height / `-0.2.sp` tracking (`Medium`)
  - `titleMedium`: `16.sp` / `22.sp` line height (`Medium`)
  - `titleSmall`: `14.sp` / `20.sp` line height (`Medium`)
  - `bodyMedium`: `15.sp` / `22.sp` line height (`Normal`)
  - `bodySmall`: `13.sp` / `18.sp` line height (`Normal`)
  - `labelLarge`: `14.sp` / `20.sp` line height (`Medium`)
  - `labelMedium`: `12.sp` / `16.sp` line height (`Medium`)
  - `ObsidianMonoStyle`: `12.sp` / `18.sp` line height (`Monospace`, `Normal`, `tnum`)
- **Alignment & Casing:** Left-aligned by default (avoid centered body paragraphs except compact empty-state copy). Sentence case everywhere — no ALL-CAPS eyebrow labels above headings, no middle-dot metadata concatenation.

## 4. Layout, Components & Motion
- **Spacing Unit:** 4 dp / 8 dp grid.
- **Adaptive Margins & Grid:** Decisions come from `currentWindowAdaptiveInfo()`.
  - Compact width: `16.dp` horizontal padding, `2` package grid columns.
  - Medium width: `24.dp` horizontal padding, `3` package grid columns, `720.dp` max width for centered Settings column.
  - Expanded width: `32.dp` horizontal padding, `4` package grid columns, `720.dp` max width for centered Settings column.
- **Corner Radius:** Small `10.dp` (buttons, inputs, segmented controls) | Medium `14.dp` (section containers, banners) | Tile `16.dp` (full-bleed `PackageTile`, empty-state emblem) | Large `20.dp` (dialogs, bottom sheets).
- **Elevation / Depth:** Flat monochrome surfaces (`#111216` section containers, `#22232A` smoky active pills) with tiled static 64×64 monochrome noise grain (`alpha = 0.024f–0.028f`), `1.dp` hairline borders, and optional `1.px` top-edge inner specular highlight. Zero backdrop blur, zero Haze, zero drop shadows, zero card-inside-card nesting (use internal `1.dp` `HairlineSubtle` dividers between rows inside a section container).
- **Signature Instrument Controls:**
  - **Obsidian Glass Segmented Pill Switchers:** Recessed `#0D0E12` track with `HairlineSubtle` border and `#22232A` smoky glass active pill (`LibraryTabs`, `TierSelector`, `<= 4`-option enum parameters).
  - **Custom `VitroSlider`:** `3.dp` rounded track, subtle vertical default-value tick mark, and `14.dp` circular thumb (scaling to `16.dp` on drag) with dark contrast ring inside a `48.dp` touch target and full `ProgressBarRangeInfo` accessibility semantics.
  - **Full-Bleed `PackageTile`:** `16.dp` rounded obsidian frame (`3:4`), synchronous frame-0 thumbnail cache lookup, subtle monochrome black-to-transparent bottom legibility scrim over artwork, quiet top-start active pill, and bottom metadata + overflow menu.
  - **Studio Preview HUD & Pinned Footer:** Non-clipping `GlassScrim` pill controls (`Back`, `Simulate unlock`, `FPS` with active indicator dot) over live GL preview, `#111216` grouped parameter sections with subtle per-control reset icons, and pinned `Save preset` + soft-ivory `Set as wallpaper` footer.
  - **Screen Transitions:** Every destination paints opaque `#09090B` root canvas with crisp, fast (`180–190 ms`) opaque horizontal stack transitions (zero transparent ghosting).
- **Focal Element:** Shader preview artwork (`preview.webp` thumbnails in Library; live GL surface in Studio). Everything surrounding it stays monochrome and quiet.

## 5. Visual Constraints & Anti-Patterns (§7 Anti-Slop Guardrails)
- No colored gradients, glows, or neon on UI chrome (only strictly monochrome black-to-transparent legibility scrims over artwork and functional HSV color-picker fields are permitted).
- No emoji in UI copy or as UI icons (use the single consistent `VitroIcons` 24 dp stroke vector set).
- No card-inside-card nesting (use spacing and 1 dp horizontal dividers inside containers).
- No decorative or looping animations (motion only communicates a state change and respects the system animator scale).
- At most one primary soft-ivory CTA (`#EAECEF`) per screen region.
- No ALL-CAPS eyebrow labels above headings.
- No placeholder lorem ipsum or marketing copy (no "Welcome to Vitro!").
- Touch targets ≥ `48.dp` on all interactive controls.
- Text contrast ≥ `4.5:1` on glass over dark or bright imagery (apply `GlassScrim` or black readability scrim under overlaid text).
- No dynamic color (Material You disabled) and no third-party UI libraries (no Coil, Glide, Haze, Hilt, Koin, or color-picker libraries).
- Implement complete UI states: Empty (calm `.vtr` explanation + single primary Import button), Loading/Importing progress, Error (`ImportErrorDialog` with source excerpt + Copy report), Warning (`W510`/`W711` on `ImportSummarySheet`), Orphaned presets, and long-text truncation (`TextOverflow.Ellipsis`).

## 6. Web Frontend
- For React / TypeScript / Web UIs, follow `.agent/skills/web-ui-libraries/SKILL.md` (`21st` MCP + React Bits).
- **Strictly forbidden** in Kotlin or Jetpack Compose projects like Vitro.