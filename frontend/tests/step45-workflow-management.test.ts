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

import {
  PRIMARY_NAV_ITEMS,
  resolveRouteContext,
} from "../src/components/shell/navigation.ts";
import type { WorkflowTaskNode } from "../src/types/graph.ts";
import type { Workflow } from "../src/types/workflow.ts";

const { getDashboardSummary, getWorkflowsByStatusPage } = await import(
  "../src/services/api.ts"
);
const {
  buildDuplicateWorkflowPayload,
  filterAndSortWorkflows,
  formatEpochTimestamp,
  getAvailableLifecycleActions,
  validateWorkflowCreateInput,
} = await import("../src/utils/workflowManagementHelpers.ts");

const SAMPLE_WORKFLOWS: Workflow[] = [
  {
    id: 10,
    name: "alpha-ingest",
    goal: "Ingest daily telemetry",
    status: "COMPLETED",
    startedAt: 1_700_000_100_000,
    completedAt: 1_700_000_105_000,
  },
  {
    id: 25,
    name: "zeta-reconcile",
    goal: "Reconcile payment ledger",
    status: "FAILED",
    startedAt: 1_700_000_200_000,
    completedAt: 1_700_000_210_000,
  },
  {
    id: 18,
    name: "beta-notify",
    goal: "Send webhook notifications",
    status: "RUNNING",
    startedAt: 1_700_000_300_000,
    completedAt: null,
  },
  {
    id: 30,
    name: "draft-pipeline",
    goal: "Pending first run",
    status: "CREATED",
    startedAt: null,
    completedAt: null,
  },
];

test("filterAndSortWorkflows filters by name, goal, id, and status and sorts deterministically", () => {
  const byName = filterAndSortWorkflows(SAMPLE_WORKFLOWS, "ledger", "ALL", "id-desc");
  assert.deepEqual(byName.map((w) => w.id), [25]);

  const byId = filterAndSortWorkflows(SAMPLE_WORKFLOWS, "#18", "ALL", "id-desc");
  assert.deepEqual(byId.map((w) => w.id), [18]);

  const byStatus = filterAndSortWorkflows(SAMPLE_WORKFLOWS, "", "FAILED", "id-desc");
  assert.deepEqual(byStatus.map((w) => w.id), [25]);

  const sortedNameAsc = filterAndSortWorkflows(SAMPLE_WORKFLOWS, "", "ALL", "name-asc");
  assert.deepEqual(
    sortedNameAsc.map((w) => w.name),
    ["alpha-ingest", "beta-notify", "draft-pipeline", "zeta-reconcile"],
  );

  const sortedStarted = filterAndSortWorkflows(SAMPLE_WORKFLOWS, "", "ALL", "started-desc");
  assert.deepEqual(sortedStarted.map((w) => w.id), [18, 25, 10, 30]);
});

test("getAvailableLifecycleActions enforces WorkflowService state machine", () => {
  assert.deepEqual(getAvailableLifecycleActions("CREATED"), {
    immediate: ["start"],
    confirmRequired: ["cancel"],
  });
  assert.deepEqual(getAvailableLifecycleActions("RUNNING"), {
    immediate: ["pause"],
    confirmRequired: ["cancel"],
  });
  assert.deepEqual(getAvailableLifecycleActions("PAUSED"), {
    immediate: ["resume"],
    confirmRequired: ["cancel"],
  });
  assert.deepEqual(getAvailableLifecycleActions("FAILED"), {
    immediate: ["retry"],
    confirmRequired: [],
  });
  assert.deepEqual(getAvailableLifecycleActions("COMPLETED"), {
    immediate: [],
    confirmRequired: [],
  });
  assert.deepEqual(getAvailableLifecycleActions("CANCELLED"), {
    immediate: [],
    confirmRequired: [],
  });
});

test("validateWorkflowCreateInput rejects blank or oversized inputs", () => {
  assert.equal(validateWorkflowCreateInput("", "goal").valid, false);
  assert.equal(validateWorkflowCreateInput("name", "   ").valid, false);
  assert.equal(validateWorkflowCreateInput("a".repeat(161), "goal").valid, false);
  assert.equal(validateWorkflowCreateInput("valid-wf", "run checks").valid, true);
});

