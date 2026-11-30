# Step 42 — Platform UI Foundation, Design System & Linear-Inspired Product Experience

## 1. Design Philosophy & Visual Identity

OrynX's frontend foundation establishes a **dark-first, high-density developer control plane** inspired by the visual restraint and engineering precision of **Linear**, the workflow clarity of **Temporal**, the typographic discipline of **Vercel**, and the investigation density of **Sentry** and **Grafana**.

### Core Principles Adopted
- **Restrained Surface Hierarchy:** Four-step dark surface progression (`#090A0D` canvas → `#0F1116` primary surface → `#161922` elevated surface → `#1D212D` interactive hover) separated by `1px` hairline borders (`rgba(255,255,255,0.06)`–`0.09`).
- **Intentional Accent Usage:** OrynX Indigo (`#5E6AD2` / `#6E7BF2`) is reserved strictly for active focus rings, primary actions, and selected navigation state—never decorative gradients or glowing card borders.
- **Compact Information Density:** Replaced redundant oversized metric cards with a single unified `StatStrip` (`tabular-nums` monospace values) and a tabbed right-rail inspector (`Timeline`, `Health`, `Latency`, `Activity`).
- **Truthful Operational State:** Explicit loading skeletons, actionable error banners with retry callbacks, and empty states without fabricated metrics or mock search results.

---

## 2. Design Tokens (`src/theme/tokens.ts`)

Centralized tokens govern all visual decisions:
- **Canvas & Surfaces:** `canvas` (`#090A0D`), `surface` (`#0F1116`), `surfaceElevated` (`#161922`), `surfaceOverlay` (`#1C202B`), `surfaceHover` (`#1D212D`), `surfaceActive` (`#232838`).
- **Semantic Statuses:**
  - `success` (`#22C55E`) — `COMPLETED`, `HEALTHY`, `CONNECTED`
  - `info` (`#06B6D4`) — `RUNNING`, `IN_PROGRESS`
  - `warning` (`#F59E0B`) — `RETRYING`, `PENDING`, `RECONNECTING`, `WARNING`
  - `error` (`#EF4444`) — `FAILED`, `CRITICAL`, `ERROR`
  - `accent` (`#5E6AD2`) — `CANCELLED`, primary interactive focus
- **Typography:**
  - `Geist` (`--font-geist-sans`) for UI chrome, titles (`20px`), section headers (`14px`), and body (`13px`).
  - `Geist Mono` (`--font-geist-mono`) with `tabular-nums` for workflow IDs, W3C `traceId`/`spanId`, timestamps, durations, and keyboard shortcut hints.
- **Radii:** Crisp technical corners (`4px` badges/kbd, `6px` inputs/buttons, `8px` panels/tables, `10px` dialogs).
- **Spacing:** `228px` expanded sidebar / `56px` collapsed sidebar, `48px` sticky top header, `1440px` max content width.

---

## 3. Material UI Theme & Component Architecture

### MUI Customization (`src/theme/theme.ts` & `src/components/providers/AppProviders.tsx`)
- Uses `@mui/material-nextjs/v16-appRouter` (`AppRouterCacheProvider`) with `ThemeProvider` and `CssBaseline`.
- Strips default Material elevation, uppercase button transforms, and heavy ripple effects (`disableRipple: true`, `disableElevation: true`).
- Overrides `MuiButton`, `MuiIconButton`, `MuiTooltip`, `MuiDialog`, `MuiDrawer`, `MuiMenu`, `MuiMenuItem`, `MuiOutlinedInput`, `MuiSelect`, `MuiTabs`, `MuiTab`, `MuiTableCell`, `MuiTableRow`, `MuiChip`, `MuiSkeleton`, and `MuiDivider` to enforce OrynX tokens and accessible `:focus-visible` outlines.

### Reusable UI Primitives (`src/components/ui/`)
- `PageHeader` — Breadcrumbs, page title, subtitle, and right-aligned action slot.
- `SectionHeader` — Compact section heading with optional count badge and controls.
- `StatStrip` / `StatTile` — Cohesive 6-column operational metrics bar with hairline dividers.
- `StatusBadge` — Semantic status pill with subtle indicator dot and pulse for active `RUNNING` states.
- `EmptyState`, `ErrorState`, `LoadingSkeleton` — Accessible (`role="status"`, `role="alert"`) state views with retry actions.

---

## 4. Application Shell, Navigation & Command Palette

