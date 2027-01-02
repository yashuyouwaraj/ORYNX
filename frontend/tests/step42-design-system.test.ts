import test from "node:test";
import assert from "node:assert/strict";

import { orynxTokens } from "../src/theme/tokens.ts";
import {
  PRIMARY_NAV_ITEMS,
  resolveRouteContext,
} from "../src/components/shell/navigation.ts";
import { useUiStore } from "../src/store/ui-store.ts";
import {
  animateEntranceStagger,
  animateOverlayReveal,
  prefersReducedMotion,
} from "../src/lib/motion.ts";

test("orynxTokens defines dark-first canvas, surface hierarchy, and semantic tokens", () => {
  assert.equal(orynxTokens.color.canvas, "#070E1B");
  assert.equal(orynxTokens.color.surface, "#0C1628");
  assert.equal(orynxTokens.color.accent, "#F59E3F");
  assert.ok(orynxTokens.spacing.sidebarExpanded > orynxTokens.spacing.sidebarCollapsed);
  assert.ok(orynxTokens.motion.durationFast < orynxTokens.motion.durationNormal);
});

test("navigation config exposes only real application routes and resolves context", () => {
  assert.deepEqual(
    PRIMARY_NAV_ITEMS.map((item) => item.href),
    [
      "/workspace",
      "/workflows",
      "/schedules",
      "/approvals",
      "/webhooks",
      "/forms",
      "/workers",
      "/designer",
      "/templates",
      "/integrations",
      "/capabilities",
      "/agents",
      "/memory",
      "/artifacts",
      "/marketplace",
      "/intelligence",
      "/observability",
      "/analytics",
      "/organization",
      "/permissions",
      "/admin",
    ],
  );
  assert.deepEqual(resolveRouteContext("/"), {
    title: "Control Plane",
    section: "Workspace",
  });
  assert.deepEqual(resolveRouteContext("/observability"), {
    title: "Observability & Traces",
    section: "Telemetry",
  });
});

test("useUiStore manages sidebar, command palette, shortcuts modal, and workflow state", () => {
  const initial = useUiStore.getState();
  assert.equal(initial.sidebarCollapsed, false);
  assert.equal(initial.commandPaletteOpen, false);

  initial.toggleSidebar();
  assert.equal(useUiStore.getState().sidebarCollapsed, true);
  initial.setSidebarCollapsed(false);

  initial.setCommandPaletteOpen(true);
  assert.equal(useUiStore.getState().commandPaletteOpen, true);
  initial.setCommandPaletteOpen(false);

  initial.setWsStatus("connected");
  assert.equal(useUiStore.getState().wsStatus, "connected");
  initial.setWsStatus("idle");
});

test("GSAP motion helpers handle SSR and null elements safely without throwing", () => {
  assert.equal(prefersReducedMotion(), true);
  const cleanupStagger = animateEntranceStagger(null);
  const cleanupOverlay = animateOverlayReveal(null);
  assert.equal(typeof cleanupStagger, "function");
  assert.equal(typeof cleanupOverlay, "function");
  cleanupStagger();
  cleanupOverlay();
});
