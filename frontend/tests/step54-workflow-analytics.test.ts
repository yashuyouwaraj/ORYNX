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
import {
  buildExecutionTrendBuckets,
  computeSafeRate,
  deriveOperationalInsights,
  filterWorkflowsForAnalytics,
  formatDurationSafe,
  formatRatePercent,
  mergePerformanceAndHealth,
} from "../src/utils/analyticsHelpers.ts";
import type { Workflow } from "../src/types/workflow.ts";

test("computeSafeRate, formatRatePercent, and formatDurationSafe handle zero, invalid, and negative inputs", () => {
  assert.equal(computeSafeRate(0, 0), null);
  assert.equal(computeSafeRate(5, 0), null);
  assert.equal(computeSafeRate(-1, 10), null);
  assert.equal(computeSafeRate(Number.NaN, 10), null);
  assert.equal(computeSafeRate(3, 4), 75);
  assert.equal(formatRatePercent(null), "—");
  assert.equal(formatRatePercent(75), "75.0%");

  assert.equal(formatDurationSafe(null), "—");
  assert.equal(formatDurationSafe(undefined), "—");
  assert.equal(formatDurationSafe(-5), "—");
  assert.equal(formatDurationSafe(Number.NaN), "—");
  assert.equal(formatDurationSafe(450), "450 ms");
  assert.equal(formatDurationSafe(2500), "2.50 s");
  assert.equal(formatDurationSafe(125000), "2m 5s");
});

test("filterWorkflowsForAnalytics and buildExecutionTrendBuckets handle date ranges, status, and missing timestamps", () => {
  const now = Date.UTC(2026, 11, 1, 12, 0, 0);
  const workflows: Workflow[] = [
    {
      id: 1,
      name: "Recent OK",
      goal: "g",
      status: "COMPLETED",
      startedAt: now - 2 * 60 * 60 * 1000,
      completedAt: now - 1 * 60 * 60 * 1000,
    },
    {
      id: 2,
      name: "Week Fail",
      goal: "g",
      status: "FAILED",
      startedAt: now - 3 * 24 * 60 * 60 * 1000,
      completedAt: now - 3 * 24 * 60 * 60 * 1000 + 5000,
    },
    {
      id: 3,
      name: "Unstarted Created",
      goal: "g",
      status: "CREATED",
      startedAt: null,
      completedAt: null,
    },
  ];

  const last24h = filterWorkflowsForAnalytics(
    workflows,
    "24h",
    "ALL",
    "ALL",
    now,
  );
  assert.equal(last24h.length, 1);
  assert.equal(last24h[0]?.id, 1);

  const failed7d = filterWorkflowsForAnalytics(
    workflows,
    "7d",
    "FAILED",
    "ALL",
    now,
  );
  assert.equal(failed7d.length, 1);
  assert.equal(failed7d[0]?.id, 2);

  const all = filterWorkflowsForAnalytics(workflows, "ALL", "ALL", "ALL", now);
  assert.equal(all.length, 3);

  const trend = buildExecutionTrendBuckets(all, "7d", now);
  assert.equal(trend.untrackedTimestampCount, 1);
  const sum = trend.buckets.reduce((acc, b) => acc + b.total, 0);
  assert.equal(sum, 2);
  assert.equal(
    trend.buckets.reduce((acc, b) => acc + b.completed, 0),
    1,
  );
  assert.equal(
    trend.buckets.reduce((acc, b) => acc + b.failed, 0),
    1,
  );

  const emptyTrend = buildExecutionTrendBuckets([], "30d", now);
  assert.equal(emptyTrend.buckets.length, 0);
  assert.equal(emptyTrend.untrackedTimestampCount, 0);
});

test("mergePerformanceAndHealth and deriveOperationalInsights produce deterministic, grounded outputs", () => {
  const merged = mergePerformanceAndHealth(
    [
      { workflowName: "fast-wf", durationMs: 120 },
      { workflowName: "slow-wf", durationMs: 9000 },
      { workflowName: "bad-wf", durationMs: -10 },
    ],
    [
      {
        workflowName: "slow-wf",
        durationMs: 9000,
        health: "CRITICAL",
        reason: "Execution significantly exceeded average duration.",
      },
    ],
  );
  assert.equal(merged.length, 2);
  assert.equal(merged[1]?.health, "CRITICAL");

  const emptyInsights = deriveOperationalInsights(null, null, null, [], []);
  assert.equal(emptyInsights[0]?.id, "no-workflows");

  const populatedInsights = deriveOperationalInsights(
    {
      totalWorkflows: 4,
      completedWorkflows: 2,
      runningWorkflows: 0,
      totalTasks: 12,
      averageExecutionTime: 500,
      workflowSuccessRate: 50,
      workflowFailureRate: 50,
      executedTaskCount: 8,
      eventCount: 20,
    },
    {
      totalWorkflows: 4,
      completedWorkflows: 2,
      failedWorkflows: 2,
      runningWorkflows: 0,
      pausedWorkflows: 1,
      createdWorkflows: 0,
      cancelledWorkflows: 0,
    },
    {
      fastestWorkflow: "fast-wf",
      fastestDuration: 120,
      slowestWorkflow: "slow-wf",
      slowestDuration: 9000,
      averageDuration: 4560,
      completedWorkflowCount: 2,
    },
    [
      {
        workflowName: "slow-wf",
        durationMs: 9000,
        health: "CRITICAL",
        reason: "Execution significantly exceeded average duration.",
      },
    ],
    [
      {
        id: 10,
        name: "broken-wf",
        goal: "g",
        status: "FAILED",
      },
    ],
  );
  assert.ok(populatedInsights.some((i) => i.id === "low-sample-size"));
  assert.equal(
    populatedInsights.some((i) => i.id === "elevated-failure-rate"),
    false,
    "Should not flag elevated-failure-rate when total < 5",
  );
  assert.ok(populatedInsights.some((i) => i.id === "duration-outliers"));
  assert.ok(populatedInsights.some((i) => i.id === "paused-workflows"));
});

