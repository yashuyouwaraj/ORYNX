import assert from "node:assert/strict";
import test from "node:test";

import { exportWorkflowDraftToJson } from "../src/lib/designer/serialization.ts";
import { TASK_TYPE_CATALOG, type DesignerDraft, type DesignerTaskType } from "../src/lib/designer/types.ts";
import { validateDesignerDraft } from "../src/lib/designer/validation.ts";

test("TASK_TYPE_CATALOG includes all 9 Phase 3 workflow-building nodes", () => {
  const types = new Set(TASK_TYPE_CATALOG.map((t) => t.type));
  for (const t of [
    "IF_ELSE",
    "SWITCH",
    "MERGE",
    "LOOP",
    "WAIT",
    "CALL_WORKFLOW",
    "DATA_MAP",
    "CSV_PARSE",
    "HTML_EXTRACT",
  ]) {
    assert.ok(types.has(t as never), `Missing Phase 3 catalog type ${t}`);
  }
});

test("validateDesignerDraft and exportWorkflowDraftToJson accept all 9 Phase 3 nodes", () => {
  const mkNode = (id: string, taskKey: string, taskType: DesignerTaskType, rawConfigJson: string) => ({
    id,
    taskKey,
    name: taskKey,
    taskType,
    position: { x: 0, y: 0 },
    joinPolicy: "ALL_SUCCESS" as const,
    timeoutMs: 30_000,
    maxRetries: 2,
    retryPolicy: {},
    config: { rawConfigJson },
    whenJson: "",
  });

  const draft: DesignerDraft = {
    name: "Phase 3 Full Flow",
    goal: "Test all 9 Phase 3 node types",
    nodes: [
      mkNode("n1", "if1", "IF_ELSE", JSON.stringify({ condition: { left: 10, operator: "EQ", right: 10 } })),
      mkNode("n2", "sw1", "SWITCH", JSON.stringify({ value: "PRO", cases: [{ name: "pro", equals: "PRO" }] })),
      mkNode("n3", "mg1", "MERGE", JSON.stringify({ mode: "COMBINE_OBJECTS" })),
      mkNode("n4", "lp1", "LOOP", JSON.stringify({ items: [1, 2, 3], mode: "COLLECT", maxIterations: 100 })),
      mkNode("n5", "wt1", "WAIT", JSON.stringify({ durationSeconds: 60 })),
      mkNode("n6", "cw1", "CALL_WORKFLOW", JSON.stringify({ targetWorkflowId: 42, input: { hello: "world" } })),
      mkNode("n7", "dm1", "DATA_MAP", JSON.stringify({ mappings: [{ target: "a.b", source: "val", type: "STRING" }] })),
      mkNode("n8", "cs1", "CSV_PARSE", JSON.stringify({ csv: "a,b\n1,2", delimiter: ",", hasHeader: true })),
      mkNode("n9", "ht1", "HTML_EXTRACT", JSON.stringify({ html: "<h1>Hi</h1>", selectors: [{ name: "h", selector: "h1", mode: "TEXT" }] })),
    ],
    edges: [],
  };

  const report = validateDesignerDraft(draft);
  assert.equal(report.valid, true, `Expected valid draft, got issues: ${JSON.stringify(report.issues)}`);

  const exported = JSON.parse(exportWorkflowDraftToJson(draft)) as { tasks: Array<{ taskType: string }> };
  assert.equal(exported.tasks.length, 9);
  assert.equal(exported.tasks[0].taskType, "IF_ELSE");
  assert.equal(exported.tasks[8].taskType, "HTML_EXTRACT");
});
