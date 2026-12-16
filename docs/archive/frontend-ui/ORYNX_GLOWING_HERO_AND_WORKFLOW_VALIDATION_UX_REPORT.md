# ORYNX Glowing Landing Page & Workflow Designer Validation UX Report

**Date:** 2026-12-17  
**Scope:** Part 1 (Animated React Bits Landing Page Background) & Part 2 (Workflow Designer `"Workflow setup"` Validation UX)

---

## 1. Landing Page Animated Background (React Bits)

### Components Implemented & Used
- **`Threads`** (`frontend/src/components/reactbits/Threads.tsx`): Canvas 2D flowing sine-wave network lines in luminous cobalt blue (`rgba(56, 189, 248, ...)`) and warm amber (`rgba(245, 158, 63, ...)`).
- **`Particles`** (`frontend/src/components/reactbits/Particles.tsx`): Canvas 2D gently drifting glowing blue and amber nodes with soft pulsing halo.
- **`GridScan`** (`frontend/src/components/reactbits/GridScan.tsx`): Perspective technical grid (`perspective(520px) rotateX(58deg)`) at the bottom of the hero with an amber/blue horizon glow fading smoothly into the next section.
- **`Beams`** (`frontend/src/components/reactbits/Beams.tsx`) & **`AuroraBackground`** (`frontend/src/components/reactbits/AuroraBackground.tsx`): Atmospheric directional light behind the hero.

### Layering, Readability & Reduced-Motion
- All decorative background layers live inside `<div aria-hidden="true" className="pointer-events-none absolute inset-0 z-0">` behind `<AuroraBackground className="relative z-10">` in `frontend/src/components/landing/PublicLandingView.tsx`.
- Soft blue radial illumination sits behind the headline, soft amber radial illumination frames the interactive `prod-security-triage.dag` preview, and a dark readability scrim (`linear-gradient(90deg, rgba(7,14,27,0.72) ...)`) preserves text contrast.
- `Threads` and `Particles` use `IntersectionObserver` to pause offscreen rendering and check `window.matchMedia("(prefers-reduced-motion: reduce)")` to render a static frame for reduced-motion users.

---

## 2. Workflow Designer Validation UX (`Workflow setup`)

### Root Cause
`NodeInspector.tsx` previously rendered a raw `"Workflow & Validation — N errors"` list directly from `validation.ts` (`"Workflow name is required before creating a workflow."`, `"Workflow goal is required by the orchestrator contract."`, `"Workflow DAG must contain at least one task node."`), which felt technical and disconnected from the inline actions needed to resolve them.

### Solution (Preserving All Backend Contracts & Validation Rules)
- **Setup Summarizer (`frontend/src/lib/designer/setupStatus.ts`):** `summarizeWorkflowSetup(draft, validation)` maps `WORKFLOW_NAME_REQUIRED`, `WORKFLOW_GOAL_REQUIRED`, and `EMPTY_DAG` from `validation.ts` without weakening any backend or DAG validation rule.
- **Polished `"Workflow setup"` Panel (`frontend/src/components/designer/NodeInspector.tsx`):**
  - Dynamic summary pill: `"3 items to resolve"` -> `"2 items to resolve"` -> `"1 item to resolve"` -> `"Your workflow is ready"`.
  - **Card 1:** `"Give your workflow a name"` + helper `"Choose a recognizable name so you can find this workflow later."` + inline `#designer-workflow-name` input + completion badge.
  - **Card 2:** `"What should this workflow accomplish?"` + helper `"Describe the outcome this workflow is designed to achieve."` + inline `#designer-workflow-goal` textarea + completion badge.
  - **Card 3:** `"Your workflow needs its first task"` + helper `"Add an action or task node to begin building your automation."` + `"Add first node"` button wired to `onAddFirstNode` (opens mobile palette drawer or focuses desktop node palette search—never creates a fake node).
  - Node & DAG structural checks (`otherIssues`) render cleanly below without duplicating the 3 setup items.
- **Empty Canvas & Invalid Save Behavior (`frontend/src/components/designer/WorkflowDesigner.tsx`):**
  - Empty canvas onboarding upgraded with `SpotlightCard`, `GlassIcons`, and `Add HTTP Call` / `Add Transform` / `Configure Trigger` actions.
  - Clicking Save/Create while invalid opens the mobile inspector drawer if needed and scrolls/focuses the first invalid field (`#designer-workflow-name` or `#designer-workflow-goal`) while preserving all draft data.

---

## 3. Verification Results

| Check | Result |
|---|---|
| `cd frontend && npx tsc --noEmit` | Exit `0` |
| `cd frontend && npx eslint ...` | Exit `0` (0 errors; 1 pre-existing/unused `StatusBadge` warning in `NodeInspector.tsx`) |
| `cd frontend && node --test` (`workflow-setup-validation`, `auth-login-errors`, `organization-admin-regression`, `phase2-connectors`, `phase3-workflow-nodes`, `step43-workflow-designer`) | `32/32` passed |
| `cd frontend && npm run build` | Exit `0`, 24/24 routes |
| Docker Compose `orynx-frontend-1` | Rebuilt and `healthy`; `GET http://localhost:3000/designer` -> HTTP `200` |
| Headless Chrome Desktop Screenshot (`1440x900`) | Captured `landing-glow-desktop.png` and verified glowing `Threads`, `Particles`, `GridScan`, soft amber preview glow, and high text contrast |
| `git diff --cached --name-only` | `0` staged files |

### Remaining Limitations
- Interactive headless browser subagent delegation remained blocked by the host's provisional root session hook; desktop visual verification was performed via direct headless Chrome screenshot capture (`--headless=new`).
