# ORYNX — Interactive Authentication Background Report

**Date:** 2026-12-17  
**Routes Covered:** `/login` and `/register` (`frontend/src/components/auth/AuthFormView.tsx`)

---

## 1. Official React Bits Particles Integration

- Installed `@react-bits/Particles-TS-TW` via:
  ```bash
  npx shadcn@latest add @react-bits/Particles-TS-TW --yes
  ```
- Created `frontend/src/components/Particles.tsx` (WebGL2 instanced particle + connection-line renderer).
- Created memoized wrapper `frontend/src/components/auth/AuthParticlesBackground.tsx`:
  - **Palette:** `["#D9B36C", "#7896C4", "#C6CEDB"]` (champagne gold, muted metallic blue, silver-white) on `#080F1D`.
  - **Responsive counts:** Desktop `128` (`hoverRadius: 150`, `connectionDistance: 105`), Tablet `82` (`connectionDistance: 95`), Mobile `48` (`connectionDistance: 85`, `hoverRadius: 110`).
  - **Supported props applied:** `particleSpread={9}`, `speed={0.12}`, `particleBaseSize={130}`, `shape="circle"`, `glow={0.68}`, `twinkle={0.32}`, `connections={true}`, `drift="none"`, `moveParticlesOnHover={!isMobile}`, `hoverEffect="attract"`, `particleHoverFactor={0.65}`, `clickBurst={true}`, `alphaParticles={true}`, `depthOfField={0.25}`, `intro={true}`, `opacity={0.9}`, `lightMode={false}`.
  - **`prefers-reduced-motion: reduce`:** Renders a static midnight-navy surface with soft champagne-gold and muted-blue radial illumination.

---

## 2. Pointer-Event Architecture & Glass Card Surface

- **Zero pointer blocking:** `frontend/src/components/Particles.tsx` registers `pointermove`, `pointerdown`, `pointerup`, and `pointercancel` on `window` and projects coordinates relative to `container.getBoundingClientRect()`. `AuthParticlesBackground` uses `pointer-events-none absolute inset-0 z-0`, enabling smooth cursor attraction and click bursts without obstructing `#auth-email`, `#auth-password`, `#auth-confirm-password`, password visibility toggles, submit button, links, text selection, or scrolling.
- **Glassmorphic card:** Updated `<SpotlightCard>` in `AuthFormView.tsx` to `border-[#D9B36C]/25 bg-[#0C1628]/72 backdrop-blur-xl shadow-[inset_0_1px_0_rgba(241,245,250,0.08),0_24px_60px_rgba(4,9,20,0.68)]`, allowing the illuminated particle field to remain subtly visible around and through the card while preserving crisp form contrast.

---

## 3. Observed Verification Results

- **TypeScript & ESLint:** `npx tsc --noEmit` and `npx eslint src/components/auth/AuthFormView.tsx src/components/auth/AuthParticlesBackground.tsx tests/auth-login-errors.test.ts` exited with code `0`.
- **Automated Frontend Tests:** All `33/33` tests passed across `auth-login-errors.test.ts` (8 tests), `organization-admin-regression.test.ts`, `phase2-connectors.test.ts`, `phase3-workflow-nodes.test.ts`, `step43-workflow-designer.test.ts`, and `workflow-setup-validation.test.ts`.
- **Production Build & Container:** `next build` compiled all 24 routes cleanly; `orynx-frontend-1` rebuilt and reported `healthy`.
- **Headless Chrome CDP Verification (`http://localhost:3000/login` & `/register`):**
  - Right-panel `<canvas>` rendered at `720x900` on desktop (`1440x900`).
  - Real `mouseMoved` + `mousePressed`/`mouseReleased` interaction produced distinct rendered frames (`320470506deabcae` -> `35d39d0bdcc911aa`).
  - `#auth-email` focus and password visibility toggle clickability verified with zero pointer interception.
  - Zero horizontal overflow (`overflowX: false`) on desktop (`1440x900`) and mobile (`390x844`).
  - Zero console errors and zero failed HTTP requests (`>= 400`).
