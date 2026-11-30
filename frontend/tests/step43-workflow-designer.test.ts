import test from "node:test";
import assert from "node:assert/strict";

import { useDesignerStore } from "../src/lib/designer/store.ts";
import {
  validateDesignerDraft,
  wouldCreateCycle,
} from "../src/lib/designer/validation.ts";
import {
  PRIMARY_NAV_ITEMS,
  resolveRouteContext,
} from "../src/components/shell/navigation.ts";

test("designer store creates, updates, connects, and removes nodes/edges with integrity", () => {
  useDesignerStore.getState().resetDraft();

  const id1 = useDesignerStore.getState().addNode("HTTP_CALL", { x: 100, y: 100 });
  const id2 = useDesignerStore.getState().addNode("TRANSFORM", { x: 360, y: 100 });
  assert.equal(useDesignerStore.getState().draft.nodes.length, 2);

  const edgeRes = useDesignerStore.getState().addEdge(id1, id2);
  assert.equal(edgeRes.added, true);
  assert.equal(useDesignerStore.getState().draft.edges.length, 1);

  // Reject self-connection
  const selfRes = useDesignerStore.getState().addEdge(id1, id1);
  assert.equal(selfRes.added, false);

  // Reject duplicate connection
  const dupRes = useDesignerStore.getState().addEdge(id1, id2);
  assert.equal(dupRes.added, false);

  // Reject cycle (id2 -> id1)
  const cycleRes = useDesignerStore.getState().addEdge(id2, id1);
  assert.equal(cycleRes.added, false);
  assert.ok(cycleRes.reason?.toLowerCase().includes("cycle"));

  // Removing node cleans up connected edges
  useDesignerStore.getState().removeNode(id1);
  assert.equal(useDesignerStore.getState().draft.nodes.length, 1);
  assert.equal(useDesignerStore.getState().draft.edges.length, 0);
});

test("designer undo and redo restore draft snapshots deterministically", () => {
  useDesignerStore.getState().resetDraft();
  useDesignerStore.getState().setDraftMeta({ name: "etl-dag", goal: "Run ETL" });
  const n1 = useDesignerStore.getState().addNode("NOOP");
  useDesignerStore.getState().updateNode(n1, { name: "Start Gate" });

  assert.equal(useDesignerStore.getState().draft.nodes[0].name, "Start Gate");

  useDesignerStore.getState().undo();
  assert.equal(useDesignerStore.getState().draft.nodes[0].name, "No-Op Gate");

  useDesignerStore.getState().undo();
  assert.equal(useDesignerStore.getState().draft.nodes.length, 0);

  useDesignerStore.getState().redo();
  assert.equal(useDesignerStore.getState().draft.nodes.length, 1);

  useDesignerStore.getState().redo();
  assert.equal(useDesignerStore.getState().draft.nodes[0].name, "Start Gate");
});

test("validateDesignerDraft enforces backend DagValidator rules and bounds", () => {
  useDesignerStore.getState().resetDraft();
  const emptyReport = validateDesignerDraft(useDesignerStore.getState().draft);
  assert.equal(emptyReport.valid, false);
  assert.ok(emptyReport.issues.some((i) => i.code === "EMPTY_DAG"));

  useDesignerStore.getState().setDraftMeta({
    name: "payment-sync",
    goal: "Fetch and transform payment state",
  });
  const n1 = useDesignerStore.getState().addNode("HTTP_CALL");
  const n2 = useDesignerStore.getState().addNode("TRANSFORM");

  // Missing URL on HTTP_CALL should fail
  const invalidHttp = validateDesignerDraft(useDesignerStore.getState().draft);
  assert.equal(invalidHttp.valid, false);
  assert.ok(invalidHttp.issues.some((i) => i.code === "HTTP_URL_REQUIRED"));
  assert.ok(invalidHttp.issues.some((i) => i.code === "DISCONNECTED_NODE"));

  // Fix HTTP_CALL URL & connect n1 -> n2
  useDesignerStore.getState().updateNode(n1, {
    config: { method: "POST", url: "https://api.example.com/v1/sync" },
    whenJson: '{"op":"EXISTS","path":"tasks.prev.output"}',
  });
  useDesignerStore.getState().addEdge(n1, n2);

  const validReport = validateDesignerDraft(useDesignerStore.getState().draft);
  assert.equal(validReport.valid, true);
  assert.equal(validReport.errorCount, 0);
  assert.equal(validReport.maxDepth, 1);

  // Serialization matches CreateWorkflowRequest DTO
  const payload = useDesignerStore.getState().toCreateWorkflowPayload();
  assert.equal(payload.name, "payment-sync");
  assert.equal(payload.tasks.length, 2);
  assert.deepEqual(payload.tasks[0].dependsOn, []);
  assert.deepEqual(payload.tasks[1].dependsOn, [payload.tasks[0].taskKey]);
  assert.equal(payload.tasks[0].config?.method, "POST");
  assert.equal(payload.tasks[0].config?.url, "https://api.example.com/v1/sync");
});

test("wouldCreateCycle detects multi-hop cycles", () => {
  useDesignerStore.getState().resetDraft();
  const a = useDesignerStore.getState().addNode("NOOP");
  const b = useDesignerStore.getState().addNode("NOOP");
  const c = useDesignerStore.getState().addNode("NOOP");
  useDesignerStore.getState().addEdge(a, b);
  useDesignerStore.getState().addEdge(b, c);

  const { nodes, edges } = useDesignerStore.getState().draft;
  assert.equal(wouldCreateCycle(nodes, edges, c, a), true);
  assert.equal(wouldCreateCycle(nodes, edges, a, c), false);
});

test("navigation includes /designer route and resolves context", () => {
  assert.ok(PRIMARY_NAV_ITEMS.some((item) => item.href === "/designer"));
  assert.deepEqual(resolveRouteContext("/designer"), {
    title: "Workflow Designer",
    section: "Authoring",
  });
});
