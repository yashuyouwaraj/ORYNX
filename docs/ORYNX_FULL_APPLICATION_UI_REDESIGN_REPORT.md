# ORYNX Full Application UI Redesign Report

**Date:** 2026-12-17  
**Scope:** Parts 3, 4 & 6 — Cohesive Design System, Landing Page Redesign & Authenticated App Upgrades

---

## 1. Design System & Brand Identity

- **Palette:** Deep navy surfaces (`#070E1B` canvas, `#0C1628` card, `#12203A` elevated panel, `#243656` border) paired with restrained warm amber (`#F59E3F` / `#F7B267`) and semantic status accents.
- **Typography:** `Geist` (`--font-geist-sans`) + `Geist Mono` (`--font-geist-mono`) with `tabular-nums` for telemetry and KPIs.
- **Motion & Accessibility:** `prefers-reduced-motion: reduce` honored globally in `frontend/src/app/globals.css` and in React Bits components (`FadeContent`, `AuroraBackground`, `Beams`, `CountUp`).

---

## 2. Redesigned Surfaces

1. **Public Landing Page (`frontend/src/components/landing/PublicLandingView.tsx`):**
   - **Hero:** `Beams` + `AuroraBackground`, `BlurText` + `GradientText` + `RotatingText`, `Magnet` + `StarBorder` CTAs, `CountUp` platform metrics, and an **interactive ORYNX DAG Workflow Showcase** (`prod-security-triage.dag` with clickable Trigger -> IF_ELSE -> HUMAN_WAIT -> OUTBOX stages and `DecryptedText`).
   - **Integrations:** `LogoLoop` + `ChromaGrid` showcasing only supported Phase 1–2 integrations (GitHub, Gmail, Google Sheets, Google Drive, Slack, Webhooks, Cron, Forms).
   - **Walkthrough & Capabilities:** `CardSwap` + `Stepper`, `MagicBento` + `SpotlightCard` + `ReflectiveCard` with `GlassIcons`.
   - **Reliability & Footer:** `FlowingMenu`, `AnimatedList` with `GlareHover`, and `StarBorder` CTA.
2. **Application Shell (`AppShell.tsx`) & Shared Headers (`PageHeader.tsx`, `StatTile.tsx`):**
   - `PageHeader` wrapped in `FadeContent` across all authenticated routes (`/workspace`, `/workflows`, `/designer`, `/integrations`, `/schedules`, `/webhooks`, `/forms`, `/observability`, `/analytics`, `/workers`, `/templates`, `/capabilities`, `/agents`, `/memory`, `/approvals`, `/organization`, `/permissions`, `/admin`).
   - `AppShell` sidebar upgraded with amber active left border, role badge, and role-filtered sections.
3. **Login & Registration (`AuthFormView.tsx`):**
   - Upgraded with `Beams` backdrop, `GlassIcons`, `SpotlightCard`, and `StarBorder` submit CTA.
4. **Workflow Designer (`TaskNode.tsx`):**
   - Added category-coded left accent bars (cyan for control flow, emerald for data transforms, amber for `HUMAN_WAIT`/`CALL_WORKFLOW`) and selected `BorderGlow`-style elevation while preserving React Flow & DAG validation.
5. **Integrations (`IntegrationsView.tsx`):**
   - Wired `GET /api/v1/connectors/oauth/google/status` to display a clear `SpotlightCard` + `GlassIcons` credential diagnostic banner when `GOOGLE_OAUTH_CLIENT_ID` / `GOOGLE_OAUTH_CLIENT_SECRET` are missing.

---

## 3. Verification & Browser QC Note

- `npx tsc --noEmit` -> exit `0`.
- `npx eslint` on all modified/created files -> exit `0`.
- `node --test` (4 suites, 18 tests) -> 18/18 passed.
- `npm run build` -> exit `0`, 24/24 routes built.
- All 16 live routes on `http://localhost:3000` returned HTTP `200`.
- **Browser Subagent Note:** Interactive headless Chrome inspection via `invoke_subagent` (`browser`) was blocked in this session by the host's provisional root session delegation hook (`Delegation is disabled for a provisional root session`). Visual layout and console behavior should be spot-checked in a desktop/mobile browser by the operator.
