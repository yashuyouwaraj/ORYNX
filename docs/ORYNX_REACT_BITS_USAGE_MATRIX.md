# ORYNX React Bits Component Usage Matrix

**Date:** 2026-12-17  
**Catalog Reference:** https://reactbits.dev/get-started/index  
**Implemented Library:** `frontend/src/components/reactbits/` (24 components exported from `index.ts`)

---

## 1. Summary

- **Implemented & Used in Product (24):** `AuroraBackground`, `Beams`, `BlurText`, `BorderGlow`, `CardSwap`, `ChromaGrid`, `CountUp`, `DecryptedText`, `FadeContent`, `FlowingMenu`, `GlareHover`, `GlassIcons`, `GradientText`, `LogoLoop`, `MagicBento`, `Magnet`, `PillNav`, `ReflectiveCard`, `RotatingText`, `SpotlightCard`, `StarBorder`, `Stepper`, `AnimatedContent`, `AnimatedList`.
- **Substituted (3):** Covered by implemented equivalents without duplicate motion.
- **Skipped (23):** Heavy WebGL/3D shaders, cursor trails, or playful overlays incompatible with enterprise operational clarity.

---

## 2. Full 50-Component Matrix

| # | Component | Category | Tier | Page(s) / Section(s) | Status | Rationale / Alternative |
|---|---|---|---|---|---|---|
| 1 | AuroraBackground | Backgrounds | Free | `/` Hero | Implemented | Subtle navy/amber ambient hero backdrop |
| 2 | Beams | Backgrounds | Free | `/` Hero, `/login`, `/register` | Implemented | Lightweight diagonal CSS light beams |
| 3 | BlurText | Text Animations | Free | `/` Hero headline | Implemented | Crisp word-level entrance |
| 4 | GradientText | Text Animations | Free | `/` Hero subhead | Implemented | Warm amber emphasis |
| 5 | RotatingText | Text Animations | Free | `/` Hero capability cycler | Implemented | Cycles real ORYNX trigger/runtime capabilities |
| 6 | DecryptedText | Text Animations | Free | `/` Hero DAG showcase | Implemented | Technical status reveal (`LEASE_FENCED · IDEMPOTENT`) |
| 7 | CountUp | Text Animations | Free | `/`, `/admin`, `StatTile` | Implemented | Tabular KPI counters |
| 8 | FadeContent | Animations | Free | All authenticated pages (`PageHeader`) | Implemented | Unified page header entrance across 18+ routes |
| 9 | AnimatedContent | Animations | Free | `/` Integrations section | Implemented | Reduced-motion-safe scroll reveal |
| 10 | AnimatedList | Components | Free | `/` Reliability, `/admin` Audit Log | Implemented | Staggered operational event rows |
| 11 | SpotlightCard | Components | Free | `/`, `/admin`, `/login`, `/register`, `/integrations` | Implemented | Interactive cursor-spotlight surface cards |
| 12 | BorderGlow | Components | Free | `/` Hero DAG Showcase | Implemented | Focused active panel border accent |
| 13 | GlareHover | Animations | Free | `/` Reliability event cards | Implemented | Subtle diagonal sheen on hover |
| 14 | GlassIcons | Components | Free | `/`, `/login`, `/register`, `/integrations` | Implemented | Layered navy/amber/cyan/emerald icon badges |
| 15 | MagicBento | Components | Free | `/` Platform Capabilities | Implemented | Asymmetric 6-column SaaS feature grid |
| 16 | ChromaGrid | Components | Free | `/` Integrations Ecosystem | Implemented | Radial-accent integration capability cards |
| 17 | CardSwap | Components | Free | `/` Architecture Walkthrough | Implemented | Interactive 3-stage product walkthrough |
| 18 | FlowingMenu | Components | Free | `/` Reliability Quick-Jump | Implemented | Clean arrow-shift navigation links |
| 19 | ReflectiveCard | Components | Free | `/` Capabilities Bento | Implemented | Precision metallic-edge surface cards |
| 20 | LogoLoop | Animations | Free | `/` Integrations Marquee | Implemented | Continuous supported-provider strip |
| 21 | Magnet | Animations | Free | `/` Hero Primary CTA | Implemented | Subtle magnetic hover on Launch Workspace CTA |
| 22 | StarBorder | Animations | Free | `/` CTAs, `/login`, `/register` | Implemented | Restrained amber border highlight |
| 23 | PillNav | Components | Free | `/admin` Console Tabs | Implemented | Compact tab switcher with counts |
| 24 | Stepper | Components | Free | `/` Architecture Walkthrough | Implemented | Interactive 4-step pipeline walkthrough |
| 25 | ShinyText | Text Animations | Free | `/` Hero | Substituted | Covered by `GradientText` |
| 26 | SplitText | Text Animations | Free | `/` Hero | Substituted | Covered by `BlurText` |
| 27 | TextType | Text Animations | Free | `/` Hero | Substituted | Covered by `RotatingText` |
| 28 | GlitchText | Text Animations | Free | N/A | Skipped | Off-brand for enterprise reliability |
| 29 | FuzzyText | Text Animations | Free | N/A | Skipped | Hurts readability |
| 30 | ScrambledText | Text Animations | Free | N/A | Skipped | Covered by `DecryptedText` |
| 31 | CircularText | Text Animations | Free | N/A | Skipped | Decorative noise |
| 32 | TrueFocus | Text Animations | Free | N/A | Skipped | Distracting blur cycling |
| 33 | VariableProximity | Text Animations | Free | N/A | Skipped | Unnecessary variable-font axis overhead |
| 34 | TextPressure | Text Animations | Free | N/A | Skipped | Unsuitable for SaaS typography |
| 35 | CurvedLoop | Text Animations | Free | N/A | Skipped | `LogoLoop` is cleaner for integrations |
| 36 | Particles | Backgrounds | Free | N/A | Skipped | Canvas particle overhead unnecessary |
| 37 | GridDistortion | Backgrounds | Free | N/A | Skipped | Heavy WebGL shader |
| 38 | LiquidChrome | Backgrounds | Free | N/A | Skipped | Off-brand metallic look |
| 39 | Iridescence | Backgrounds | Free | N/A | Skipped | Generic AI gradient aesthetic |
| 40 | Hyperspeed | Backgrounds | Free | N/A | Skipped | High-motion Three.js scene |
| 41 | Waves | Backgrounds | Free | N/A | Skipped | Decorative mesh |
| 42 | TiltedCard | Components | Free | N/A | Skipped | 3D tilt hurts data-card legibility |
| 43 | PixelCard | Components | Free | N/A | Skipped | Retro aesthetic clashes with ORYNX |
| 44 | BounceCards | Components | Free | N/A | Skipped | `CardSwap` gives clearer product walkthrough |
| 45 | Stack | Components | Free | N/A | Skipped | Covered by `CardSwap` |
| 46 | Dock | Components | Free | N/A | Skipped | `AppShell` sidebar owns navigation |
| 47 | SplashCursor | Animations | Free | N/A | Skipped | Fullscreen fluid cursor is decorative noise |
| 48 | BlobCursor | Animations | Free | N/A | Skipped | Cursor replacement harms accessibility |
| 49 | Ribbons | Animations | Free | N/A | Skipped | Trailing cursor ribbons distract from content |
| 50 | ClickSpark | Animations | Free | N/A | Skipped | Decorative click sparks not appropriate for enterprise UI |
