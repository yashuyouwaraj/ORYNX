# ORYNX Full-Page Interactive Holo Mosaic Background Report

**Date:** 2026-12-17  
**Official Component:** `@react-bits/HoloMosaic-TS-TW` (`https://reactbits.dev/backgrounds/holo-mosaic`)

---

## 1. Official Component Installation

- Installed via shadcn CLI against the `@react-bits` registry in `frontend/components.json`:
  ```powershell
  npx shadcn@latest add @react-bits/HoloMosaic-TS-TW --yes
  ```
- Installed source: `frontend/src/components/HoloMosaic.tsx` (official WebGL2 shader implementation, 877 lines).
- Full-page wrapper: `frontend/src/components/landing/LandingHoloMosaicBackground.tsx` (memoized).

---

## 2. Final Tuned Configuration

Configured in `frontend/src/components/landing/LandingHoloMosaicBackground.tsx`:

| Prop | Desktop | Tablet (`<=1024px`) | Mobile (`<=767px`) | Purpose |
|---|---|---|---|---|
| `color` | `#080F1D` | `#080F1D` | `#080F1D` | Midnight navy tile base |
| `metalColor` | `#D9B36C` | `#D9B36C` | `#D9B36C` | Champagne-gold metallic reflection |
| `spectrum` | `warm` | `warm` | `warm` | Warm gold + muted metallic blue/silver separation |
| `tileSize` / `gap` / `roundness` / `bevel` | `1` / `0.055` / `0.2` / `0.38` | same | `1.18` / same | Restrained beveled glass tile geometry |
| `scatter` / `tilt` / `swirl` / `ripple` | `0.18` / `0.22` / `1.0` / `0.42` | same | same | Organic subtle tile angle & ambient motion |
| `bands` / `softness` / `intensity` / `saturation` | `1.15` / `0.65` / `0.72` / `0.28` | `intensity: 0.64` | `intensity: 0.56` | Restrained reflection intensity |
| `glitter` / `sheen` / `grain` / `speed` | `0.18` / `0.42` / `0.035` / `0.22` | same | `speed: 0.16` | Slow continuous holographic light drift |
| `fade` / `opacity` | `0.18` / `0.5` | same | `0.18` / `0.42` | Smooth edge falloff |
| `mouseInteraction` / `mouseStrength` / `mouseRadius` | `true` / `0.6` / `0.22` | same | same | Cursor-following illumination & tile tilt |
| `flipOnClick` / `intro` / `lightMode` / `paused` | `true` / `true` / `false` / `false` | same | same | Outward tile flip-wave on click & intro reveal |
| `dpr` | auto | `1.25` | `1` | Mobile/tablet GPU optimization |

---

## 3. Full-Page Integration & Pointer-Event Architecture

- **Single Persistent Instance:** `<LandingHoloMosaicBackground />` mounts once inside `PublicLandingView.tsx` in a `pointer-events-none fixed inset-0 z-0` container, remaining continuous across the Header, Hero, Integrations, Product Walkthrough, Capabilities, Reliability, Final CTA, and Footer without restarting per section.
- **Real Mouse & Click Interaction Without Blocking UI:** Inspecting `HoloMosaic.tsx` confirmed it attaches `window.addEventListener('pointermove', ...)` and `window.addEventListener('pointerdown', ...)` (skipping `a, button, input, textarea, select, label, [role="button"]`), and `document.documentElement.addEventListener('pointerleave', ...)`. Because listeners are on `window`/`document`, keeping `pointer-events-none` on the `fixed inset-0 z-0` background container guarantees zero pointer interception for links, CTAs, text selection, and scrolling while delivering full mouse-tracking, tilt, and click flip-wave interaction across the entire viewport.
- **Removed from Landing Page:** Replaced `LandingPatternWavesBackground` (`PatternWaves`) and previously removed `Threads`, `Particles`, `GridScan`, `Beams`, and `AuroraBackground` from `PublicLandingView.tsx`. All reusable files remain intact in `frontend/src/components/` for other routes.
- **Reduced-Motion Fallback:** Subscribes to `(prefers-reduced-motion: reduce)` and renders a static midnight-navy + champagne-gold/muted-blue radial gradient fallback without WebGL animation.

---

## 4. Real Browser Interaction & Multi-Viewport Verification

Verified via headless Chrome DevTools Protocol (WebGL SwiftShader, `1x` DPI) against `http://localhost:3000/`:

| Check / Capture | Viewport | Observed Result |
|---|---|---|
| `hm-desktop-initial.png` | `1440x900` | `325,866` bytes, hash `74602117fbe497b8` |
| `hm-desktop-hover-hero.png` (`mouseMoved` to `(420, 320)`) | `1440x900` | `502,539` bytes, hash `e0316f51883f3eff` — visible champagne-gold tile tilt & illumination around cursor |
| `hm-desktop-hover-preview.png` (`mouseMoved` to `(980, 380)`) | `1440x900` | `738,430` bytes, hash `abdfa439f59bdf21` — illumination tracks cursor to workflow preview |
| `hm-desktop-click-wave.png` (`mousePressed/Released` at `(680, 260)`) | `1440x900` | `732,820` bytes, hash `bfadd681cef5e5fc` — flip-wave ripple across tiles (`distinctHashes: 4`) |
| `hm-desktop-full.png` | `1440x3600` | `1,627,885` bytes — continuous mosaic across all sections to footer |
| `hm-tablet-hero.png` | `1024x768` | `505,089` bytes — clean responsive tablet layout |
| `hm-mobile-hero.png` | `390x844` | `244,208` bytes — `mobileOverflow: false`, zero clipping |
| `navCheck` (`a[href="/login"]`) & `consoleErrors` | `1440x900` | `found: true`, `clickable: true`, `overflowX: false`, `consoleErrors: []` |

Screenshot directory: `C:\Users\AMANY\.gemini\antigravity\brain\4f79e539-6450-4b87-8e90-b8c991021af2\scratch\`

---

## 5. Build, Test & Runtime Results

- `cd frontend && npx tsc --noEmit` -> exit `0`
- `cd frontend && npx eslint ...` -> exit `0`
- `cd frontend && node --test` (6 suites) -> `32/32` passed
- `cd frontend && npm run build` -> exit `0`, 24/24 routes
- `docker compose build frontend && docker compose up -d frontend` -> `orynx-frontend-1` `healthy`
- `git diff --cached --name-only` -> `0` staged files

### Remaining Limitations
- None for the landing page interactive background; live Google OAuth consent on `/integrations` remains `BLOCKED_ON_EXTERNAL_CREDENTIALS` until `GOOGLE_OAUTH_CLIENT_ID` and `GOOGLE_OAUTH_CLIENT_SECRET` are supplied in `.env`.