test("navigation exposes /analytics and analytics API calls send auth + correlation headers", async () => {
  assert.ok(PRIMARY_NAV_ITEMS.some((item) => item.href === "/analytics"));
  assert.deepEqual(resolveRouteContext("/analytics"), {
    title: "Workflow Analytics",
    section: "Telemetry",
  });

  const {
    getAnalytics,
    getPerformance,
    getPerformanceSummary,
    getWorkflowHealth,
    getWorkflowAnalyticsById,
  } = await import("../src/services/api.ts");
  const originalFetch = globalThis.fetch;
  const seenUrls: string[] = [];

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const headers = (init?.headers ?? {}) as Record<string, string>;
    assert.equal(headers["Authorization"], "Bearer analytics-jwt");
    assert.ok(headers["traceparent"]);
    assert.ok(headers["X-Correlation-ID"]);
    seenUrls.push(url);
    return new Response(JSON.stringify({}), { status: 200 });
  }) as typeof fetch;

  try {
    await getAnalytics("analytics-jwt");
    await getPerformance("analytics-jwt");
    await getPerformanceSummary("analytics-jwt");
    await getWorkflowHealth("analytics-jwt");
    await getWorkflowAnalyticsById(42, "analytics-jwt");
    assert.ok(seenUrls[0]?.endsWith("/api/v1/analytics"));
    assert.ok(seenUrls[1]?.endsWith("/api/v1/performance"));
    assert.ok(seenUrls[2]?.endsWith("/api/v1/performance/summary"));
    assert.ok(seenUrls[3]?.endsWith("/api/v1/performance/health"));
    assert.ok(seenUrls[4]?.endsWith("/api/v1/workflows/42/analytics"));
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("Audit remediation: duplicate workflowName health matching, >=5 sample threshold, invalid timestamps, and 401/403 status preservation", async () => {
  const mergedDup = mergePerformanceAndHealth(
    [
      { workflowName: "etl-job", durationMs: 150 },
      { workflowName: "etl-job", durationMs: 9500 },
    ],
    [
      {
        workflowName: "etl-job",
        durationMs: 150,
        health: "HEALTHY",
        reason: "Within expected duration",
      },
      {
        workflowName: "etl-job",
        durationMs: 9500,
        health: "CRITICAL",
        reason: "Exceeded average duration",
      },
    ],
  );
  assert.equal(mergedDup[0]?.health, "HEALTHY");
  assert.equal(mergedDup[1]?.health, "CRITICAL");

  const fiveInsights = deriveOperationalInsights(
    null,
    {
      totalWorkflows: 5,
      completedWorkflows: 3,
      failedWorkflows: 2,
      runningWorkflows: 0,
      pausedWorkflows: 0,
      createdWorkflows: 0,
      cancelledWorkflows: 0,
    },
    null,
    [],
    [],
  );
  const failInsight = fiveInsights.find(
    (i) => i.id === "elevated-failure-rate",
  );
  assert.ok(failInsight);
  assert.equal(failInsight.severity, "critical");

  const now = Date.UTC(2026, 11, 1, 12, 0, 0);
  const invalidTsWorkflows: Workflow[] = [
    {
      id: 1,
      name: "NaN ts",
      goal: "g",
      status: "COMPLETED",
      startedAt: Number.NaN,
    },
    {
      id: 2,
      name: "Negative ts",
      goal: "g",
      status: "COMPLETED",
      startedAt: -100,
    },
    {
      id: 3,
      name: "Valid ts",
      goal: "g",
      status: "COMPLETED",
      startedAt: now - 1000,
    },
  ];
  const filtered = filterWorkflowsForAnalytics(
    invalidTsWorkflows,
    "24h",
    "ALL",
    3,
    now,
  );
  assert.equal(filtered.length, 1);
  assert.equal(filtered[0]?.id, 3);

  const { getAnalytics } = await import("../src/services/api.ts");
  const { extractHttpStatus } = await import(
    "../src/utils/organizationHelpers.ts"
  );
  const originalFetch = globalThis.fetch;
  for (const status of [401, 403]) {
    globalThis.fetch = (async () =>
      new Response(JSON.stringify({ message: "Denied" }), {
        status,
      })) as typeof fetch;
    try {
      await assert.rejects(
        () => getAnalytics("bad-jwt"),
        (err: unknown) => extractHttpStatus(err) === status,
      );
    } finally {
      globalThis.fetch = originalFetch;
    }
  }
});
