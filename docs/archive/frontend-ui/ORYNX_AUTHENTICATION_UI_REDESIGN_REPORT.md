# ORYNX Authentication UI Redesign Report

**Date:** 2026-12-17  
**Scope:** Login (`/login`) and Registration (`/register`) Split-Screen Redesign

---

## 1. React Bits Components Installed & Used

- **Installed via shadcn CLI (`@react-bits/Aurora-TS-TW`):** `frontend/src/components/Aurora.tsx` (official WebGL2 Aurora background).
- **Used in `frontend/src/components/auth/AuthFormView.tsx`:**
  - **`Aurora`**: Restrained ambient background on the desktop left identity panel (`colorStops={["#0E203D", "#274772", "#D9B36C"]}`, `amplitude={0.82}`, `blend={0.55}`, `speed={0.32}`, `opacity={0.62}`, `mouseInteraction={false}`).
  - **`SpotlightCard`**: Main authentication card surface with champagne-gold cursor spotlight (`rgba(217, 179, 108, 0.14)`).
  - **`BlurText`**: Smooth entrance on `"Welcome back"` (login) and `"Build something powerful"` (register).
  - **`AnimatedContent`**: Initial entrance animation on the left identity copy, pipeline preview, and right auth card (no animation on keystrokes or form updates).
  - **`StarBorder`**: Subtle border accent around the primary submit CTA (`"Sign in to ORYNX"` / `"Create account"`).

---

## 2. Visual Architecture & Brand Assets

- **Desktop Split-Screen (`lg:flex-row`):**
  - **Left Identity Panel (`lg:w-1/2`):** Midnight navy `#080F1D` + ambient `Aurora`, official full logo `/assets/Orynx%20Automation%20Platform%20Logo.png` (`naturalWidth: 2003`), headline `"Your workflows. Orchestrated."`, concise supporting sentence, compact `execution-pipeline.dag` (`Trigger -> Branch -> Outbox`) visual, and 3 capability pills (`Durable DAGs`, `Signed Webhooks`, `Server RBAC`). No fabricated customer counts, uptime claims, or testimonials.
  - **Right Auth Panel (`lg:w-1/2`):** Centered `SpotlightCard` with `/assets/Neon%20Oryx%20Orbital%20App%20Icon.png` (`naturalWidth: 1084`), `BlurText` heading, email/password inputs, accessible password visibility toggles, friendly `role="alert"` error surface with collapsible `"Technical details"` disclosure, and `StarBorder` primary CTA.
- **Mobile (`< 1024px`):** Hides the desktop identity panel, renders a compact top brand header with `Neon Oryx Orbital App Icon.png`, and keeps the form full-width and immediately accessible without excessive scrolling.
- **Reduced Motion:** Subscribes to `(prefers-reduced-motion: reduce)` and renders a static midnight-navy + champagne-amber radial gradient fallback instead of WebGL `Aurora`.

*Note on asset filenames:* The repository's `frontend/public/assets/` directory contains `.png` files (`Orynx Automation Platform Logo.png` and `Neon Oryx Orbital App Icon.png`), which were referenced directly without modifying or recoloring the assets.

---

## 3. Accessibility & Security Preserved

- Preserved `loginUser`, `registerUser`, `classifyAuthError`, `formatDiagnosticsForCopy`, `sanitizeRedirectPath`, and `setStoredAuthToken` unchanged.
- Single `/login` page for all users; no admin login mode or client-side role selector; backend resolves `USER` / `ADMIN` roles from stored identity.
- Accessible `aria-label` + `aria-pressed` on password visibility toggles, `role="alert"` + `aria-live="assertive"` on errors, `clearErrors()` on credential edits, preserved `email` on failed login, and duplicate-submit prevention.

---

## 4. Verification & Screenshots

- **Chrome CDP Screenshots (`C:\Users\AMANY\.gemini\antigravity\brain\4f79e539-6450-4b87-8e90-b8c991021af2\scratch\`):**
  - `auth-login-desktop.png` (`1440x900`) — `overflowX: false`, all brand images `complete: true`, `consoleErrors: []`.
  - `auth-register-desktop.png` (`1440x900`).
  - `auth-login-mobile.png` (`390x844`) — `mobileOverflow: false`.
  - `auth-register-mobile.png` (`390x844`).
- **Tests & Build:**
  - `cd frontend && npx tsc --noEmit` -> exit `0`
  - `cd frontend && npx eslint ...` -> exit `0`
  - `cd frontend && node --test` (6 suites) -> `32/32` passed
  - `cd frontend && npm run build` -> exit `0`, 24/24 routes
  - `cd services\auth-service && mvnw.cmd -B test -Dtest=AdminConsoleEndpointsTest` -> `2/2` passed (`BUILD SUCCESS`)
  - `docker compose build frontend && docker compose up -d frontend` -> `orynx-frontend-1` `healthy`
  - `git diff --cached --name-only` -> `0` staged files

### Remaining Limitations
- None for the authentication UI; live Google OAuth consent on `/integrations` remains `BLOCKED_ON_EXTERNAL_CREDENTIALS` until `GOOGLE_OAUTH_CLIENT_ID` and `GOOGLE_OAUTH_CLIENT_SECRET` are supplied in `.env`.
