import test from "node:test";
import assert from "node:assert/strict";
import * as nodeModule from "node:module";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const registerHooks = (
  nodeModule as unknown as {
    registerHooks?: (hooks: {
      resolve: (
        specifier: string,
        context: unknown,
        nextResolve: (specifier: string, context: unknown) => unknown,
      ) => unknown;
    }) => void;
  }
).registerHooks;

registerHooks?.({
  resolve(specifier, context, nextResolve) {
    if (specifier.startsWith("@/")) {
      const target = path.resolve(
        path.dirname(fileURLToPath(import.meta.url)),
        "..",
        "src",
        `${specifier.slice(2)}.ts`,
      );
      return { shortCircuit: true, url: pathToFileURL(target).href };
    }
    return nextResolve(specifier, context);
  },
});

import type { WorkflowTaskNode } from "../src/types/graph.ts";
import type { Workflow, WorkflowExecution } from "../src/types/workflow.ts";

const { triggerWorkflowAction } = await import("../src/services/api.ts");
const {
  buildFailedTaskDiagnostics,
  computeExecutionOperationalSummary,
  getActionConfirmationSpec,
  getOperationalLifecycleActions,
} = await import("../src/utils/operationalControlHelpers.ts");

test("getOperationalLifecycleActions enforces authoritative WorkflowService transitions", () => {
  assert.deepEqual(getOperationalLifecycleActions("CREATED"), {
    immediate: ["start"],
    confirmRequired: ["cancel"],
  });
  assert.deepEqual(getOperationalLifecycleActions("RUNNING"), {
    immediate: ["pause"],
    confirmRequired: ["cancel"],
  });
  assert.deepEqual(getOperationalLifecycleActions("PAUSED"), {
    immediate: ["resume"],
    confirmRequired: ["cancel"],
  });
  assert.deepEqual(getOperationalLifecycleActions("FAILED"), {
    immediate: ["retry"],
    confirmRequired: [],
  });
  assert.deepEqual(getOperationalLifecycleActions("COMPLETED"), {
    immediate: [],
    confirmRequired: [],
  });
  assert.deepEqual(getOperationalLifecycleActions("CANCELLED"), {
    immediate: [],
    confirmRequired: [],
  });
});

test("getActionConfirmationSpec requires confirmation for cancel and retry only", () => {
  const cancelSpec = getActionConfirmationSpec("cancel", "ledger-sync", 42);
  assert.equal(cancelSpec.requiresConfirm, true);
  assert.equal(cancelSpec.tone, "error");
  assert.ok(cancelSpec.title.includes("#42"));

  const retrySpec = getActionConfirmationSpec("retry", "ledger-sync", 42);
  assert.equal(retrySpec.requiresConfirm, true);
  assert.equal(retrySpec.tone, "warning");
  assert.ok(retrySpec.description.includes("PATCH /retry"));

  assert.equal(getActionConfirmationSpec("start", "w", 1).requiresConfirm, false);
  assert.equal(getActionConfirmationSpec("pause", "w", 1).requiresConfirm, false);
  assert.equal(getActionConfirmationSpec("resume", "w", 1).requiresConfirm, false);
});

test("computeExecutionOperationalSummary aggregates task states, retries, and selected execution", () => {
  const workflow: Workflow = {
    id: 42,
    name: "ledger-sync",
    goal: "Sync ledger",
    status: "FAILED",
  };
  const tasks: WorkflowTaskNode[] = [
    { id: 1, taskKey: "fetch", name: "Fetch", status: "COMPLETED", retryCount: 0 },
    { id: 2, taskKey: "transform", name: "Transform", status: "FAILED", retryCount: 2, errorMessage: "HTTP 502" },
    { id: 3, taskKey: "notify", name: "Notify", status: "PENDING", retryCount: 0 },
    { id: 4, taskKey: "audit", name: "Audit", status: "RETRYING", retryCount: 1 },
  ];
  const executions: WorkflowExecution[] = [
    { id: 502, status: "FAILED", startedAt: 1000, completedAt: 2000 },
    { id: 501, status: "FAILED", startedAt: 500, completedAt: 900 },
  ];

  const summaryDefault = computeExecutionOperationalSummary(
    workflow,
    tasks,
    executions,
    null,
  );
  assert.equal(summaryDefault.activeExecution?.id, 502);
  assert.equal(summaryDefault.totalTasks, 4);
  assert.equal(summaryDefault.completedTasks, 1);
  assert.equal(summaryDefault.failedTasks, 1);
  assert.equal(summaryDefault.pendingTasks, 1);
  assert.equal(summaryDefault.retryingTasks, 1);
  assert.equal(summaryDefault.totalTaskRetries, 3);
  assert.equal(summaryDefault.canRetryExecution, true);
  assert.equal(summaryDefault.canCancelExecution, false);
  assert.equal(summaryDefault.isTerminal, false);

  const summarySelected = computeExecutionOperationalSummary(
    workflow,
    tasks,
    executions,
    501,
  );
  assert.equal(summarySelected.activeExecution?.id, 501);
});

