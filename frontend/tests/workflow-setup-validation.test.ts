import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join } from "node:path";

import { summarizeWorkflowSetup } from "../src/lib/designer/setupStatus.ts";
import { validateDesignerDraft } from "../src/lib/designer/validation.ts";
import type { DesignerDraft, DesignerNode } from "../src/lib/designer/types.ts";

function makeNode(overrides: Partial<DesignerNode> = {}): DesignerNode {
  return {
    id: "n1",
    taskKey: "step_1",
    name: "Echo Step",
    taskType: "ECHO",
    position: { x: 100, y: 100 },
    timeoutMs: 15000,
    maxRetries: 1,
    priority: "NORMAL",
    joinPolicy: "ALL_SUCCESS",
    retryPolicy: {},
    whenJson: "",
    config: {},
    ...overrides,
  };
}

function makeDraft(overrides: Partial<DesignerDraft> = {}): DesignerDraft {
  return {
    name: "",
    goal: "",
    nodes: [],
    edges: [],
    ...overrides,
  };
}

test("1. empty name, empty goal, empty DAG -> 3 items to resolve", () => {
  const draft = makeDraft();
  const validation = validateDesignerDraft(draft);
  const setup = summarizeWorkflowSetup(draft, validation);

  assert.equal(validation.valid, false);
  assert.equal(setup.hasName, false);
  assert.equal(setup.hasGoal, false);
  assert.equal(setup.hasTask, false);
  assert.equal(setup.blockingCount, 3);
  assert.equal(setup.summaryLabel, "3 items to resolve");
  assert.equal(setup.firstInvalidTarget, "name");
});

test("2. name entered, goal & DAG missing -> 2 items to resolve", () => {
  const draft = makeDraft({ name: "Nightly Sync" });
  const validation = validateDesignerDraft(draft);
  const setup = summarizeWorkflowSetup(draft, validation);

  assert.equal(setup.hasName, true);
  assert.equal(setup.hasGoal, false);
  assert.equal(setup.hasTask, false);
  assert.equal(setup.blockingCount, 2);
  assert.equal(setup.summaryLabel, "2 items to resolve");
  assert.equal(setup.firstInvalidTarget, "goal");
});

test("3. name and goal entered, DAG still empty -> 1 item to resolve", () => {
  const draft = makeDraft({ name: "Nightly Sync", goal: "Reconcile orders" });
  const validation = validateDesignerDraft(draft);
  const setup = summarizeWorkflowSetup(draft, validation);

  assert.equal(setup.hasName, true);
  assert.equal(setup.hasGoal, true);
  assert.equal(setup.hasTask, false);
  assert.equal(setup.blockingCount, 1);
  assert.equal(setup.summaryLabel, "1 item to resolve");
  assert.equal(setup.firstInvalidTarget, "task");
});

test("4. first task added, metadata missing -> 2 items to resolve", () => {
  const draft = makeDraft({ nodes: [makeNode()] });
  const validation = validateDesignerDraft(draft);
  const setup = summarizeWorkflowSetup(draft, validation);

  assert.equal(setup.hasName, false);
  assert.equal(setup.hasGoal, false);
  assert.equal(setup.hasTask, true);
  assert.equal(setup.blockingCount, 2);
  assert.equal(setup.summaryLabel, "2 items to resolve");
});

test("5. all three requirements satisfied -> Your workflow is ready", () => {
  const draft = makeDraft({
    name: "Nightly Sync",
    goal: "Reconcile orders across warehouses",
    nodes: [makeNode()],
  });
  const validation = validateDesignerDraft(draft);
  const setup = summarizeWorkflowSetup(draft, validation);

  assert.equal(validation.valid, true);
  assert.equal(setup.blockingCount, 0);
  assert.equal(setup.summaryLabel, "Your workflow is ready");
  assert.equal(setup.firstInvalidTarget, null);
});

test("6. invalid node config surfaces in otherIssues and blocks readiness", () => {
  const draft = makeDraft({
    name: "HTTP Flow",
    goal: "Call webhook",
    nodes: [
      makeNode({
        taskType: "HTTP_CALL",
        config: { method: "GET", url: "" },
      }),
    ],
  });
  const validation = validateDesignerDraft(draft);
  const setup = summarizeWorkflowSetup(draft, validation);

  assert.equal(validation.valid, false);
  assert.ok(setup.otherIssues.length > 0, "Invalid node config must appear in otherIssues");
  assert.equal(setup.firstInvalidTarget, "node");
});

test("NodeInspector and PublicLandingView integrate Workflow setup UX and glowing background layers", () => {
  const inspectorSrc = readFileSync(join(process.cwd(), "src/components/designer/NodeInspector.tsx"), "utf8");
  for (const phrase of [
    "Workflow setup",
    "Give your workflow a name",
    "What should this workflow accomplish?",
    "Your workflow needs its first task",
    "Add first node",
  ]) {
    assert.ok(inspectorSrc.includes(phrase), `NodeInspector must include "${phrase}"`);
  }

  const landingSrc = readFileSync(join(process.cwd(), "src/components/landing/PublicLandingView.tsx"), "utf8");
  const headerSrc = readFileSync(join(process.cwd(), "src/components/landing/LandingGlassHeader.tsx"), "utf8");
  const bgSrc = readFileSync(join(process.cwd(), "src/components/landing/LandingHoloMosaicBackground.tsx"), "utf8");
  assert.ok(landingSrc.includes("LandingHoloMosaicBackground"), "PublicLandingView must mount LandingHoloMosaicBackground");
  assert.ok(landingSrc.includes("LandingGlassHeader"), "PublicLandingView must mount LandingGlassHeader");
  assert.ok(!landingSrc.includes("Durable DAG Orchestration"), "Hero badge must be removed");
  assert.ok(landingSrc.includes("Automate critical") && landingSrc.includes("workflows with") && landingSrc.includes("whitespace-nowrap"), "Hero headline must enforce 3-line structure");
  assert.ok(headerSrc.includes("@/components/GlassSurface"), "LandingGlassHeader must use official React Bits GlassSurface");
  assert.ok(headerSrc.includes("Neon%20Oryx%20Orbital%20App%20Icon.png"), "LandingGlassHeader must use official ORYNX app icon");
  assert.ok(headerSrc.includes('href="/login"') && headerSrc.includes('href="/workspace"'), "LandingGlassHeader must preserve /login and /workspace links");
  assert.ok(headerSrc.includes("#product") && headerSrc.includes("#integrations") && headerSrc.includes("#reliability"), "LandingGlassHeader must include Product, Integrations, and Reliability links");
  assert.ok(headerSrc.includes("aria-expanded={mobileMenuOpen}"), "LandingGlassHeader must include accessible mobile menu toggle");
  assert.ok(bgSrc.includes("HoloMosaic") && bgSrc.includes("mouseInteraction={true}") && bgSrc.includes("flipOnClick={true}"), "LandingHoloMosaicBackground must enable real HoloMosaic mouse & click interaction");
});
