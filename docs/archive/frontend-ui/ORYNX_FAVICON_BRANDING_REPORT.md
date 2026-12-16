# ORYNX — Favicon & Browser Branding Report

**Date:** 2026-12-17  
**Source Asset:** `frontend/public/assets/Neon Oryx Orbital App Icon.png` (`1278x1230` RGBA)

---

## 1. Root Cause & Cleanup

- `frontend/src/app/favicon.ico` (`25,931` bytes) was the default Next.js/Vercel triangle icon, which Next.js App Router automatically served in `<head>` and at `/favicon.ico`.
- Inspected `frontend/src/` for any `vercel.svg` or stale `icon.*` / `favicon.*` declarations (`0` `vercel.svg` references found in `frontend/src/`).
- Preserved existing ORYNX `title` (`"OrynX — Distributed Workflow Control Plane"`) and `description` in `frontend/src/app/layout.tsx` (no default Vercel branding present).

---

## 2. Generated ORYNX Favicon Assets

Generated centered square crops with ~6% breathing padding over a midnight-navy (`#080F1D`) rounded-square backing (opaque `#080F1D` square for `apple-touch-icon.png`) using Pillow `Resampling.LANCZOS`:

| Asset Path | Dimensions / Sizes | Purpose |
| --- | --- | --- |
| `frontend/public/favicon.ico` | Multi-res `16x16`, `32x32`, `48x48` | Legacy & desktop browser tab icon |
| `frontend/src/app/favicon.ico` | Multi-res `16x16`, `32x32`, `48x48` | Next.js App Router `/favicon.ico` route |
| `frontend/public/favicon-32x32.png` | `32x32` PNG | Standard desktop PNG favicon |
| `frontend/public/favicon-16x16.png` | `16x16` PNG | Compact browser tab PNG favicon |
| `frontend/public/apple-touch-icon.png` | `180x180` PNG | iOS / Safari home-screen icon |
| `frontend/public/icon.png` | `512x512` PNG | High-resolution app & PWA icon |

---

## 3. Next.js Metadata Configuration

Updated `export const metadata: Metadata` in `frontend/src/app/layout.tsx` with:
- `icons.icon`: `/favicon.ico` (`sizes: "any"`), `/favicon-32x32.png`, `/favicon-16x16.png`, `/icon.png`
- `icons.shortcut`: `/favicon.ico`
- `icons.apple`: `/apple-touch-icon.png` (`sizes: "180x180"`)

---

## 4. Observed Verification Results

- **TypeScript & ESLint:** `npx tsc --noEmit` and `npx eslint src/app/layout.tsx` exited with code `0`.
- **Frontend Tests:** `33/33` passed across all 6 frontend test suites.
- **Production Build & Docker:** `next build` compiled all 24 routes cleanly; `orynx-frontend-1` rebuilt and reported `healthy`.
- **Live HTTP Endpoint Checks (`http://localhost:3000`):**
  - `/favicon.ico`: HTTP `200` (`image/x-icon`, `7,179` bytes)
  - `/favicon-32x32.png`: HTTP `200` (`image/png`, `1,873` bytes)
  - `/favicon-16x16.png`: HTTP `200` (`image/png`, `734` bytes)
  - `/apple-touch-icon.png`: HTTP `200` (`image/png`, `19,382` bytes)
  - `/icon.png`: HTTP `200` (`image/png`, `99,460` bytes)
- **Headless Chrome CDP Metadata Check (`1440x900` `/` & `390x844` `/login`):**
  - `document.title`: `"OrynX — Distributed Workflow Control Plane"`
  - All `<link rel*="icon">` and `<link rel="apple-touch-icon">` tags resolve to ORYNX assets (`/favicon.ico`, `/favicon-32x32.png`, `/favicon-16x16.png`, `/icon.png`, `/apple-touch-icon.png`).
  - Zero console errors and zero failed network requests (`>= 400`).

---

## 5. Browser Favicon Cache Note

Browsers aggressively cache `favicon.ico` separately from normal page assets. If an already-open tab still shows the previous Vercel triangle, perform a hard refresh (`Ctrl+Shift+R` on Windows/Linux or `Cmd+Shift+R` on macOS) or open `http://localhost:3000` in a fresh/incognito tab.