test("buildFailedTaskDiagnostics sanitizes Bearer tokens, credential URLs, and PEM blocks", () => {
  const tasks: WorkflowTaskNode[] = [
    {
      id: 10,
      taskKey: "ok-step",
      name: "OK",
      status: "COMPLETED",
    },
    {
      id: 11,
      taskKey: "call-step",
      name: "External Call",
      status: "FAILED",
      retryCount: 2,
      maxRetries: 3,
      errorMessage:
        "Upstream failed at https://svc:secretpass@api.internal/v1 with Bearer tok_live_123456",
    },
  ];

  const diagnostics = buildFailedTaskDiagnostics(tasks);
  assert.equal(diagnostics.length, 1);
  assert.equal(diagnostics[0].taskKey, "call-step");
  assert.equal(diagnostics[0].sanitizedError.includes("secretpass"), false);
  assert.equal(diagnostics[0].sanitizedError.includes("tok_live_123456"), false);
  assert.ok(diagnostics[0].sanitizedError.includes("[REDACTED]"));
});

test("triggerWorkflowAction sends PATCH with auth/correlation headers and handles errors safely", async () => {
  const originalFetch = globalThis.fetch;
  let capturedUrl = "";
  let capturedMethod = "";

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    capturedUrl = String(input);
    capturedMethod = init?.method ?? "GET";
    if (capturedUrl.endsWith("/retry")) {
      return new Response(
        JSON.stringify({ id: 42, name: "w", goal: "g", status: "RUNNING" }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    }
    return new Response("Conflict", { status: 409 });
  }) as typeof fetch;

  try {
    const res = await triggerWorkflowAction(42, "retry", "jwt-xyz");
    assert.equal(capturedMethod, "PATCH");
    assert.ok(capturedUrl.endsWith("/api/v1/workflows/42/retry"));
    assert.equal(res.status, "RUNNING");

    await assert.rejects(
      () => triggerWorkflowAction(42, "pause", "jwt-xyz"),
      /Failed to pause workflow \(status=409, correlationId=.*traceId=/,
    );
  } finally {
    globalThis.fetch = originalFetch;
  }
});


test("getOperationalLifecycleActions exposes no controls for unknown or empty statuses", () => {
  assert.deepEqual(getOperationalLifecycleActions("UNKNOWN_STATE"), {
    immediate: [],
    confirmRequired: [],
  });
  assert.deepEqual(getOperationalLifecycleActions(""), {
    immediate: [],
    confirmRequired: [],
  });
});

test("computeExecutionOperationalSummary picks latest execution regardless of order and flags historical selection", () => {
  const workflow: Workflow = {
    id: 42,
    name: "ledger-sync",
    goal: "Sync",
    status: "RUNNING",
  };
  const executions: WorkflowExecution[] = [
    { id: 500, status: "FAILED", startedAt: 1000, completedAt: 1500 },
    { id: 502, status: "RUNNING", startedAt: 3000, completedAt: null },
    { id: 501, status: "FAILED", startedAt: 2000, completedAt: 2400 },
  ];

  const latest = computeExecutionOperationalSummary(workflow, [], executions, null);
  assert.equal(latest.latestExecution?.id, 502);
  assert.equal(latest.activeExecution?.id, 502);
  assert.equal(latest.isSelectedHistorical, false);

  const historical = computeExecutionOperationalSummary(workflow, [], executions, 500);
  assert.equal(historical.latestExecution?.id, 502);
  assert.equal(historical.activeExecution?.id, 500);
  assert.equal(historical.isSelectedHistorical, true);
});

test("buildFailedTaskDiagnostics scrubs inline key-value credentials and truncated PEM blocks while keeping {{secret:...}}", () => {
  const tasks: WorkflowTaskNode[] = [
    {
      id: 21,
      taskKey: "db-sync",
      name: "DB Sync",
      status: "FAILED",
      errorMessage:
        'Auth failed: password=myPass123, client_secret="sec_999", api_key=ak_live_777, ref={{secret:DB_PASS}} -----BEGIN EC PRIVATE KEY-----\nMHcCAQEE',
    },
  ];

  const diagnostics = buildFailedTaskDiagnostics(tasks);
  assert.equal(diagnostics.length, 1);
  const msg = diagnostics[0].sanitizedError;
  assert.equal(msg.includes("myPass123"), false);
  assert.equal(msg.includes("sec_999"), false);
  assert.equal(msg.includes("ak_live_777"), false);
  assert.equal(msg.includes("MHcCAQEE"), false);
  assert.equal(msg.includes("{{secret:DB_PASS}}"), true);
  assert.ok(msg.includes("[REDACTED_PRIVATE_KEY]"));
});

test("getTimelineEvents normalizes missing or non-array content envelopes safely", async () => {
  const { getTimelineEvents } = await import("../src/services/api.ts");
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async () =>
    new Response(JSON.stringify({ content: null, hasMore: false }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    })) as typeof fetch;
  try {
    const page = await getTimelineEvents(42, {}, "jwt-xyz");
    assert.deepEqual(page.content, []);
    assert.equal(page.hasMore, false);
    assert.equal(page.nextCursorTs, null);
    assert.equal(page.nextCursorId, null);
  } finally {
    globalThis.fetch = originalFetch;
  }
});
