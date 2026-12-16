# ORYNX Full-Page React Bits Pattern Waves Background Report

**Date:** 2026-12-17  
**Official Component:** `@react-bits/PatternWaves-TS-TW` (`https://reactbits.dev/backgrounds/pattern-waves`)

---

## 1. Official Component Installation & Dependencies

- Configured `frontend/components.json` with the `@react-bits` registry (`https://reactbits.dev/r/{name}.json`) and installed the official component via:
  ```powershell
  npx shadcn@latest add @react-bits/PatternWaves-TS-TW --yes
  ```
- Installed files & dependencies:
  - `frontend/src/components/PatternWaves.tsx` (official OGL WebGL shader implementation)
  - `ogl: ^1.0.11` added to `frontend/package.json` and `frontend/package-lock.json`
- Full-page wrapper: `frontend/src/components/landing/LandingPatternWavesBackground.tsx` (memoized).

---

## 2. Tuned Configuration & Presets

Configured in `frontend/src/components/landing/LandingPatternWavesBackground.tsx`:

| Prop | Value | Purpose |
|---|---|---|
| `preset` | `"silk"` | Draped silk wave folds |
| `pattern` | `"dot"` | Fine illuminated halftone dot matrix |
| `wave` | `"silk"` | Smooth flowing silk wave motion |
| `color` | `"#5587C9"` | Muted luminous blue matching ORYNX navy identity |
| `backgroundColor` | `"#070E1B"` | ORYNX midnight navy canvas |
| `spacing` | `9` (desktop) / `12` (mobile `< 768px`) | Lighter density on mobile devices |
| `markSize` | `0.92` (desktop) / `0.85` (mobile) | Crisp dot sizing |
| `depth` | `0.92` | Subtle 3D fold depth |
| `light` | `28` | Directional illumination angle |
| `shine` | `0.78` | Restrained wave-crest sheen |
| `contrast` | `1.18` | Balanced wave-to-canvas contrast |
| `speed` | `0.28` | Slow, calm flowing motion |
| `scale` | `1` (desktop) / `1.15` (mobile) | Responsive pattern scale |
| `direction` | `22` | Diagonal flow orientation |
| `opacity` | `0.72` | Subdued so foreground typography stays dominant |
| `fade` / `fadeSize` | `"edges"` / `0.22` | Soft viewport edge falloff |
| `interactive` | `false` | Never intercepts clicks, scroll, or text selection |
| `intro` | `true` | Smooth initial load reveal |

A subtle static warm amber radial accent (`rgba(245, 158, 63, 0.08)`) complements the blue silk waves behind the hero workflow preview.

---

## 3. Full-Page Architecture & Effects Removed/Retained

- **Single Persistent Instance:** `<LandingPatternWavesBackground />` renders once inside a `pointer-events-none fixed inset-0 z-0` container in `frontend/src/components/landing/PublicLandingView.tsx`, remaining continuous across the Header, Hero, Integrations, Walkthrough, Capabilities, Reliability, Final CTA, and Footer without restarting per section.
- **Section Readability Overlays (`z-10`):**
  - Hero: translucent left readability gradient (`rgba(7,14,27,0.72)` -> `0.18`) + soft amber workflow-preview glow.
  - Integrations: `bg-[#070E1B]/72 backdrop-blur-[1px]`.
  - Walkthrough (`#product`): `bg-[#070E1B]/45`.
  - Capabilities Bento: `bg-[#070E1B]/68`.
  - Reliability (`#reliability`): `bg-[#070E1B]/80`.
  - Final CTA & Footer: `bg-gradient-to-b from-[#070E1B]/45 via-[#070E1B]/78 to-[#070E1B]/95`.
- **Removed from Landing Page:** `Threads`, `Particles`, `GridScan`, `Beams`, and `AuroraBackground` were removed from `PublicLandingView.tsx` so `PatternWaves` is the sole dominant background. Those reusable files remain intact in `frontend/src/components/reactbits/` for other routes (`Beams` is still used on `/login` and `/register`).

---

## 4. Responsive, Reduced-Motion & Performance Behavior

- **Reduced Motion:** `LandingPatternWavesBackground.tsx` subscribes to `(prefers-reduced-motion: reduce)` and renders a static midnight-navy + subtle blue/amber radial gradient fallback when enabled, avoiding WebGL animation.
- **Mobile Adaptation:** Subscribes to `(max-width: 767px)` to increase `spacing` (`12`) and reduce `markSize` (`0.85`).
- **Cleanup:** `PatternWaves.tsx` disposes its OGL WebGL context, `ResizeObserver`, and animation frame loop on unmount.

---

## 5. Verification & Screenshots

- **Screenshots Captured (Headless Chrome with WebGL SwiftShader):**
  - `C:\Users\AMANY\.gemini\antigravity\brain\4f79e539-6450-4b87-8e90-b8c991021af2\scratch\pw-desktop-hero.png` (`1440x900`)
  - `C:\Users\AMANY\.gemini\antigravity\brain\4f79e539-6450-4b87-8e90-b8c991021af2\scratch\pw-desktop-full.png` (`1440x3600` — full-page scroll continuity verified)
  - `C:\Users\AMANY\.gemini\antigravity\brain\4f79e539-6450-4b87-8e90-b8c991021af2\scratch\pw-tablet-hero.png` (`1024x768`)
  - `C:\Users\AMANY\.gemini\antigravity\brain\4f79e539-6450-4b87-8e90-b8c991021af2\scratch\pw-mobile-hero.png` (`390x844`)
- **Build & Tests:**
  - `cd frontend && npx tsc --noEmit` -> exit `0`
  - `cd frontend && npx eslint ...` -> exit `0`
  - `cd frontend && node --test` (6 suites) -> `32/32` passed
  - `cd frontend && npm run build` -> exit `0`, 24/24 routes
  - `docker compose build frontend && docker compose up -d frontend` -> `orynx-frontend-1` `healthy`
  - `git diff --cached --name-only` -> `0` staged files

### Remaining Limitations
- Windows headless Chrome enforces a minimum OS window width above 390px during layout while cropping `--screenshot` to 390px on `pw-mobile-hero.png`.
