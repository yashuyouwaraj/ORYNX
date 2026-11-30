import assert from "node:assert/strict";
import * as nodeModule from "node:module";
import path from "node:path";
import test from "node:test";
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
  formatEventTitle,
  formatStateTransition,
  parseSafeMetadata,
  resolveOutcomeBadge,
} from "../src/utils/timelineHelpers.ts";

const { getTimelineEvents } = await import("../src/services/api.ts");

test("resolveOutcomeBadge maps workflow and task outcomes consistently", () => {
  assert.equal(
    resolveOutcomeBadge({ status: "COMPLETED", timestamp: 1 }).label,
    "SUCCESS",
  );
  assert.equal(
    resolveOutcomeBadge({ status: "RUNNING", outcome: "FAILURE", timestamp: 1 })
      .label,
    "FAILURE",
  );
  assert.equal(
    resolveOutcomeBadge({ status: "RETRYING", timestamp: 1 }).label,
    "RETRY",
  );
  assert.equal(
    resolveOutcomeBadge({ status: "CANCELLED", timestamp: 1 }).label,
    "CANCELLED",
  );
  assert.equal(
    resolveOutcomeBadge({ status: "PAUSED", timestamp: 1 }).label,
    "PAUSED",
  );
  assert.equal(
    resolveOutcomeBadge({ status: "UNKNOWN_CUSTOM", timestamp: 1 }).label,
    "INFO",
  );
});

test("formatEventTitle and formatStateTransition format structured lifecycle events", () => {
  assert.equal(
    formatEventTitle({
      eventType: "TASK_FAILED",
      taskName: "enrich-data",
      status: "FAILED",
      timestamp: 1000,
    }),
    "TASK_FAILED · enrich-data",
  );
  assert.equal(
    formatEventTitle({
      eventType: "WORKFLOW_STARTED",
      status: "RUNNING",
      timestamp: 1000,
    }),
    "WORKFLOW_STARTED",
  );
  assert.equal(
    formatStateTransition({
      status: "RUNNING",
      previousState: "CREATED",
      newState: "RUNNING",
      timestamp: 1000,
    }),
    "CREATED -> RUNNING",
  );
  assert.equal(
    formatStateTransition({
      status: "CREATED",
      newState: "CREATED",
      timestamp: 1000,
    }),
    "CREATED",
  );
  assert.equal(
    formatStateTransition({ status: "INFO", timestamp: 1000 }),
    null,
  );
});

test("parseSafeMetadata safely parses object JSON and rejects malformed or non-object payloads", () => {
  assert.deepEqual(parseSafeMetadata('{"attempt":2,"reason":"timeout"}'), {
    attempt: 2,
    reason: "timeout",
  });
  assert.equal(parseSafeMetadata("[1,2,3]"), null);
  assert.equal(parseSafeMetadata("not-json"), null);
  assert.equal(parseSafeMetadata("   "), null);
});

test("getTimelineEvents builds filtered cursor query URL and propagates correlation header", async () => {
  const originalFetch = globalThis.fetch;
  let capturedUrl = "";
  let capturedAuth = "";
  let capturedCorrelation = "";

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    capturedUrl = String(input);
    const headers = new Headers(init?.headers);
    capturedAuth = headers.get("Authorization") ?? "";
    capturedCorrelation = headers.get("X-Correlation-Id") ?? "";
    return new Response(
      JSON.stringify({
        content: [
          {
            id: 42,
            workflowId: 7,
            eventType: "TASK_COMPLETED",
            status: "COMPLETED",
            timestamp: 1700000000000,
          },
        ],
        size: 10,
        hasMore: true,
        nextCursorTs: 1700000000000,
        nextCursorId: 42,
      }),
      { status: 200, headers: { "Content-Type": "application/json" } },
    );
  }) as typeof fetch;

  try {
    const result = await getTimelineEvents(
      7,
      {
        category: "TASK",
        outcome: "SUCCESS",
        taskId: 12,
        executionId: 99,
        cursorTs: 1700000005000,
        cursorId: 50,
        size: 10,
      },
      "jwt-test-token",
    );

    assert.equal(result.hasMore, true);
    assert.equal(result.nextCursorId, 42);
    assert.equal(result.content.length, 1);
    assert.match(capturedUrl, /\/api\/v1\/timeline\/7\/events\?/);
    assert.match(capturedUrl, /category=TASK/);
    assert.match(capturedUrl, /outcome=SUCCESS/);
    assert.match(capturedUrl, /taskId=12/);
    assert.match(capturedUrl, /executionId=99/);
    assert.match(capturedUrl, /cursorTs=1700000005000/);
    assert.match(capturedUrl, /cursorId=50/);
    assert.match(capturedUrl, /size=10/);
    assert.equal(capturedAuth, "Bearer jwt-test-token");
    assert.ok(capturedCorrelation.length > 0);
  } finally {
    globalThis.fetch = originalFetch;
  }
});
