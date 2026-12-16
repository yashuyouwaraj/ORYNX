# ORYNX Landing Page Header, 3-Line Hero Typography & Rendering Fix Report

**Date:** 2026-12-17  
**Scope:** Floating Glassmorphic Header, Hero Badge Removal, Locked 3-Line Hero Headline, JSX Rendering Verification, and 6-Viewport Responsive Check

---

## 1. Header & Glassmorphism Changes

- Updated `<header>` in `frontend/src/components/landing/PublicLandingView.tsx` to a floating translucent midnight-navy glass bar (`sticky top-0 z-40 px-3 pt-3 sm:px-6`):
  - **Surface:** `bg-[#080F1D]/55` (scrolls smoothly to `bg-[#080F1D]/80`) with `backdrop-blur-xl`.
  - **Border & Highlights:** `border-[#344D78]/55` transitioning to `border-[#D9B36C]/25` on scroll, paired with `shadow-[inset_0_1px_0_rgba(241,245,250,0.08),0_10px_30px_rgba(4,9,20,0.42)]`.
  - **Layout:** Left uses the official `/assets/Neon%20Oryx%20Orbital%20App%20Icon.png` + `OrynX` + `AUTOMATION PLATFORM` badge; center uses a glass pill nav (`Product`, `Integrations`, `Reliability`); right uses `Sign in` and `Open Control Plane ->` CTA with restrained champagne-amber glow.

---

## 2. Hero Badge Removal & Exact 3-Line Headline

- **Badge Removed:** Completely removed the `Durable DAG Orchestration · Phase 1–3 Runtime` badge markup and spacing from `PublicLandingView.tsx`.
- **3-Line Headline Structure:**
  - Line 1: `<span className="block"><BlurText text="Automate critical" /></span>`
  - Line 2: `<span className="block"><BlurText text="workflows with" delayMs={55} /></span>`
  - Line 3: `<span className="block h-[1.22em] overflow-hidden"><GradientText className="inline-block whitespace-nowrap"><RotatingText words={["signed webhooks.", "deterministic recovery.", "human-in-the-loop gates.", "native integrations."]} /></GradientText></span>`
  - Responsive `clamp()` typography (`text-[clamp(1.5rem,5.2vw,2.15rem)] sm:text-[clamp(2.15rem,3.4vw,2.95rem)]`) keeps all 4 phrases on a single line with zero wrapping, zero horizontal overflow, and zero vertical shift (`h1` height stayed `166px` across phrase rotation at `1440x900`).
- **Animation:** Updated `frontend/src/components/reactbits/RotatingText.tsx` with `key={index}` and `animate-[orynx-fade-up_320ms_cubic-bezier(0.22,1,0.36,1)] motion-reduce:animate-none`.
- **JSX Rendering Check:** Confirmed no `dangerouslySetInnerHTML`, no stringified JSX, and `hasRawDiv: false` in `document.body.innerText` across all 6 viewports.

---

## 3. 6-Viewport Chrome CDP & Build Verification

| Viewport | `h1Height` | `lineBoxes` | `hasBadge` | `hasRawDiv` | `overflowX` | `loginClickable` |
|---|---|---|---|---|---|---|
| `1440x900` | `166px` | `[54, 54, 58]` | `false` | `false` | `false` | `true` |
| `1280x800` | `162px` | `[54, 54, 53]` | `false` | `false` | `false` | `true` |
| `1024x768` | `143px` | `[50, 50, 42]` | `false` | `false` | `false` | `true` |
| `768x1024` | `121px` | `[40, 40, 42]` | `false` | `false` | `false` | `true` |
| `390x844` | `108px` | `[40, 40, 29]` | `false` | `false` | `false` | `true` |
| `360x800` | `84px` | `[28, 28, 29]` | `false` | `false` | `false` | `true` |

- **Rotation Stability (`1440x900`):** `signed webhooks.` (`166px`) -> `deterministic recovery.` (`166px`), `heightChanged: false`, `consoleErrors: []`.
- **Screenshots:** `hero-fix-1440.png`, `hero-fix-1024.png`, `hero-fix-390.png` in `C:\Users\AMANY\.gemini\antigravity\brain\4f79e539-6450-4b87-8e90-b8c991021af2\scratch\`.
- **Checks:** `npx tsc --noEmit` (exit `0`), `npx eslint` (exit `0`), `node --test` (6 suites, `32/32` passed), `npm run build` (24/24 routes), `orynx-frontend-1` rebuilt and `healthy`, `git diff --cached --name-only` (`0` staged files).

### Remaining Limitations
- None for the landing page header and hero typography.
