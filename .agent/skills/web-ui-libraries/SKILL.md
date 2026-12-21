---
name: web-ui-libraries
description: Guidance for sourcing and integrating UI components from 21st.dev MCP and React Bits in React, TypeScript, and Web frontend projects only. Never load or apply in Kotlin or Jetpack Compose projects.
---

# Web UI Component Libraries

- **Scope:** Trigger ONLY for React / TypeScript / Web frontends. Never load or apply this skill in Kotlin or Jetpack Compose projects.
- **21st.dev MCP (`21st`):** Use as the primary source for high-impact UI sections (hero layouts, interactive cards, dashboards, navigation) instead of building generic layouts from scratch. Enforce a strict limit of **max 2 component retrievals per day** (free tier)—finalize the exact component spec before calling the MCP tool.
- **React Bits (`reactbits.dev`):** Install targeted components on demand via `npx shadcn@latest add` strictly for text animations, micro-interactions, or lightweight backgrounds. Do NOT use heavy WebGL/Three.js shaders in mobile-targeted web apps to avoid thermal throttling and battery drain.
- **Theme Alignment:** Every retrieved component from `21st` or React Bits must be adapted to match the project's existing Tailwind CSS theme, typography, and color tokens—never leave mismatched default styles.
