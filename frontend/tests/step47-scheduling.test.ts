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
import type { Workflow } from "../src/types/workflow.ts";

const { createWorkflow, getWorkflowsPage } = await import(
  "../src/services/api.ts"
);
const {
  buildPresetLocalDateTime,
  computeScheduleOverviewMetrics,
  convertLocalDateTimeToUtcIso,
  extractScheduledWorkflows,
  filterAndSortSchedules,
  formatLocalDateTimeForBackend,
  getScheduleTimingState,
  parseScheduledAtMs,
  validateScheduleCreateInput,
} = await import("../src/utils/schedulingHelpers.ts");

const NOW_MS = Date.parse("2026-12-01T12:00:00Z");
const LOCAL_NOW_MS = Date.parse("2026-12-01T12:00:00");

const MIXED_WORKFLOWS: Workflow[] = [
  {
    id: 1,
    name: "on-demand-job",
    goal: "Manual run",
    status: "COMPLETED",
    scheduled: false,
    scheduledAt: null,
  },
  {
    id: 2,
    name: "upcoming-etl",
    goal: "Run ETL at 14:00",
    status: "CREATED",
    scheduled: true,
    scheduledAt: "2026-12-01T14:00:00",
  },
  {
    id: 3,
    name: "due-cleanup",
    goal: "Cleanup overdue",
    status: "CREATED",
    scheduled: true,
    scheduledAt: "2026-12-01T11:50:00",
  },
  {
    id: 4,
    name: "failed-report",
    goal: "Generate report",
    status: "FAILED",
    scheduled: true,
    scheduledAt: "2026-12-01T10:00:00",
  },
  {
    id: 5,
    name: "paused-sync",
    goal: "Sync partner",
    status: "PAUSED",
    scheduled: true,
    scheduledAt: "2026-12-01T11:00:00",
  },
];

test("extractScheduledWorkflows filters only scheduled workflows", () => {
  const scheduled = extractScheduledWorkflows(MIXED_WORKFLOWS);
  assert.deepEqual(
    scheduled.map((w) => w.id),
    [2, 3, 4, 5],
  );
});

test("getScheduleTimingState and computeScheduleOverviewMetrics classify upcoming, due, paused, and failed", () => {
  const scheduled = extractScheduledWorkflows(MIXED_WORKFLOWS);
  assert.equal(getScheduleTimingState(scheduled[0], NOW_MS).kind, "UPCOMING");
  assert.equal(getScheduleTimingState(scheduled[1], NOW_MS).kind, "DUE");
  assert.equal(getScheduleTimingState(scheduled[2], NOW_MS).kind, "FAILED");
  assert.equal(getScheduleTimingState(scheduled[3], NOW_MS).kind, "PAUSED");

  const metrics = computeScheduleOverviewMetrics(scheduled, NOW_MS);
  assert.deepEqual(metrics, {
    totalScheduled: 4,
    upcomingCount: 1,
    dueOrRunningCount: 1,
    pausedCount: 1,
    completedCount: 0,
    failedCount: 1,
  });
});

test("filterAndSortSchedules filters by search, status, timing and sorts by scheduledAt", () => {
  const scheduled = extractScheduledWorkflows(MIXED_WORKFLOWS);

  const upcoming = filterAndSortSchedules(
    scheduled,
    "",
    "ALL",
    "UPCOMING",
    "scheduled-asc",
    NOW_MS,
  );
  assert.deepEqual(upcoming.map((w) => w.id), [2]);

  const byQuery = filterAndSortSchedules(
    scheduled,
    "report",
    "FAILED",
    "EXECUTED",
    "scheduled-asc",
    NOW_MS,
  );
  assert.deepEqual(byQuery.map((w) => w.id), [4]);

  const sortedAsc = filterAndSortSchedules(
    scheduled,
    "",
    "ALL",
    "ALL",
    "scheduled-asc",
    NOW_MS,
  );
  assert.deepEqual(sortedAsc.map((w) => w.id), [4, 5, 3, 2]);
});

