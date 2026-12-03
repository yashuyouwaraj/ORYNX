import assert from "node:assert/strict";
import test from "node:test";

import { versionDefinitionToTasks } from "../src/lib/designer/serialization.ts";
import {
  BACKEND_TASK_STATUSES,
  buildOrchestrationGraph,
  computeDependencyLineage,
  describeExecutionContext,
  filterHandoffsForExecution,
  filterOrchestrationNodes,
  normalizeTaskStatus,
  recommendGraphDensity,
  resolveEdgeVisualStyle,
  resolveTaskVisualStyle,
} from "../src/lib/orchestration/graph.ts";
import type { AgentMessage } from "../src/types/agent.ts";
import type { WorkflowTaskNode } from "../src/types/graph.ts";
import type { WorkflowExecution } from "../src/types/workflow.ts";

function makeTask(
  id: number,
  taskKey: string,
  overrides: Partial<WorkflowTaskNode> = {},
): WorkflowTaskNode {
  return {
    id,
    taskKey,
    name: `Task ${taskKey}`,
    taskType: "NOOP",
    status: "PENDING",
    executionOrder: id,
    dependsOn: [],
    ...overrides,
  };
}

test("buildOrchestrationGraph transforms explicit DAG dependencies, deduplicates, ignores invalid refs, and guards cycles", () => {
  const tasks: WorkflowTaskNode[] = [
    makeTask(1, "ingest", { status: "COMPLETED", agentKey: "ingestor-1" }),
    makeTask(2, "enrich_a", {
      status: "COMPLETED",
      dependsOn: ["ingest", "ingest", "missing-key", "enrich_a"],
      agentKey: "researcher-1",
    }),
    makeTask(3, "enrich_b", {
      status: "RUNNING",
      dependsOn: ["ingest"],
      whenJson: '{"field":"ok"}',
    }),
    makeTask(4, "publish", {
      status: "PENDING",
      dependsOn: ["enrich_a", "enrich_b"],
      joinPolicy: "ANY_SUCCESS",
    }),
  ];

  const handoffs: AgentMessage[] = [
    {
      id: 11,
      workflowId: 7,
      executionId: 99,
      generation: 1,
      fromAgentKey: "ingestor-1",
      toAgentKey: "researcher-1",
      sourceTaskKey: "ingest",
      targetTaskKey: "enrich_a",
      messageType: "HANDOFF",
      idempotencyKey: "exec:99:gen:1:from:ingest:to:enrich_a",
      createdAt: 1_700_000_000_000,
    },
  ];

  const model = buildOrchestrationGraph(tasks, {
    direction: "LR",
    handoffMessages: handoffs,
  });

  assert.equal(model.nodes.length, 4);
  assert.equal(model.edges.length, 4);
  assert.equal(model.summary.isExplicitDag, true);
  assert.equal(model.summary.maxDepth, 2);
  assert.equal(model.summary.maxWidth, 2);
  assert.equal(model.summary.completedCount, 2);
  assert.equal(model.summary.activeCount, 1);
  assert.equal(model.summary.progressPercent, 50);

  const byKey = new Map(model.nodes.map((n) => [n.taskKey, n]));
  assert.equal(byKey.get("ingest")?.depth, 0);
  assert.equal(byKey.get("enrich_a")?.depth, 1);
  assert.equal(byKey.get("enrich_b")?.depth, 1);
  assert.equal(byKey.get("publish")?.depth, 2);
  assert.equal(byKey.get("enrich_b")?.hasCondition, true);
  assert.equal(byKey.get("publish")?.upstreamCount, 2);

  // Handoff annotation attached only to matching edge
  const handoffEdge = model.edges.find((e) => e.id === "ingest->enrich_a");
  assert.equal(handoffEdge?.handoffCount, 1);
  assert.equal(handoffEdge?.handoffLabel, "handoff");

  // Cycle guard: cyclic dependsOn should terminate cleanly without throwing
  const cyclic = buildOrchestrationGraph([
    makeTask(1, "a", { dependsOn: ["b"] }),
    makeTask(2, "b", { dependsOn: ["a"] }),
  ]);
  assert.equal(cyclic.nodes.length, 2);
  assert.equal(cyclic.edges.length, 2);
});

test("buildOrchestrationGraph falls back to executionOrder linear chain only when dependsOn is absent", () => {
  const linear = buildOrchestrationGraph([
    makeTask(10, "step_2", { executionOrder: 2, status: "RUNNING", dependsOn: undefined }),
    makeTask(11, "step_1", { executionOrder: 1, status: "COMPLETED", dependsOn: undefined }),
    makeTask(12, "step_3", { executionOrder: 3, status: "PENDING", dependsOn: undefined }),
  ]);

  assert.equal(linear.summary.isExplicitDag, false);
  assert.deepEqual(
    linear.edges.map((e) => e.id),
    ["step_1->step_2", "step_2->step_3"],
  );
  const byKey = new Map(linear.nodes.map((n) => [n.taskKey, n]));
  assert.equal(byKey.get("step_1")?.depth, 0);
  assert.equal(byKey.get("step_2")?.depth, 1);
  assert.equal(byKey.get("step_3")?.depth, 2);
});

