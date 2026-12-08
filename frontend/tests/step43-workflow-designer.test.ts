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
  });
  useDesignerStore.getState().addEdge(n1, n2);
  const n1Key = useDesignerStore
    .getState()
    .draft.nodes.find((n) => n.id === n1)!.taskKey;
  useDesignerStore.getState().updateNode(n2, {
    whenJson: `{"operator":"EXISTS","left":"{{tasks.${n1Key}.output.statusCode}}"}`,
  });

  const validReport = validateDesignerDraft(useDesignerStore.getState().draft);
  assert.equal(validReport.valid, true);
  assert.equal(validReport.errorCount, 0);
  assert.equal(validReport.maxDepth, 2);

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

test("validateDesignerDraft enforces retryPolicy ordering, URL credentials ban, secret restriction, and 1-indexed depth=32 limit", () => {
  useDesignerStore.getState().resetDraft();
  useDesignerStore.getState().setDraftMeta({ name: "sec-check", goal: "Verify rules" });

  const httpId = useDesignerStore.getState().addNode("HTTP_CALL");
  useDesignerStore.getState().updateNode(httpId, {
    config: { method: "GET", url: "https://user:secret@example.com/hook" },
    retryPolicy: { initialBackoffMs: 20000, maxBackoffMs: 5000, backoffMultiplier: 2 },
    whenJson: '{"op":"EQ","path":"{{secret:KEY}}","value":"x"}',
  });

  const nonHttpId = useDesignerStore.getState().addNode("TRANSFORM");
  useDesignerStore.getState().updateNode(nonHttpId, {
    config: { rawConfigJson: '{"token":"{{secret:API_KEY}}"}' },
  });
  useDesignerStore.getState().addEdge(httpId, nonHttpId);

  const report = validateDesignerDraft(useDesignerStore.getState().draft);
  assert.equal(report.valid, false);
  const codes = new Set(report.issues.map((i) => i.code));
  assert.ok(codes.has("HTTP_URL_CREDENTIALS_FORBIDDEN"));
  assert.ok(codes.has("INVALID_RETRY_BACKOFF_ORDER"));
  assert.ok(codes.has("SECRET_FORBIDDEN_IN_WHEN"));
  assert.ok(codes.has("SECRET_RESTRICTED_TO_HTTP_CALL"));

  // Verify 33-node chain exceeds MAX_DEPTH=32 (1-indexed)
  useDesignerStore.getState().resetDraft();
  useDesignerStore.getState().setDraftMeta({ name: "deep-dag", goal: "Depth check" });
  let prev = useDesignerStore.getState().addNode("NOOP");
  for (let i = 1; i < 33; i++) {
    const next = useDesignerStore.getState().addNode("NOOP");
    useDesignerStore.getState().addEdge(prev, next);
    prev = next;
  }
  const deepReport = validateDesignerDraft(useDesignerStore.getState().draft);
  assert.equal(deepReport.valid, false);
  assert.equal(deepReport.maxDepth, 33);
  assert.ok(deepReport.issues.some((i) => i.code === "MAX_DEPTH_EXCEEDED"));
});

test("beginDragHistory enables undo/redo of node position changes", () => {
  useDesignerStore.getState().resetDraft();
  const id = useDesignerStore.getState().addNode("NOOP", { x: 100, y: 100 });
  useDesignerStore.getState().beginDragHistory();
  useDesignerStore.getState().setNodePositions([{ id, position: { x: 420, y: 260 } }], false);
  assert.deepEqual(useDesignerStore.getState().draft.nodes[0].position, { x: 420, y: 260 });

  useDesignerStore.getState().undo();
  assert.deepEqual(useDesignerStore.getState().draft.nodes[0].position, { x: 100, y: 100 });

  useDesignerStore.getState().redo();
  assert.deepEqual(useDesignerStore.getState().draft.nodes[0].position, { x: 420, y: 260 });
});

test("task priority is preserved in toCreateWorkflowPayload, definitionToDesignerDraft, and export/import JSON", async () => {
  const {
    definitionToDesignerDraft,
    exportWorkflowDraftToJson,
    parseAndValidateWorkflowImportJson,
    resolveScopedExecution,
  } = await import("../src/lib/designer/serialization.ts");
  useDesignerStore.getState().resetDraft();
  useDesignerStore.getState().setDraftMeta({ name: "Priority Flow", goal: "Verify priority" });
  const id1 = useDesignerStore.getState().addNode("ECHO");
  const id2 = useDesignerStore.getState().addNode("NOOP");
  useDesignerStore.getState().updateNode(id1, { priority: "HIGH" });
  useDesignerStore.getState().updateNode(id2, { priority: "CRITICAL" });

  const payload = useDesignerStore.getState().toCreateWorkflowPayload();
  assert.equal(payload.tasks[0]?.priority, "HIGH");
  assert.equal(payload.tasks[1]?.priority, "CRITICAL");

  const rehydrated = definitionToDesignerDraft({
    name: payload.name,
    goal: payload.goal,
    tasks: payload.tasks,
  });
  assert.equal(rehydrated.nodes[0]?.priority, "HIGH");
  assert.equal(rehydrated.nodes[1]?.priority, "CRITICAL");

  const exportedJson = exportWorkflowDraftToJson(rehydrated);
  const imported = parseAndValidateWorkflowImportJson(exportedJson);
  assert.equal(imported.error, undefined);
  assert.equal(imported.draft?.nodes[0]?.priority, "HIGH");
  assert.equal(imported.draft?.nodes[1]?.priority, "CRITICAL");

  const scoped = {
    workflowId: 10,
    execution: { id: 55, status: "COMPLETED", startedAt: 1000 },
  };
  assert.equal(resolveScopedExecution(scoped, 10)?.id, 55);
  assert.equal(resolveScopedExecution(scoped, 11), null);
  assert.equal(resolveScopedExecution(scoped, null), null);
});
