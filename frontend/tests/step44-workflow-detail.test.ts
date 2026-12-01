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
  buildExecutionGraphLayout,
  formatDurationMs,
  parseWorkflowIdParam,
  sanitizeDisplayText,
  sanitizeJsonPayload,
} from "../src/utils/workflowDetailHelpers.ts";
import { resolveRouteContext } from "../src/components/shell/navigation.ts";

test("parseWorkflowIdParam validates positive integer workflow IDs", () => {
  assert.equal(parseWorkflowIdParam("42"), 42);
  assert.equal(parseWorkflowIdParam(" 105 "), 105);
  assert.equal(parseWorkflowIdParam("0"), null);
  assert.equal(parseWorkflowIdParam("-5"), null);
  assert.equal(parseWorkflowIdParam("abc"), null);
  assert.equal(parseWorkflowIdParam("12abc"), null);
  assert.equal(parseWorkflowIdParam(undefined), null);
});

test("formatDurationMs formats millisecond, second, and minute durations", () => {
  assert.equal(formatDurationMs(null, 1000), "-");
  assert.equal(formatDurationMs(1000, null), "-");
  assert.equal(formatDurationMs(1000, 1450), "450ms");
  assert.equal(formatDurationMs(1000, 3500), "2.50s");
  assert.equal(formatDurationMs(0, 75_000), "1m 15.0s");
});

test("sanitizeJsonPayload redacts sensitive keys and JWTs while preserving {{secret:...}} refs", () => {
  const raw = JSON.stringify({
    url: "https://api.example.com",
    headers: {
      Authorization: "Bearer super-secret-jwt-value",
      "x-api-key": "{{secret:EXTERNAL_API_KEY}}",
    },
    password: "plaintext-password",
    nested: {
      token: "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxIn0.signaturevalue",
      safeField: "ok",
    },
  });

  const result = sanitizeJsonPayload(raw);
  assert.ok(result);
  assert.equal(result.truncated, false);
  const parsed = JSON.parse(result.formatted);
  assert.equal(parsed.headers.Authorization, "[REDACTED]");
  assert.equal(parsed.headers["x-api-key"], "{{secret:EXTERNAL_API_KEY}}");
  assert.equal(parsed.password, "[REDACTED]");
  assert.equal(parsed.nested.token, "[REDACTED]");
  assert.equal(parsed.nested.safeField, "ok");

  // Truncation check
  const huge = JSON.stringify({ data: "a".repeat(200) });
  const truncated = sanitizeJsonPayload(huge, 80);
  assert.ok(truncated);
  assert.equal(truncated.truncated, true);
  assert.ok(truncated.formatted.includes("[truncated"));
});

test("buildExecutionGraphLayout handles DAG dependsOn and legacy executionOrder", () => {
  const dagLayout = buildExecutionGraphLayout([
    { id: 1, taskKey: "fetch", name: "Fetch", status: "COMPLETED", dependsOn: [] },
    { id: 2, taskKey: "transform", name: "Transform", status: "RUNNING", dependsOn: ["fetch"] },
    { id: 3, taskKey: "notify", name: "Notify", status: "PENDING", dependsOn: ["transform"] },
  ]);
  assert.equal(dagLayout.items.length, 3);
  assert.equal(dagLayout.edges.length, 2);
  assert.equal(dagLayout.items[0].depth, 0);
  assert.equal(dagLayout.items[1].depth, 1);
  assert.equal(dagLayout.items[2].depth, 2);

  // Legacy linear fallback when dependsOn is omitted
  const linearLayout = buildExecutionGraphLayout([
    { id: 10, name: "Step B", executionOrder: 2 },
    { id: 11, name: "Step A", executionOrder: 1 },
  ]);
  assert.equal(linearLayout.edges.length, 1);
});

test("resolveRouteContext resolves /workflows/[id] route metadata", () => {
  assert.deepEqual(resolveRouteContext("/workflows/42"), {
    title: "Workflow #42",
    section: "Executions",
  });
});

test("workflow detail API functions propagate correlation headers and handle errors safely", async () => {
  const {
    getWorkflowAnalyticsById,
    getWorkflowById,
    getWorkflowExecutionsPage,
    triggerWorkflowAction,
  } = await import("../src/services/api.ts");
  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; method: string; auth: string | null; traceparent: string | null }> = [];

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const headers = new Headers(init?.headers);
    calls.push({
      url,
      method: init?.method ?? "GET",
      auth: headers.get("Authorization"),
      traceparent: headers.get("traceparent"),
    });

    if (url.endsWith("/executions?page=0&size=20")) {
      return new Response(
        JSON.stringify({ content: [{ id: 101, status: "COMPLETED" }], number: 0, totalPages: 1, totalElements: 1 }),
        { status: 200 },
      );
    }
    if (url.endsWith("/analytics")) {
      return new Response(JSON.stringify({ workflowId: 7, totalExecutions: 1, successRate: 100 }), { status: 200 });
    }
    if (url.endsWith("/retry")) {
      return new Response(JSON.stringify({ id: 7, name: "wf", goal: "g", status: "RUNNING" }), { status: 200 });
    }
    return new Response(JSON.stringify({ id: 7, name: "wf", goal: "g", status: "COMPLETED" }), { status: 200 });
  }) as typeof fetch;

  try {
    const wf = await getWorkflowById(7, "jwt-abc");
    assert.equal(wf.id, 7);

    const execs = await getWorkflowExecutionsPage(7, "jwt-abc", 0, 20);
    assert.equal(execs.content.length, 1);

    const analytics = await getWorkflowAnalyticsById(7, "jwt-abc");
    assert.equal(analytics.workflowId, 7);

    const retried = await triggerWorkflowAction(7, "retry", "jwt-abc");
    assert.equal(retried.status, "RUNNING");

    assert.equal(calls.length, 4);
    for (const c of calls) {
      assert.equal(c.auth, "Bearer jwt-abc");
      assert.ok(c.traceparent && c.traceparent.startsWith("00-"));
    }
    assert.equal(calls[3].method, "PATCH");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("sanitizeDisplayText and sanitizeJsonPayload scrub compound keys, credential URLs, and PEM private keys", () => {
  const rawText =
    "Failed calling https://admin:s3cr3t@internal.local/api with Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxIn0.sig12345678";
  const scrubbedText = sanitizeDisplayText(rawText);
  assert.ok(!scrubbedText.includes("s3cr3t"));
  assert.ok(scrubbedText.includes("https://[REDACTED]@internal.local/api"));
  assert.ok(scrubbedText.includes("Bearer [REDACTED]"));

  const compoundJson = JSON.stringify({
    client_secret: "cs_live_12345",
    accessToken: "at_999",
    dbPassword: "pg_password",
    pem: "-----BEGIN RSA PRIVATE KEY-----\nMIIE...\n-----END RSA PRIVATE KEY-----",
    items: [{ webhookSecret: "whsec_abc" }],
  });
  const sanitized = sanitizeJsonPayload(compoundJson);
  assert.ok(sanitized);
  const parsed = JSON.parse(sanitized.formatted);
  assert.equal(parsed.client_secret, "[REDACTED]");
  assert.equal(parsed.accessToken, "[REDACTED]");
  assert.equal(parsed.dbPassword, "[REDACTED]");
  assert.equal(parsed.pem, "[REDACTED_PRIVATE_KEY]");
  assert.equal(parsed.items[0].webhookSecret, "[REDACTED]");
});