test("buildOrchestrationGraph treats dependsOn: [] as independent parallel root tasks with zero edges", () => {
  const parallel = buildOrchestrationGraph([
    makeTask(1, "root_a", { executionOrder: 1, dependsOn: [], status: "COMPLETED" }),
    makeTask(2, "root_b", { executionOrder: 2, dependsOn: [], status: "RUNNING" }),
    makeTask(3, "root_c", { executionOrder: 3, dependsOn: [], status: "PENDING" }),
  ]);

  assert.equal(parallel.summary.isExplicitDag, true);
  assert.equal(parallel.edges.length, 0);
  assert.equal(parallel.summary.maxDepth, 0);
  assert.equal(parallel.summary.maxWidth, 3);
  for (const node of parallel.nodes) {
    assert.equal(node.depth, 0);
  }
});

test("Dense workflow handling uses compact density recommendation, barycenter ordering, and LR/TB orientation", () => {
  assert.equal(recommendGraphDensity(4), "standard");
  assert.equal(recommendGraphDensity(12), "compact");

  const denseTasks: WorkflowTaskNode[] = Array.from({ length: 14 }, (_, i) => {
    const key = `t${i + 1}`;
    const dependsOn =
      i === 0 ? [] : i < 7 ? ["t1"] : [`t${(i % 6) + 2}`];
    return makeTask(i + 1, key, {
      dependsOn,
      status: i < 5 ? "COMPLETED" : i === 5 ? "RUNNING" : "PENDING",
    });
  });

  const lrModel = buildOrchestrationGraph(denseTasks, { direction: "LR" });
  const tbModel = buildOrchestrationGraph(denseTasks, { direction: "TB" });

  assert.equal(lrModel.summary.isDense, true);
  assert.equal(lrModel.nodes.length, 14);
  // In LR, deeper layers have strictly larger x; in TB, deeper layers have strictly larger y
  const lrRoot = lrModel.nodes.find((n) => n.taskKey === "t1")!;
  const lrChild = lrModel.nodes.find((n) => n.taskKey === "t2")!;
  assert.ok(lrChild.x > lrRoot.x);

  const tbRoot = tbModel.nodes.find((n) => n.taskKey === "t1")!;
  const tbChild = tbModel.nodes.find((n) => n.taskKey === "t2")!;
  assert.ok(tbChild.y > tbRoot.y);
});

test("Status mapping covers all backend TaskStatus values and drives edge/node visual styles", () => {
  const tasks = BACKEND_TASK_STATUSES.map((status, idx) =>
    makeTask(idx + 1, `task_${status.toLowerCase()}`, { status }),
  );
  const model = buildOrchestrationGraph(tasks);

  for (const status of BACKEND_TASK_STATUSES) {
    assert.equal(normalizeTaskStatus(status), status);
    assert.equal(model.summary.counts[status], 1);
    const visual = resolveTaskVisualStyle(status);
    assert.ok(visual.minimapColor.startsWith("#"));
  }
  assert.equal(normalizeTaskStatus("unknown_status"), "PENDING");
  assert.equal(normalizeTaskStatus("HISTORICAL"), "HISTORICAL");

  // Active transition animates; skipped dashes; failed turns error red
  assert.equal(
    resolveEdgeVisualStyle("COMPLETED", "RUNNING").animated,
    true,
  );
  assert.equal(
    resolveEdgeVisualStyle("COMPLETED", "SKIPPED").dashed,
    true,
  );
  assert.equal(
    resolveEdgeVisualStyle("FAILED", "PENDING").stroke,
    "#D96C6C",
  );
});

