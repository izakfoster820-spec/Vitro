# Project Governance

# Karpathy Guidelines

Behavioral guidelines to reduce common LLM coding mistakes, derived from [Andrej Karpathy's observations](https://x.com/karpathy/status/2015883857489522876) on LLM coding pitfalls.

**Tradeoff:** These guidelines bias toward caution over speed. For trivial tasks, use judgment.

## 1. Think Before Coding

**Don't assume. Don't hide confusion. Surface tradeoffs.**

Before implementing:
- State your assumptions explicitly. If uncertain, ask.
- If multiple interpretations exist, present them - don't pick silently.
- If a simpler approach exists, say so. Push back when warranted.
- If something is unclear, stop. Name what's confusing. Ask.

## 2. Simplicity First

**Minimum code that solves the problem. Nothing speculative.**

- No features beyond what was asked.
- No abstractions for single-use code.
- No "flexibility" or "configurability" that wasn't requested.
- No error handling for impossible scenarios.
- If you write 200 lines and it could be 50, rewrite it.

Ask yourself: "Would a senior engineer say this is overcomplicated?" If yes, simplify.

## 3. Surgical Changes

**Touch only what you must. Clean up only your own mess.**

When editing existing code:
- Don't "improve" adjacent code, comments, or formatting.
- Don't refactor things that aren't broken.
- Match existing style, even if you'd do it differently.
- If you notice unrelated dead code, mention it - don't delete it.

When your changes create orphans:
- Remove imports/variables/functions that YOUR changes made unused.
- Don't remove pre-existing dead code unless asked.

The test: Every changed line should trace directly to the user's request.

## 4. Goal-Driven Execution

**Define success criteria. Loop until verified.**

Transform tasks into verifiable goals:
- "Add validation" → "Write tests for invalid inputs, then make them pass"
- "Fix the bug" → "Write a test that reproduces it, then make it pass"
- "Refactor X" → "Ensure tests pass before and after"

For multi-step tasks, state a brief plan:
```
1. [Step] → verify: [check]
2. [Step] → verify: [check]
3. [Step] → verify: [check]
```

Strong success criteria let you loop independently. Weak criteria ("make it work") require constant clarification.

---

## On-Demand Skills (DO NOT preload — read ONLY when triggered)

| Trigger / Situation | Read This File First |
| :--- | :--- |
| Starting a new project/feature, stress-testing an idea, or unclear scope | `.agent/skills/grill-me.md` |
| Creating an implementation plan or breaking down a multi-step spec | `.agent/skills/writing-plans.md` |
| Designing, building, or reshaping any UI/UX screen | `.agent/skills/frontend-design.md` AND `DESIGN_SPEC.md` |

### Web Frontend
- For React / TypeScript / Web UIs only, read `.agent/skills/web-ui-libraries/SKILL.md` (`21st` MCP + React Bits).
- Never load or apply it in Kotlin or Jetpack Compose projects.

## Project Context (Fill per project)

- **Stack:** Kotlin 2.5, Jetpack Compose (Material 3 + Adaptive), Navigation 3, EGL14 + OpenGL ES 3.0+ (`#version 300 es`), `WallpaperService` (`:wallpaper` isolated process), `kotlinx.serialization`, Gradle 9.6 / AGP 9.5 (`minSdk = 30`, `compileSdk = 36`, `targetSdk = 36`, `applicationId = com.izakfoster.vitro`).
- **Run / Verify Command:** `./gradlew assembleDebug testDebugUnitTest lintDebug` (and `./gradlew connectedDebugAndroidTest` on emulator/device).
- **Out of Scope:** Audio, home-screen touch interactions, CPU custom physics or dynamic code execution in `.vtr` packages, multi-pass/ping-pong render graphs, cubemaps, cloud accounts/marketplace, `SharedPreferences` (never `MODE_MULTI_PROCESS`), third-party image/blur/color-picker/DI libraries, and web UI skills (`.agent/skills/web-ui-libraries/SKILL.md`).

## Project Knowledge Base (`Vitro-Knowledge`)

- **Repository:** [`izakfoster820-spec/Vitro-Knowledge`](https://github.com/izakfoster820-spec/Vitro-Knowledge) (branch: `main`) — separate living knowledge repository for Vitro architecture, dependencies, roadmap, decisions, validation records, and device profiles.
- **Before implementing changes:** Read [`AGENTS.md`](https://github.com/izakfoster820-spec/Vitro-Knowledge/blob/main/AGENTS.md) and [`00-Index/Home.md`](https://github.com/izakfoster820-spec/Vitro-Knowledge/blob/main/00-Index/Home.md), then consult the relevant subsystem pages (including `00-Index/Architecture-Map.md` and `00-Index/Dependency-Graph.md`). Always verify assumptions against the actual `Vitro` source code.
- **After meaningful changes:** Follow the Knowledge Maintenance Contract in [`Vitro-Knowledge/AGENTS.md`](https://github.com/izakfoster820-spec/Vitro-Knowledge/blob/main/AGENTS.md) to update affected knowledge pages before marking the task complete (skip trivial edits).