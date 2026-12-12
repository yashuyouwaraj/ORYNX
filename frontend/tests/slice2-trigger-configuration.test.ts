import assert from "node:assert/strict";
import fs from "node:fs";
import * as nodeModule from "node:module";
import path from "node:path";
import test from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";

import {
  buildWebhookEndpointUrl,
  createScheduleTriggerForm,
  hasTriggerDraftChanges,
  isUpdateSchedulePayload,
  resolveInitialTriggerMode,
  scheduleToTriggerForm,
  summarizeWorkflowTriggers,
  toUpdateSchedulePayload,
  validateScheduleTriggerForm,
} from "../src/lib/designer/triggerConfiguration.ts";
import type { WorkflowTriggersResponse } from "../src/types/trigger.ts";
import type { WorkflowSchedule } from "../src/types/workflow.ts";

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

function emptyTriggers(): WorkflowTriggersResponse {
  return {
    workflowId: 7,
    currentVersion: 3,
    schedules: { content: [], totalElements: 0, totalPages: 0 },
    webhooks: { content: [], totalElements: 0, totalPages: 0 },
    forms: { content: [], totalElements: 0, totalPages: 0 },
    legacySchedule: { scheduled: false, scheduledAt: null },
  };
}

function schedule(overrides: Partial<WorkflowSchedule> = {}): WorkflowSchedule {
  return {
    id: 11,
    workflowId: 7,
    workflowName: "Trigger target",
    name: "Nightly",
    scheduleType: "CRON",
    cronExpression: "0 0 9 * * *",
    timezone: "UTC",
    enabled: true,
    paused: false,
    nextFireAt: 1_800_000_000_000,
    lastFireAt: null,
    versionPolicy: "PINNED_VERSION",
    pinnedVersionNumber: 2,
    missedFirePolicy: "SKIP",
    concurrencyPolicy: "FORBID_OVERLAPPING",
    scheduleGeneration: 1,
    version: 4,
    createdAt: 1,
    updatedAt: 2,
    ...overrides,
  };
}

test("trigger selection is manual only when no durable or legacy trigger exists", () => {
  const empty = emptyTriggers();
  assert.equal(resolveInitialTriggerMode(empty), "MANUAL");
  assert.equal(summarizeWorkflowTriggers(empty).label, "Manual start");

  const legacy = emptyTriggers();
  legacy.legacySchedule = { scheduled: true, scheduledAt: "2027-01-15T10:30" };
  assert.equal(resolveInitialTriggerMode(legacy), "SCHEDULE");
  assert.equal(summarizeWorkflowTriggers(legacy).configuredCount, 1);
});

test("saved configuration summary prefers active triggers and reports partial pages honestly", () => {
  const data = emptyTriggers();
  data.schedules = {
    content: [schedule()],
    totalElements: 150,
    totalPages: 2,
  };
  data.webhooks.content = [{
    id: 5,
    userId: 1,
    workflowId: 7,
    triggerKey: "deploy",
    name: "Deploy",
    eventType: "push",
    enabled: true,
    replayWindowSeconds: 300,
    createdAt: 1,
    updatedAt: 2,
  }];

  assert.equal(resolveInitialTriggerMode(data), "SCHEDULE");
  const summary = summarizeWorkflowTriggers(data);
  assert.equal(summary.configuredCount, 151);
  assert.equal(summary.activeCount, 2);
  assert.equal(summary.partiallyLoaded, true);
  assert.match(summary.label, /in loaded records/);
});

test("schedule form validates cron, timezone, required names, and pinned versions", () => {
  const valid = createScheduleTriggerForm(7, 3, "Asia/Kolkata");
  const result = validateScheduleTriggerForm(valid);
  assert.equal(result.ok, true);
  if (result.ok) {
    assert.equal(result.payload.workflowId, 7);
    assert.equal(result.payload.versionPolicy, "CURRENT_VERSION_AT_FIRE_TIME");
    assert.equal(result.payload.pinnedVersionNumber, null);
  }

  assert.equal(validateScheduleTriggerForm({ ...valid, name: "" }).ok, false);
  assert.equal(validateScheduleTriggerForm({ ...valid, cronExpression: "bad" }).ok, false);
  assert.equal(validateScheduleTriggerForm({ ...valid, timezone: "Mars/Olympus" }).ok, false);
  assert.equal(validateScheduleTriggerForm({
    ...valid,
    versionPolicy: "PINNED_VERSION",
    pinnedVersionInput: "0",
  }).ok, false);
});