test("Dependency lineage, search/status filtering, execution context, and historical agentKey preservation work accurately", () => {
  const tasks: WorkflowTaskNode[] = [
    makeTask(1, "a", { status: "COMPLETED", agentKey: "planner-1" }),
    makeTask(2, "b", { status: "COMPLETED", dependsOn: ["a"], agentKey: "worker-1" }),
    makeTask(3, "c", { status: "FAILED", dependsOn: ["b"] }),
    makeTask(4, "d", { status: "SKIPPED", dependsOn: ["c"] }),
    makeTask(5, "independent", { status: "PENDING" }),
  ];

  const model = buildOrchestrationGraph(tasks);
  const lineage = computeDependencyLineage(model.edges, "b");
  assert.deepEqual([...lineage.upstreamKeys], ["a"]);
  assert.deepEqual([...lineage.downstreamKeys].sort(), ["c", "d"]);
  assert.equal(lineage.lineageEdgeIds.has("a->b"), true);
  assert.equal(lineage.lineageEdgeIds.has("b->c"), true);
  assert.equal(lineage.lineageEdgeIds.has("c->d"), true);

  // Filter by agentKey and by status
  const byAgent = filterOrchestrationNodes(model.nodes, { query: "planner-1" });
  assert.deepEqual([...byAgent], ["a"]);

  const byStatus = filterOrchestrationNodes(model.nodes, {
    statusFilter: "FAILED",
  });
  assert.deepEqual([...byStatus], ["c"]);

  // Execution context descriptions
  const exec: WorkflowExecution = {
    id: 55,
    status: "RUNNING",
    versionNumber: 3,
    executionGeneration: 2,
  };
  const selectedCtx = describeExecutionContext({
    workflowStatus: "COMPLETED",
    selectedExecution: exec,
    latestExecution: { id: 56, status: "COMPLETED", versionNumber: 3 },
  });
  assert.equal(selectedCtx.kind, "selected_execution");
  assert.equal(selectedCtx.label, "Execution #55");
  assert.equal(selectedCtx.status, "RUNNING");

  const latestCtx = describeExecutionContext({
    workflowStatus: "COMPLETED",
    selectedExecution: null,
    latestExecution: { id: 56, status: "COMPLETED", versionNumber: 3 },
  });
  assert.equal(latestCtx.kind, "latest_execution");
  assert.equal(latestCtx.label, "Latest Execution #56");

  const historicalCtx = describeExecutionContext({
    workflowStatus: "COMPLETED",
    selectedExecution: null,
    inspectedVersionNumber: 1,
    currentVersionNumber: 3,
  });
  assert.equal(historicalCtx.kind, "historical_version");
  assert.equal(historicalCtx.label, "Pinned Definition v1");

  // Historical version conversion preserves agentKey
  const converted = versionDefinitionToTasks({
    name: "Hist",
    goal: "Check agentKey",
    tasks: [
      {
        taskKey: "k1",
        name: "Step 1",
        taskType: "NOOP",
        agentKey: "agent-alpha",
      },
    ],
  });
  assert.equal(converted[0].agentKey, "agent-alpha");
  assert.equal(converted[0].status, "HISTORICAL");
});

test("filterHandoffsForExecution scopes edge handoff labels to active execution and suppresses them for historical definitions", () => {
  const tasks: WorkflowTaskNode[] = [
    makeTask(1, "ingest", { status: "COMPLETED", agentKey: "ingestor-1" }),
    makeTask(2, "review", {
      status: "COMPLETED",
      dependsOn: ["ingest"],
      agentKey: "reviewer-1",
    }),
  ];
  const messages: AgentMessage[] = [
    {
      id: 1,
      workflowId: 7,
      executionId: 55,
      generation: 1,
      fromAgentKey: "ingestor-1",
      toAgentKey: "reviewer-1",
      sourceTaskKey: "ingest",
      targetTaskKey: "review",
      messageType: "HANDOFF",
      idempotencyKey: "exec:55:gen:1:from:ingest:to:review",
      createdAt: 1_700_000_000_000,
    },
    {
      id: 2,
      workflowId: 7,
      executionId: 56,
      generation: 1,
      fromAgentKey: "ingestor-1",
      toAgentKey: "reviewer-1",
      sourceTaskKey: "ingest",
      targetTaskKey: "review",
      messageType: "HANDOFF",
      idempotencyKey: "exec:56:gen:1:from:ingest:to:review",
      createdAt: 1_700_000_001_000,
    },
  ];

  // Execution #55 receives only its own handoff
  const exec55Scoped = filterHandoffsForExecution(messages, 55);
  assert.equal(exec55Scoped.length, 1);
  assert.equal(exec55Scoped[0].executionId, 55);
  const exec55Graph = buildOrchestrationGraph(tasks, {
    handoffMessages: exec55Scoped,
  });
  assert.equal(exec55Graph.edges[0].handoffCount, 1);
  assert.equal(exec55Graph.edges[0].handoffLabel, "handoff");

  // Historical version context has executionId === null -> no handoff labels leak
  const historicalCtx = describeExecutionContext({
    workflowStatus: "COMPLETED",
    selectedExecution: null,
    latestExecution: { id: 56, status: "COMPLETED", versionNumber: 2 },
    inspectedVersionNumber: 1,
    currentVersionNumber: 2,
  });
  assert.equal(historicalCtx.executionId, null);
  const historicalScoped = filterHandoffsForExecution(
    messages,
    historicalCtx.executionId,
  );
  assert.equal(historicalScoped.length, 0);
  const historicalGraph = buildOrchestrationGraph(tasks, {
    handoffMessages: historicalScoped,
  });
  assert.equal(historicalGraph.edges[0].handoffCount, 0);
  assert.equal(historicalGraph.edges[0].handoffLabel, null);
});
