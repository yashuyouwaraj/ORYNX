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
  resolve(specifier: string, context: unknown, nextResolve: (specifier: string, context: unknown) => unknown) {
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

const { startWorkflowExecution } = await import("../src/services/api.ts");

test("M1-D: manual execution propagates optional idempotency key", async () => {
  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; init?: RequestInit }> = [];

  try {
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      calls.push({ url: String(input), init });
      return new Response(JSON.stringify({
        id: 42,
        workflowId: 1,
        status: "QUEUED",
        idempotencyKey: "test-key-123",
      }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    }) as typeof fetch;

    const exec = await startWorkflowExecution(1, undefined, "test-token", {}, "test-key-123");

    assert.equal(exec.id, 42);
    assert.equal(exec.idempotencyKey, "test-key-123");
    assert.equal(calls.length, 1);
    const headers = new Headers(calls[0].init?.headers);
    assert.equal(headers.get("Authorization"), "Bearer test-token");
    assert.equal(headers.get("Idempotency-Key"), "test-key-123");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("M1-D: reused idempotency key returns the existing execution", async () => {
  const originalFetch = globalThis.fetch;
  let callCount = 0;

  try {
    globalThis.fetch = (async () => {
      callCount += 1;
      return new Response(JSON.stringify({
        id: 77,
        workflowId: 1,
        status: "QUEUED",
        idempotencyKey: "duplicate-key",
      }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    }) as typeof fetch;

    const first = await startWorkflowExecution(1, undefined, "test-token", {}, "duplicate-key");
    const second = await startWorkflowExecution(1, undefined, "test-token", {}, "duplicate-key");

    assert.equal(first.id, second.id);
    assert.equal(first.idempotencyKey, second.idempotencyKey);
    assert.equal(callCount, 2);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("M1-D: blank idempotency key is rejected by the API", async () => {
  const originalFetch = globalThis.fetch;

  try {
    globalThis.fetch = (async () => new Response("Invalid idempotency key", {
      status: 400,
      headers: { "Content-Type": "text/plain" },
    })) as typeof fetch;

    await assert.rejects(
      startWorkflowExecution(1, undefined, "test-token", {}, "   "),
      (error: unknown) => error instanceof Error && error.message.includes("status=400"),
    );
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("M1-D: manual execution without a key uses the existing payload contract", async () => {
  const originalFetch = globalThis.fetch;
  let capturedBody = "";

  try {
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      capturedBody = String(init?.body ?? "");
      assert.equal(new Headers(init?.headers).has("Idempotency-Key"), false);
      return new Response(JSON.stringify({ id: 11, workflowId: 1, status: "QUEUED" }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    }) as typeof fetch;

    const exec = await startWorkflowExecution(1, undefined, "test-token", {});

    assert.equal(exec.id, 11);
    assert.deepEqual(JSON.parse(capturedBody), {});
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("M1-D: network failure preserves the caller supplied key", async () => {
  const originalFetch = globalThis.fetch;
  const headerKeys: Array<string | null> = [];
  let attempts = 0;

  try {
    globalThis.fetch = (async (_input: RequestInfo | URL, init?: RequestInit) => {
      attempts += 1;
      headerKeys.push(new Headers(init?.headers).get("Idempotency-Key"));
      if (attempts === 1) {
        throw new TypeError("network failure");
      }
      return new Response(JSON.stringify({ id: 12, workflowId: 1, status: "QUEUED", idempotencyKey: "retry-key" }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    }) as typeof fetch;

    await assert.rejects(
      startWorkflowExecution(1, undefined, "test-token", {}, "retry-key"),
      /network failure/,
    );
    const retried = await startWorkflowExecution(1, undefined, "test-token", {}, "retry-key");

    assert.equal(retried.id, 12);
    assert.deepEqual(headerKeys, ["retry-key", "retry-key"]);
  } finally {
    globalThis.fetch = originalFetch;
  }
});