test("buildDuplicateWorkflowPayload preserves DAG and {{secret:...}} refs while redacting raw secrets and runtime state", () => {
  const source: Workflow = {
    id: 42,
    name: "prod-sync",
    goal: "Sync records",
    status: "FAILED",
    startedAt: 1_700_000_000_000,
    completedAt: 1_700_000_010_000,
  };

  const tasks: WorkflowTaskNode[] = [
    {
      id: 2,
      taskKey: "transform-step",
      name: "Transform",
      taskType: "TRANSFORM",
      status: "FAILED",
      executionOrder: 2,
      dependsOn: ["fetch-step"],
      joinPolicy: "ANY_SUCCESS",
      timeoutMs: 15000,
      maxRetries: 1,
      outputJson: '{"secretOutput":"do-not-copy"}',
      errorMessage: "boom",
      startedAt: 1_700_000_005_000,
      completedAt: 1_700_000_010_000,
      retryCount: 2,
    },
    {
      id: 1,
      taskKey: "fetch-step",
      name: "Fetch API",
      taskType: "HTTP_CALL",
      status: "COMPLETED",
      executionOrder: 1,
      dependsOn: [],
      joinPolicy: "ALL_SUCCESS",
      timeoutMs: 30000,
      maxRetries: 2,
      configJson: JSON.stringify({
        method: "GET",
        url: "https://api.example.com/items",
        apiKeyRef: "{{secret:API_KEY}}",
        headers: {
          Authorization: "Bearer raw-jwt-token-should-redact",
          "X-Raw-Token": "raw-secret-value-123",
        },
      }),
    },
  ];

  const payload = buildDuplicateWorkflowPayload(source, tasks);
  assert.equal(payload.name, "prod-sync (Copy)");
  assert.equal(payload.goal, "Sync records");
  assert.equal(payload.tasks?.length, 2);
  assert.equal(payload.tasks?.[0].taskKey, "fetch-step");
  assert.equal(payload.tasks?.[1].taskKey, "transform-step");
  assert.deepEqual(payload.tasks?.[1].dependsOn, ["fetch-step"]);
  assert.equal(payload.tasks?.[1].joinPolicy, "ANY_SUCCESS");

  const fetchConfig = payload.tasks?.[0].config as {
    apiKeyRef?: string;
    headers?: Record<string, string>;
  };
  assert.equal(fetchConfig?.apiKeyRef, "{{secret:API_KEY}}");
  assert.equal(fetchConfig?.headers?.Authorization, "[REDACTED]");
  assert.equal(fetchConfig?.headers?.["X-Raw-Token"], "[REDACTED]");
});

test("formatEpochTimestamp handles empty and valid timestamps", () => {
  assert.equal(formatEpochTimestamp(null), "Not started");
  assert.equal(formatEpochTimestamp(undefined), "Not started");
  assert.equal(formatEpochTimestamp(0), "Not started");
  assert.notEqual(formatEpochTimestamp(1_700_000_000_000), "Not started");
});

test("navigation exposes /workflows route and resolves Management context", () => {
  const workflowsNav = PRIMARY_NAV_ITEMS.find((item) => item.href === "/workflows");
  assert.ok(workflowsNav);
  assert.equal(workflowsNav.shortcut, "G F");
  assert.deepEqual(resolveRouteContext("/workflows"), {
    title: "Workflows",
    section: "Management",
  });
});

