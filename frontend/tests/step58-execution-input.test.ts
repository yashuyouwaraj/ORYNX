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
    if (specifier.startsWith("./") && !specifier.endsWith(".ts") && context && typeof context === "object" && "parentURL" in context) {
      const parentUrl = (context as { parentURL?: string }).parentURL;
      if (parentUrl && parentUrl.startsWith("file://")) {
        const target = path.resolve(path.dirname(fileURLToPath(parentUrl)), `${specifier}.ts`);
        return { shortCircuit: true, url: pathToFileURL(target).href };
      }
    }
    return nextResolve(specifier, context);
  },
});

const {
  validateAndParseExecutionInput,
  formatExecutionInputForDisplay,
} = await import("../src/utils/executionInputHelpers.ts");
const {
  startWorkflowExecution,
  getWorkflowExecutionById,
  getWorkflowExecutionTasks,
} = await import("../src/services/api.ts");

test("Step 58 validateAndParseExecutionInput enforces JSON object, bounds, and secret-syntax ban", () => {
  assert.deepEqual(validateAndParseExecutionInput(""), {
    valid: true,
    input: undefined,
  });

  const validRes = validateAndParseExecutionInput(
    '{"customerId": 42, "region": "APAC", "request": {"priority": "high"}}',
  );
  assert.equal(validRes.valid, true);
  assert.equal(validRes.input?.customerId, 42);

  assert.equal(validateAndParseExecutionInput("{bad json").valid, false);
  assert.equal(validateAndParseExecutionInput("[1, 2, 3]").valid, false);
  assert.equal(
    validateAndParseExecutionInput('{"token": "{{secret:API_KEY}}"}').valid,
    false,
  );

  // Key length & element bounds
  const longKey = "k".repeat(129);
  assert.equal(
    validateAndParseExecutionInput(JSON.stringify({ [longKey]: "v" })).valid,
    false,
  );

  // formatExecutionInputForDisplay redacts sensitive keys
  const redacted = formatExecutionInputForDisplay(
    '{"region":"us-east-1","apiKey":"super-secret-value","password":"pw"}',
  );
  assert.ok(redacted && redacted.includes("us-east-1"));
  assert.ok(redacted && !redacted.includes("super-secret-value"));
  assert.ok(redacted && !redacted.includes("pw"));

  // Depth > 8 rejected
  const tooDeep = '{"a":{"b":{"c":{"d":{"e":{"f":{"g":{"h":{"i":1}}}}}}}}}';
  assert.equal(validateAndParseExecutionInput(tooDeep).valid, false);

  // > 32 KB rejected
  const oversized = JSON.stringify({ data: "x".repeat(33_000) });
  assert.equal(validateAndParseExecutionInput(oversized).valid, false);

  const formatted = formatExecutionInputForDisplay('{"a":1}');
  assert.equal(formatted?.includes('"a": 1'), true);
});

test("Step 58 execution APIs send runtime input and fetch execution-scoped tasks", async () => {
  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; method: string; body?: string }> = [];

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = init?.method ?? "GET";
    const body = typeof init?.body === "string" ? init.body : undefined;
    calls.push({ url, method, body });

    if (url.endsWith("/api/v1/workflows/7/executions") && method === "POST") {
      return new Response(
        JSON.stringify({ id: 99, status: "RUNNING", versionNumber: 2, inputJson: '{"customerId":42}' }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    }
    if (url.endsWith("/api/v1/workflows/7/executions/99/tasks")) {
      return new Response(
        JSON.stringify([{ id: 1, taskKey: "t1", name: "Fetch", status: "COMPLETED" }]),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    }
    return new Response(
      JSON.stringify({ id: 99, status: "COMPLETED", inputJson: '{"customerId":42}' }),
      { status: 200, headers: { "Content-Type": "application/json" } },
    );
  }) as typeof fetch;

  try {
    const exec = await startWorkflowExecution(7, 2, "jwt", { customerId: 42 });
    assert.equal(exec.id, 99);
    assert.equal(JSON.parse(calls[0].body ?? "{}").input.customerId, 42);

    const fetched = await getWorkflowExecutionById(7, 99, "jwt");
    assert.equal(fetched.id, 99);

    const tasks = await getWorkflowExecutionTasks(7, 99, "jwt");
    assert.equal(tasks.length, 1);
    assert.equal(tasks[0].taskKey, "t1");
  } finally {
    globalThis.fetch = originalFetch;
  }
});