test("validateScheduleCreateInput rejects blank fields, malformed dates, and past timestamps", () => {
  assert.equal(
    validateScheduleCreateInput(
      { name: "", goal: "g", scheduledAtLocal: "2026-12-01T14:00" },
      LOCAL_NOW_MS,
    ).valid,
    false,
  );
  assert.equal(
    validateScheduleCreateInput(
      { name: "job", goal: "g", scheduledAtLocal: "invalid-date" },
      LOCAL_NOW_MS,
    ).valid,
    false,
  );
  assert.equal(
    validateScheduleCreateInput(
      { name: "job", goal: "g", scheduledAtLocal: "2026-12-01T11:00" },
      LOCAL_NOW_MS,
    ).valid,
    false,
  );
  assert.equal(
    validateScheduleCreateInput(
      { name: "job", goal: "g", scheduledAtLocal: "2026-12-01T13:30" },
      LOCAL_NOW_MS,
    ).valid,
    true,
  );
});

test("formatLocalDateTimeForBackend and buildPresetLocalDateTime produce valid Spring LocalDateTime strings", () => {
  assert.equal(
    formatLocalDateTimeForBackend("2026-12-01T14:30"),
    "2026-12-01T14:30:00",
  );
  assert.equal(
    formatLocalDateTimeForBackend("2026-12-01T14:30:15"),
    "2026-12-01T14:30:15",
  );
  const preset = buildPresetLocalDateTime(60, NOW_MS);
  assert.match(preset, /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/);
});

test("navigation exposes /schedules and resolves /schedules/[id] route context", () => {
  const navItem = PRIMARY_NAV_ITEMS.find((i) => i.href === "/schedules");
  assert.ok(navItem);
  assert.equal(navItem.shortcut, "G S");
  assert.deepEqual(resolveRouteContext("/schedules"), {
    title: "Schedules",
    section: "Automation",
  });
  assert.deepEqual(resolveRouteContext("/schedules/42"), {
    title: "Schedule #42",
    section: "Automation",
  });
});

test("getWorkflowsPage sort parameter and createWorkflow scheduledAt payload integrate with backend contract", async () => {
  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; method: string; body?: string }> = [];

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = init?.method ?? "GET";
    const body = typeof init?.body === "string" ? init.body : undefined;
    calls.push({ url, method, body });
    if (method === "POST") {
      return new Response(
        JSON.stringify({
          id: 99,
          name: "nightly",
          goal: "run",
          status: "CREATED",
          scheduled: true,
          scheduledAt: "2026-12-01T14:30:00",
        }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    }
    return new Response(
      JSON.stringify({
        content: [MIXED_WORKFLOWS[1]],
        number: 0,
        size: 50,
        totalElements: 1,
        totalPages: 1,
      }),
      { status: 200, headers: { "Content-Type": "application/json" } },
    );
  }) as typeof fetch;

  try {
    const page = await getWorkflowsPage("jwt-1", 0, 50, "scheduledAt,desc");
    assert.equal(page.content.length, 1);
    assert.ok(calls[0].url.includes("sort=scheduledAt%2Cdesc"));

    const created = await createWorkflow(
      {
        name: "nightly",
        goal: "run",
        scheduledAt: "2026-12-01T14:30:00",
        tasks: [],
      },
      "jwt-1",
    );
    assert.equal(created.id, 99);
    assert.equal(created.scheduled, true);
    assert.ok(calls[1].body?.includes('"scheduledAt":"2026-12-01T14:30:00"'));
  } finally {
    globalThis.fetch = originalFetch;
  }
});


test("parseScheduledAtMs normalizes Java LocalDateTime nanoseconds as UTC and convertLocalDateTimeToUtcIso converts local input", () => {
  assert.equal(parseScheduledAtMs(null), null);
  assert.equal(parseScheduledAtMs(""), null);
  assert.equal(parseScheduledAtMs("not-a-date"), null);
  const nanoMs = parseScheduledAtMs("2026-12-31T23:30:00.123456789");
  assert.equal(nanoMs, Date.parse("2026-12-31T23:30:00.123Z"));

  const utcIso = convertLocalDateTimeToUtcIso("2026-12-01T14:30");
  assert.ok(utcIso !== null);
  assert.match(utcIso, /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:00$/);
  assert.equal(Date.parse(`${utcIso}Z`), new Date("2026-12-01T14:30").getTime());
  assert.equal(convertLocalDateTimeToUtcIso("bad-date"), null);
});