test("saved schedule hydration and optimistic-lock update preserve version semantics", () => {
  const saved = schedule();
  const form = scheduleToTriggerForm(saved);
  assert.equal(form.enabled, true);
  assert.equal(form.pinnedVersionInput, "2");

  const updated = toUpdateSchedulePayload({ ...form, name: "Updated" }, saved.version);
  assert.equal(isUpdateSchedulePayload(updated), true);
  if (isUpdateSchedulePayload(updated)) {
    assert.equal(updated.expectedVersion, 4);
    assert.equal(updated.versionPolicy, "PINNED_VERSION");
    assert.equal(updated.pinnedVersionNumber, 2);
  }
});

test("dirty detection distinguishes saved, edited, and discarded trigger drafts", () => {
  const saved = createScheduleTriggerForm(7, 2, "UTC");
  const edited = { ...saved, cronExpression: "0 0 * * * *" };
  assert.equal(hasTriggerDraftChanges(edited, saved), true);
  assert.equal(hasTriggerDraftChanges({ ...edited, cronExpression: saved.cronExpression }, saved), false);
  assert.equal(hasTriggerDraftChanges(saved, null), true);
});

test("webhook copy value is a real absolute ingress URL", () => {
  assert.equal(
    buildWebhookEndpointUrl("deploy hook", "http://localhost:8080/"),
    "http://localhost:8080/api/v1/webhooks/ingest/deploy%20hook",
  );
});

test("workflow trigger facade API sends auth and preserves safe server errors", async () => {
  const { getWorkflowTriggers } = await import("../src/services/api.ts");
  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; init?: RequestInit }> = [];
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(input), init });
    return new Response(JSON.stringify(emptyTriggers()), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  }) as typeof fetch;
  try {
    const loaded = await getWorkflowTriggers(7, "jwt-token");
    assert.equal(loaded.currentVersion, 3);
    assert.match(calls[0].url, /\/api\/v1\/workflows\/7\/triggers\?page=0&size=100$/);
    const headers = new Headers(calls[0].init?.headers);
    assert.equal(headers.get("Authorization"), "Bearer jwt-token");
    assert.ok(headers.get("traceparent"));
  } finally {
    globalThis.fetch = originalFetch;
  }

  globalThis.fetch = (async () => new Response(
    JSON.stringify({ error: "Workflow not found" }),
    { status: 404, headers: { "Content-Type": "application/json" } },
  )) as typeof fetch;
  try {
    await assert.rejects(
      () => getWorkflowTriggers(999, "jwt-token"),
      (error: Error & { status?: number }) => error.status === 404 && error.message.includes("Workflow not found"),
    );
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("Designer integration includes real writes, lifecycle confirmation, unsaved guards, and accessible controls", () => {
  const designer = fs.readFileSync(
    path.resolve(import.meta.dirname, "../src/components/designer/WorkflowDesigner.tsx"),
    "utf8",
  );
  const panel = fs.readFileSync(
    path.resolve(import.meta.dirname, "../src/components/designer/TriggerConfigurationPanel.tsx"),
    "utf8",
  );

  assert.match(designer, /<TriggerConfigurationPanel/);
  assert.match(designer, /id: "FORM"/);
  assert.match(designer, /href="\/forms"/);
  for (const api of ["createSchedule", "updateSchedule", "createWebhookTrigger", "createFormTrigger", "triggerScheduleLifecycle", "enableWebhookTrigger", "disableFormTrigger"]) {
    assert.match(panel, new RegExp(api));
  }
  assert.match(panel, /beforeunload/);
  assert.match(panel, /Discard unsaved trigger changes/);
  assert.match(panel, /aria-label="Trigger type"/);
  assert.match(panel, /aria-pressed=/);
  assert.match(panel, /Copy endpoint URL/);
  assert.match(panel, /Copy public URL/);
  assert.match(panel, /historical workflow/);
});