### `AppShell` (`src/components/shell/AppShell.tsx`)
- **Collapsible Desktop Sidebar:** `228px` expanded / `56px` collapsed (`[` keyboard shortcut), persisted in `useUiStore`. Displays OrynX identity, real routes (`Workspace` `/`, `Observability` `/observability`), Bearer session status, and keyboard shortcut dialog (`?`).
- **Responsive Mobile Drawer:** MUI `Drawer` triggered from the sticky `48px` header on `< lg` viewports.
- **Top Header Bar:** Dynamic route breadcrumbs, `Ctrl/Cmd+K` Command Palette trigger, live WebSocket status badge (`Stream live`, `Connecting`, `Reconnecting`, `Auth required`), and mobile navigation button.

### `CommandPalette` (`src/components/command/CommandPalette.tsx`)
- Accessible MUI `Dialog` with keyboard navigation (`ArrowUp`, `ArrowDown`, `Enter`, `Escape`).
- Supports route navigation (`/` and `/observability`), layout actions (toggle sidebar), direct 32-char hexadecimal W3C `traceId` jump to `/observability?traceId=...`, and live filtering over **loaded** workspace workflows (`useUiStore.workspaceWorkflows`).
- Does **not** fabricate search results; explicitly indicates local/loaded state scope until a backend search endpoint is introduced in future milestones.

---

## 5. GSAP Motion Engineering (`src/lib/motion.ts`)

- All GSAP animations check `prefersReducedMotion()` and execute inside `gsap.context()` with deterministic cleanup (`ctx.revert()`) on React unmount.
- `animateEntranceStagger`: Subtle `8px` vertical + opacity reveal (`0.2s`, `power2.out`) on workspace sections (`transform` and `opacity` only, avoiding layout shift).
- `animateOverlayReveal`: Fast (`0.12s`) scale + opacity reveal for the Command Palette surface.
- Simple hover/focus transitions use CSS `140ms` transitions.

---

## 6. Accessibility & Responsiveness

- **Keyboard & Focus:** Skip-to-main-content link, global keyboard shortcuts (`Ctrl/Cmd+K`, `[`, `?`, `Esc`) guarded against firing inside form inputs, visible `:focus-visible` rings, ARIA roles (`listbox`, `option`, `alert`, `status`, `aria-current="page"`).
- **Reduced Motion:** Both CSS (`@media (prefers-reduced-motion: reduce)`) and GSAP (`prefersReducedMotion()`) suppress non-essential motion.
- **Responsive Breakpoints:** Desktop-first `1440px` workspace grid (`xl:grid-cols-[minmax(0,1fr)_400px]`), collapsible sidebar at `lg`, mobile slide-over `Drawer` on `< lg`, and scrollable tables/SVG canvas.

---

## 7. Verification & Limitations

### Automated Verification Executed
- `npm run lint` — **0 errors, 0 warnings**
- `npm run typecheck` (`tsc --noEmit`) — **0 errors**
- `npm test` (`node --test tests/*.test.ts`) — **23/23 passed** (including `tests/step42-design-system.test.ts`)
- `npm run build` (`next build`) — **Succeeded** (`/`, `/_not-found`, `/observability`)
- `npm audit` — **0 vulnerabilities**

### Visual / Browser Verification Limitation
- Live Chrome DevTools inspection via the `browser` subagent could not attach because Chrome remote debugging (`DevToolsActivePort`) was not enabled on the host browser instance. Visual layout, interactive flows, and mobile responsiveness were verified at the code, TypeScript, CSS, and Next.js build levels, and await live browser inspection once Chrome remote debugging is active.

---

## 8. Guidance for Steps 43–55

1. **New Pages:** Wrap every new route in `<AppShell>` and start with `<PageHeader breadcrumbs={...} actions={...} />`.
2. **Data Views:** Use `StatStrip` / `StatTile` for top-level summaries, MUI `Table` (inherits OrynX theme) for structured lists, and `EmptyState` / `ErrorState` / `LoadingSkeleton` for all async states.
3. **Navigation:** Register new routes in `src/components/shell/navigation.ts` (`PRIMARY_NAV_ITEMS` and `resolveRouteContext`) so sidebar and command palette stay synchronized.
4. **Motion:** Use `animateEntranceStagger` or `gsap.context()` helpers in `src/lib/motion.ts`; never animate layout properties (`width`, `height`, `top`, `left`) via GSAP on large lists.
