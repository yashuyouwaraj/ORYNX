# ORYNX React Bits Component Usage Matrix

**Date:** 2026-12-16  
**Scope:** Evaluation of 50 React Bits candidate components for ORYNX (`frontend/src/components/reactbits/`)

---

## 1. Summary

- **Implemented (15):** `AuroraBackground`, `BlurText`, `GradientText`, `RotatingText`, `DecryptedText`, `SpotlightCard`, `MagicBento`, `LogoLoop`, `CountUp`, `AnimatedContent`, `AnimatedList`, `Magnet`, `StarBorder`, `PillNav`, `Stepper` (exported via `frontend/src/components/reactbits/index.ts`).
- **Substituted (3):** Replaced heavy/redundant variants with lighter ORYNX-native or implemented equivalents.
- **Skipped (32):** Omitted where heavy WebGL/3D shaders, decorative noise, or cursor gimmicks would conflict with ORYNX's restrained SaaS aesthetic, performance budget, or accessibility.

---

## 2. Full 50-Component Matrix

| # | Component | Category | Tier | Target Page / Section | Status | File Path / Rationale |
|---|---|---|---|---|---|---|
| 1 | AuroraBackground | Backgrounds | Free | `/` Hero | Implemented | `frontend/src/components/reactbits/AuroraBackground.tsx` — Navy/amber subtle ambient hero backdrop |
| 2 | BlurText | Text Animations | Free | `/` Hero Headline | Implemented | `frontend/src/components/reactbits/BlurText.tsx` — Smooth entrance for primary headline |
| 3 | GradientText | Text Animations | Free | `/` Hero & CTA | Implemented | `frontend/src/components/reactbits/GradientText.tsx` — Warm amber highlight on key terms |
| 4 | RotatingText | Text Animations | Free | `/` Hero Subhead | Implemented | `frontend/src/components/reactbits/RotatingText.tsx` — Cycles trigger/connector capabilities |
| 5 | DecryptedText | Text Animations | Free | `/` Event Preview | Implemented | `frontend/src/components/reactbits/DecryptedText.tsx` — Technical telemetry reveal |
| 6 | SpotlightCard | Components | Free | `/`, `/admin` | Implemented | `frontend/src/components/reactbits/SpotlightCard.tsx` — Interactive cursor spotlight on capability/summary cards |
| 7 | MagicBento | Components | Free | `/` Capabilities Grid | Implemented | `frontend/src/components/reactbits/MagicBento.tsx` — Asymmetric SaaS feature bento grid |
| 8 | LogoLoop | Animations | Free | `/` Integrations Marquee | Implemented | `frontend/src/components/reactbits/LogoLoop.tsx` — Infinite horizontal connector strip |
| 9 | CountUp | Text Animations | Free | `/`, `/admin`, `StatTile` | Implemented | `frontend/src/components/reactbits/CountUp.tsx` — Animated numeric KPIs |
| 10 | AnimatedContent | Animations | Free | `/` Sections | Implemented | `frontend/src/components/reactbits/AnimatedContent.tsx` — Scroll-triggered section reveal |
| 11 | AnimatedList | Components | Free | `/` Event Stream | Implemented | `frontend/src/components/reactbits/AnimatedList.tsx` — Staggered live event preview |
| 12 | Magnet | Animations | Free | `/` Primary CTAs | Implemented | `frontend/src/components/reactbits/Magnet.tsx` — Subtle magnetic hover on action buttons |
| 13 | StarBorder | Animations | Free | `/` Hero & Footer CTA | Implemented | `frontend/src/components/reactbits/StarBorder.tsx` — Restrained amber border accent |
| 14 | PillNav | Components | Free | `/` Top Navigation | Implemented | `frontend/src/components/reactbits/PillNav.tsx` — Clean pill-style landing header |
| 15 | Stepper | Components | Free | `/` Execution Walkthrough | Implemented | `frontend/src/components/reactbits/Stepper.tsx` — Interactive 4-stage pipeline walkthrough |
| 16 | ShinyText | Text Animations | Free | `/` Hero | Substituted | Covered by `GradientText` to avoid competing shimmer effects |
| 17 | SplitText | Text Animations | Free | `/` Hero | Substituted | Covered by `BlurText` for unified entrance timing |
| 18 | FadeContent | Animations | Free | `/` Sections | Substituted | Covered by `AnimatedContent` + `@keyframes orynx-fade-up` |
| 19 | GlitchText | Text Animations | Free | N/A | Skipped | Clashes with enterprise reliability brand tone |
| 20 | FuzzyText | Text Animations | Free | N/A | Skipped | Reduces legibility on operational copy |
| 21 | ScrambledText | Text Animations | Free | N/A | Skipped | Redundant with `DecryptedText` |
| 22 | CircularText | Text Animations | Free | N/A | Skipped | Decorative noise; no functional value |
| 23 | TrueFocus | Text Animations | Free | N/A | Skipped | Distracting blur-cycling on static headings |
| 24 | VariableProximity | Text Animations | Free | N/A | Skipped | Requires variable-font axis overhead |
| 25 | TextPressure | Text Animations | Free | N/A | Skipped | Unsuitable for restrained SaaS typography |
| 26 | CurvedLoop | Text Animations | Free | N/A | Skipped | Decorative; `LogoLoop` serves connector showcase cleanly |
| 27 | Particles | Backgrounds | Free | N/A | Skipped | Canvas particle overhead unnecessary with `AuroraBackground` |
| 28 | Squares | Backgrounds | Free | N/A | Skipped | Competes with existing subtle grid background |
| 29 | GridDistortion | Backgrounds | Free | N/A | Skipped | Heavy WebGL shader; hurts low-end GPU performance |
| 30 | LiquidChrome | Backgrounds | Free | N/A | Skipped | Off-brand metallic aesthetic |
| 31 | Iridescence | Backgrounds | Free | N/A | Skipped | Generic AI gradient aesthetic (explicitly avoided) |
| 32 | Balatro | Backgrounds | Free | N/A | Skipped | Game-like swirl; off-brand |
| 33 | Silk | Backgrounds | Free | N/A | Skipped | Redundant with `AuroraBackground` |
| 34 | Hyperspeed | Backgrounds | Free | N/A | Skipped | High-motion Three.js scene; hurts readability |
| 35 | Waves | Backgrounds | Free | N/A | Skipped | Decorative wave mesh; off-brand |
| 36 | DotGrid | Backgrounds | Free | N/A | Skipped | Redundant with Tailwind/CSS surface tokens |
| 37 | TiltedCard | Components | Free | N/A | Skipped | 3D tilt can cause motion discomfort on data cards |
| 38 | PixelCard | Components | Free | N/A | Skipped | Retro pixel aesthetic clashes with ORYNX |
| 39 | BounceCards | Components | Free | N/A | Skipped | Playful overlap; `MagicBento` gives clearer hierarchy |
| 40 | Stack | Components | Free | N/A | Skipped | Drag-stacking hides workflow details |
| 41 | Dock | Components | Free | N/A | Skipped | AppShell sidebar already owns primary navigation |
| 42 | FlowingMenu | Components | Free | N/A | Skipped | Fullscreen hover menu unnecessary on landing |
| 43 | ElasticSlider | Components | Free | N/A | Skipped | No slider control needed on landing/admin |
| 44 | GlassSurface | Components | Free | N/A | Skipped | Overuse of glassmorphism reduces contrast |
| 45 | SplashCursor | Animations | Free | N/A | Skipped | Fullscreen fluid cursor is decorative noise |
| 46 | BlobCursor | Animations | Free | N/A | Skipped | Cursor replacement harms accessibility |
| 47 | Ribbons | Animations | Free | N/A | Skipped | Trailing cursor ribbons distract from content |
| 48 | ClickSpark | Animations | Free | N/A | Skipped | Decorative click sparks not appropriate for enterprise UI |
| 49 | Crosshair | Animations | Free | N/A | Skipped | Unnecessary viewport overlay |
| 50 | Noise | Animations | Free | N/A | Skipped | Film-grain overlay adds visual clutter |
