# Design Specification

## 1. Subject & Direction
- **Product / Subject Matter:** [What this product is and its primary job]
- **Target Audience & Screen:** [e.g., Mobile portrait / Tablet / Desktop web]
- **Aesthetic Direction / Vibe:** [e.g., High-contrast dark utility, quiet editorial, dense data workspace]
- **Visual References:** [Attach 2–3 screenshots or Mobbin references before coding UI]

## 2. Color Palette (4–6 Named Hex Values)
- **Background:** `#`
- **Surface / Card:** `#`
- **Primary Text:** `#`
- **Secondary Text:** `#`
- **Accent:** `#`
- **Border / Divider:** `#`
- **Semantic (Success / Warning / Error):** `#` / `#` / `#`

## 3. Typography
- **Display / Headings Font:** [Family + weights]
- **Body Font:** [Family + weights — or same family with clear weight/size contrast]
- **Type Scale:** Display `px` | H1 `px` | H2 `px` | Body `px` | Caption `px`
- **Alignment:** [e.g., Left-aligned / RTL right-aligned — avoid centered body copy]

## 4. Layout & Spacing
- **Spacing Unit:** 4px / 8px grid
- **Corner Radius:** Cards `px` | Buttons `px` | Inputs `px`
- **Elevation / Depth:** [e.g., 1px borders, flat surfaces, or specific elevation rules]
- **Focal Element:** [The one bold/memorable element per main screen; keep everything around it quiet]

## 5. Visual Constraints & Anti-Patterns
- Obey the brief above strictly—do not fall back to generic SaaS card grids, default purple/indigo AI gradients, or unrequested ALL-CAPS eyebrows.
- No emoji as UI icons (use a single consistent vector icon set only).
- Implement complete UI states: Empty, Loading, Error, and long-text overflow.

## 6. Web Frontend
- For React / TypeScript / Web UIs, follow `.agent/skills/web-ui-libraries/SKILL.md` (`21st` MCP + React Bits).
- Never load or apply it in Kotlin or Jetpack Compose projects.