test("getWorkflowsByStatusPage and getDashboardSummary propagate auth and correlation headers", async () => {
  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; headers: HeadersInit | undefined }> = [];

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    calls.push({ url, headers: init?.headers });
    if (url.includes("/dashboard/summary")) {
      return new Response(
        JSON.stringify({
          totalWorkflows: 4,
          runningWorkflows: 1,
          pausedWorkflows: 0,
          completedWorkflows: 2,
          failedWorkflows: 1,
          createdWorkflows: 0,
          cancelledWorkflows: 0,
        }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    }
    return new Response(
      JSON.stringify({
        content: [SAMPLE_WORKFLOWS[1]],
        number: 0,
        size: 20,
        totalElements: 1,
        totalPages: 1,
      }),
      { status: 200, headers: { "Content-Type": "application/json" } },
    );
  }) as typeof fetch;

  try {
    const page = await getWorkflowsByStatusPage("FAILED", "jwt-abc", 0, 20);
    assert.equal(page.content.length, 1);
    assert.equal(page.content[0].id, 25);

    const summary = await getDashboardSummary("jwt-abc");
    assert.equal(summary.totalWorkflows, 4);
    assert.equal(summary.failedWorkflows, 1);

    assert.equal(calls.length, 2);
    assert.ok(calls[0].url.includes("/api/v1/workflows/status/FAILED?page=0&size=20"));
    assert.ok(calls[1].url.includes("/api/v1/workflows/dashboard/summary"));
    const headers0 = calls[0].headers as Record<string, string>;
    assert.equal(headers0["Authorization"], "Bearer jwt-abc");
    assert.ok(headers0["traceparent"]);
    assert.ok(headers0["X-Correlation-ID"]);
  } finally {
    globalThis.fetch = originalFetch;
  }
});


test("buildDuplicateWorkflowPayload redacts nested credentials, PEM keys, Bearer tokens, and credential URLs while keeping {{secret:...}} refs", () => {
  const source: Workflow = {
    id: 77,
    name: "sec-workflow",
    goal: "Security test",
    status: "COMPLETED",
  };

  const tasks: WorkflowTaskNode[] = [
    {
      id: 1,
      taskKey: "call-1",
      name: "Call",
      taskType: "HTTP_CALL",
      dependsOn: [],
      configJson: JSON.stringify({
        url: "https://svcuser:topsecret@api.internal/v1",
        authRef: "{{secret:DB_PASS}}",
        nested: [
          {
            password: "p1",
            passwd: "p2",
            Client_Secret: "cs1",
            access_token: "at1",
            refresh_token: "rt1",
            api_key: "ak1",
            apikey: "ak2",
            credential: "cred1",
            private_key: "-----BEGIN RSA PRIVATE KEY-----\nMIIE...\n-----END RSA PRIVATE KEY-----",
            note: "Bearer supersecrettoken12345",
          },
        ],
      }),
    },
  ];

  const payload = buildDuplicateWorkflowPayload(source, tasks);
  const serialized = JSON.stringify(payload);
  assert.equal(serialized.includes("topsecret"), false);
  assert.equal(serialized.includes("p1"), false);
  assert.equal(serialized.includes("p2"), false);
  assert.equal(serialized.includes("cs1"), false);
  assert.equal(serialized.includes("at1"), false);
  assert.equal(serialized.includes("rt1"), false);
  assert.equal(serialized.includes("ak1"), false);
  assert.equal(serialized.includes("ak2"), false);
  assert.equal(serialized.includes("cred1"), false);
  assert.equal(serialized.includes("MIIE..."), false);
  assert.equal(serialized.includes("supersecrettoken12345"), false);
  assert.equal(serialized.includes("{{secret:DB_PASS}}"), true);
});

test("buildDuplicateWorkflowPayload fails closed on malformed task JSON", () => {
  const source: Workflow = {
    id: 88,
    name: "corrupt-wf",
    goal: "Corrupt config",
    status: "FAILED",
  };
  const tasks: WorkflowTaskNode[] = [
    {
      id: 1,
      taskKey: "bad-task",
      name: "Bad Task",
      taskType: "HTTP_CALL",
      configJson: "{not-valid-json",
    },
  ];
  assert.throws(() => buildDuplicateWorkflowPayload(source, tasks), /malformed/);
});

test("getWorkflowsByStatusPage emits safe correlation errors on HTTP failure", async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async () =>
    new Response("Forbidden", { status: 403 })) as typeof fetch;
  try {
    await assert.rejects(
      () => getWorkflowsByStatusPage("RUNNING", "secret-jwt"),
      /Failed to fetch workflows by status \(status=403, correlationId=.*traceId=/,
    );
  } finally {
    globalThis.fetch = originalFetch;
  }
});
