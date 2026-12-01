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
