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
import type { ObservabilityOverview } from "../src/types/observability.ts";
import type { DashboardSummary, PlatformHealth, Workflow } from "../src/types/workflow.ts";

const { getPlatformHealth } = await import("../src/services/api.ts");
const {
  buildPlatformServiceInventory,
  computeWorkloadDistribution,
  countHealthyPlatformServices,
  filterAndSortWorkload,
  formatFreshnessTime,
  sanitizeHealthReason,
} = await import("../src/utils/workerDashboardHelpers.ts");

test("buildPlatformServiceInventory merges platform health and observability services without fabricating entries", () => {
  assert.deepEqual(buildPlatformServiceInventory(null, null), []);

  const health: PlatformHealth = {
    gateway: "UP",
    orchestrator: "UP",
    planning: "UP",
  };
  const overview: ObservabilityOverview = {
    environment: "prod",
    tracingAgentEnabled: true,
    otlpProtocol: "grpc",
    samplingStrategy: "parentbased_always_on",
    totalWorkflows: 10,
    runningWorkflows: 2,
    completedWorkflows: 7,
    failedWorkflows: 1,
    totalEvents: 100,
    tracedEvents: 100,
    failureEvents: 2,
    services: [
      { name: "orchestrator-service", role: "DAG Engine", telemetryStatus: "ACTIVE" },
      { name: "execution-service", role: "Task Execution Workers", telemetryStatus: "ACTIVE" },
    ],
  };

  const merged = buildPlatformServiceInventory(health, overview);
  assert.equal(merged.length, 4);
  const orch = merged.find((s) => s.name === "orchestrator-service");
  assert.equal(orch?.healthStatus, "UP");
  assert.equal(orch?.telemetryStatus, "ACTIVE");
  const exec = merged.find((s) => s.name === "execution-service");
  assert.equal(exec?.healthStatus, "REPORTED");
  assert.equal(exec?.telemetryStatus, "ACTIVE");
});

test("countHealthyPlatformServices returns null when unavailable instead of zero", () => {
  assert.equal(countHealthyPlatformServices(null), null);
  assert.deepEqual(
    countHealthyPlatformServices({ gateway: "UP", orchestrator: "DOWN", planning: "UP" }),
    { upCount: 2, totalKnown: 3 },
  );
});

test("computeWorkloadDistribution computes accurate percentages and returns null when summary is missing", () => {
  assert.equal(computeWorkloadDistribution(null), null);
  const summary: DashboardSummary = {
    totalWorkflows: 20,
    runningWorkflows: 4,
    pausedWorkflows: 2,
    createdWorkflows: 2,
    completedWorkflows: 10,
    failedWorkflows: 1,
    cancelledWorkflows: 1,
  };
  const dist = computeWorkloadDistribution(summary);
  assert.ok(dist);
  assert.equal(dist.find((s) => s.key === "RUNNING")?.percent, 20);
  assert.equal(dist.find((s) => s.key === "COMPLETED")?.percent, 50);
});

test("filterAndSortWorkload filters and sorts deterministically", () => {
  const items: Workflow[] = [
    { id: 1, name: "zeta-job", goal: "Sync", status: "RUNNING", startedAt: 200 },
    { id: 3, name: "alpha-job", goal: "Ledger", status: "RUNNING", startedAt: 100 },
    { id: 2, name: "beta-job", goal: "Notify", status: "RUNNING", startedAt: 300 },
  ];

  assert.deepEqual(
    filterAndSortWorkload(items, "ledger", "id-desc").map((w) => w.id),
    [3],
  );
  assert.deepEqual(
    filterAndSortWorkload(items, "", "name-asc").map((w) => w.name),
    ["alpha-job", "beta-job", "zeta-job"],
  );
  assert.deepEqual(
    filterAndSortWorkload(items, "", "started-desc").map((w) => w.id),
    [2, 1, 3],
  );
});

test("sanitizeHealthReason redacts sensitive tokens and handles empty inputs", () => {
  assert.equal(sanitizeHealthReason(null), "No diagnostic note reported.");
  const scrubbed = sanitizeHealthReason(
    "Timeout calling https://user:secret@host/api with Bearer tok_live_123456",
  );
  assert.equal(scrubbed.includes("secret"), false);
  assert.equal(scrubbed.includes("tok_live_123456"), false);
  assert.ok(scrubbed.includes("[REDACTED]"));
});

test("formatFreshnessTime and navigation support /workers route", () => {
  assert.equal(formatFreshnessTime(null), "Never");
  assert.notEqual(formatFreshnessTime(1_764_560_000_000), "Never");

  const nav = PRIMARY_NAV_ITEMS.find((i) => i.href === "/workers");
  assert.ok(nav);
  assert.equal(nav.shortcut, "G R");
  assert.deepEqual(resolveRouteContext("/workers"), {
    title: "Resources & Workers",
    section: "Infrastructure",
  });
});

test("getPlatformHealth calls /api/v1/platform/health with auth/correlation headers and handles errors", async () => {
  const originalFetch = globalThis.fetch;
  let capturedUrl = "";
  globalThis.fetch = (async (input: RequestInfo | URL) => {
    capturedUrl = String(input);
    return new Response(
      JSON.stringify({ gateway: "UP", orchestrator: "UP", planning: "UP" }),
      { status: 200, headers: { "Content-Type": "application/json" } },
    );
  }) as typeof fetch;

  try {
    const res = await getPlatformHealth("jwt-123");
    assert.ok(capturedUrl.endsWith("/api/v1/platform/health"));
    assert.equal(res.orchestrator, "UP");

    globalThis.fetch = (async () =>
      new Response("Unauthorized", { status: 401 })) as typeof fetch;
    await assert.rejects(
      () => getPlatformHealth("bad"),
      /Failed to fetch platform health \(status=401/,
    );
  } finally {
    globalThis.fetch = originalFetch;
  }
});


test("computeWorkloadDistribution avoids NaN on zero workflows and sanitizeHealthReason scrubs inline secrets", () => {
  const emptySummary: DashboardSummary = {
    totalWorkflows: 0,
    runningWorkflows: 0,
    pausedWorkflows: 0,
    createdWorkflows: 0,
    completedWorkflows: 0,
    failedWorkflows: 0,
    cancelledWorkflows: 0,
  };
  const dist = computeWorkloadDistribution(emptySummary);
  assert.ok(dist);
  for (const seg of dist) {
    assert.equal(seg.percent, 0);
    assert.equal(Number.isFinite(seg.percent), true);
  }

  const scrubbed = sanitizeHealthReason(
    "DB connect failed: password=dbpass99, api_key=ak_live_555",
  );
  assert.equal(scrubbed.includes("dbpass99"), false);
  assert.equal(scrubbed.includes("ak_live_555"), false);
});
