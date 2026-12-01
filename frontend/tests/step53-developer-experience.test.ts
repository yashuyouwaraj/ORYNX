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

import type { DesignerDraft } from "../src/lib/designer/types.ts";
import { validateDesignerDraft } from "../src/lib/designer/validation.ts";

const dxHelpersPromise = import("../src/utils/developerExperienceHelpers.ts");

function makeTwoNodeDraft(): DesignerDraft {
  return {
    name: "dx-test-workflow",
    goal: "Verify developer experience validation and helpers",
    nodes: [
      {
        id: "n1",
        taskKey: "prev_step",
        name: "Fetch Upstream",
        taskType: "HTTP_CALL",
        position: { x: 0, y: 0 },
        joinPolicy: "ALL_SUCCESS",
        timeoutMs: 10000,
        maxRetries: 1,
        retryPolicy: {},
        config: {
          method: "GET",
          url: "https://api.example.com/v1/items",
          headersJson: "",
          bodyText: "",
        },
        whenJson: "",
      },
      {
        id: "n2",
        taskKey: "next_step",
        name: "Transform Result",
        taskType: "TRANSFORM",
        position: { x: 300, y: 0 },
        joinPolicy: "ALL_SUCCESS",
        timeoutMs: 10000,
        maxRetries: 0,
        retryPolicy: {},
        config: {
          rawConfigJson: JSON.stringify({
            operation: "PICK_KEYS",
            keys: ["statusCode", "body"],
          }),
        },
        whenJson: "",
      },
    ],
    edges: [{ id: "e1", source: "n1", target: "n2" }],
  };
}

test("validateDesignerDraft enforces DagValidator when-predicate AST rules", () => {
  // Reject invalid op/path/value schema
  const badForm = makeTwoNodeDraft();
  badForm.nodes[1]!.whenJson = JSON.stringify({
    op: "EQ",
    path: "tasks.prev_step.output.statusCode",
    value: 200,
  });
  const badFormReport = validateDesignerDraft(badForm);
  assert.equal(badFormReport.valid, false);
  assert.ok(badFormReport.issues.some((i) => i.code === "INVALID_WHEN_FORM"));

  // Reject unsupported operator
  const badOp = makeTwoNodeDraft();
  badOp.nodes[1]!.whenJson = JSON.stringify({
    operator: "REGEX_MATCH",
    left: "{{tasks.prev_step.output.body}}",
    right: "ok",
  });
  assert.ok(
    validateDesignerDraft(badOp).issues.some(
      (i) => i.code === "UNSUPPORTED_WHEN_OPERATOR",
    ),
  );

  // Reject unary EXISTS with right operand
  const unaryWithRight = makeTwoNodeDraft();
  unaryWithRight.nodes[1]!.whenJson = JSON.stringify({
    operator: "EXISTS",
    left: "{{tasks.prev_step.output.body}}",
    right: true,
  });
  assert.ok(
    validateDesignerDraft(unaryWithRight).issues.some(
      (i) => i.code === "WHEN_UNARY_FORBIDS_RIGHT",
    ),
  );

  // Reject binary EQ missing right operand
  const missingRight = makeTwoNodeDraft();
  missingRight.nodes[1]!.whenJson = JSON.stringify({
    operator: "EQ",
    left: "{{tasks.prev_step.output.statusCode}}",
  });
  assert.ok(
    validateDesignerDraft(missingRight).issues.some(
      (i) => i.code === "WHEN_RIGHT_REQUIRED",
    ),
  );

  // Reject nesting depth > 3
  const deepWhen = makeTwoNodeDraft();
  deepWhen.nodes[1]!.whenJson = JSON.stringify({
    all: [
      {
        any: [
          {
            all: [
              {
                operator: "EQ",
                left: "{{tasks.prev_step.output.statusCode}}",
                right: 200,
              },
            ],
          },
        ],
      },
    ],
  });
  assert.ok(
    validateDesignerDraft(deepWhen).issues.some(
      (i) => i.code === "WHEN_DEPTH_EXCEEDED",
    ),
  );

  // Accept valid combinator + predicate
  const validWhen = makeTwoNodeDraft();
  validWhen.nodes[1]!.whenJson = JSON.stringify({
    all: [
      {
        operator: "EQ",
        left: "{{tasks.prev_step.output.statusCode}}",
        right: 200,
      },
      {
        operator: "EXISTS",
        left: "{{tasks.prev_step.output.body}}",
      },
    ],
  });
  assert.equal(validateDesignerDraft(validWhen).valid, true);
});

test("validateDesignerDraft enforces config nesting depth, key count, and byte limits", () => {
  const deepDraft = makeTwoNodeDraft();
  deepDraft.nodes[1]!.config.rawConfigJson = JSON.stringify({
    a: { b: { c: { d: { e: { f: { g: { h: { i: 1 } } } } } } } },
  });
  assert.ok(
    validateDesignerDraft(deepDraft).issues.some(
      (i) => i.code === "CONFIG_DEPTH_EXCEEDED",
    ),
  );

  const manyKeysDraft = makeTwoNodeDraft();
  const obj: Record<string, number> = {};
  for (let i = 0; i < 65; i++) obj[`k${i}`] = i;
  manyKeysDraft.nodes[1]!.config.rawConfigJson = JSON.stringify(obj);
  assert.ok(
    validateDesignerDraft(manyKeysDraft).issues.some(
      (i) => i.code === "CONFIG_KEYS_EXCEEDED",
    ),
  );

  const largeDraft = makeTwoNodeDraft();
  largeDraft.nodes[1]!.config.rawConfigJson = JSON.stringify({
    operation: "UPPERCASE",
    value: "x".repeat(17_000),
  });
  assert.ok(
    validateDesignerDraft(largeDraft).issues.some(
      (i) => i.code === "CONFIG_BYTES_EXCEEDED",
    ),
  );
});

test("getUpstreamAncestors and getTaskOutputSchemaFields return accurate ancestor schemas", async () => {
  const { getTaskOutputSchemaFields, getUpstreamAncestors } =
    await dxHelpersPromise;
  const draft = makeTwoNodeDraft();
  assert.equal(getUpstreamAncestors(draft, "n1").length, 0);

  const n2Ancestors = getUpstreamAncestors(draft, "n2");
  assert.equal(n2Ancestors.length, 1);
  assert.equal(n2Ancestors[0]?.taskKey, "prev_step");
  assert.deepEqual(
    n2Ancestors[0]?.fields.map((f) => f.field),
    ["statusCode", "body", "json", "headers"],
  );

  assert.equal(getTaskOutputSchemaFields("NOOP").length, 0);
  assert.ok(
    getTaskOutputSchemaFields("TRANSFORM").some((f) => f.field === "result"),
  );
});

test("classifyTaskFailure categorizes backend error messages and provides safe guidance", async () => {
  const { classifyTaskFailure } = await dxHelpersPromise;
  assert.equal(classifyTaskFailure(null), null);
  assert.equal(
    classifyTaskFailure("SSRF policy violation: blocked private IP")?.category,
    "SSRF_POLICY",
  );
  assert.equal(
    classifyTaskFailure("Task references unavailable or unowned secret 'API_KEY'")
      ?.category,
    "SECRET_ERROR",
  );
  assert.equal(
    classifyTaskFailure("HTTP_CALL dataflow error: missing field")?.category,
    "DATAFLOW_ERROR",
  );
  assert.equal(
    classifyTaskFailure("HTTP_CALL timed out")?.category,
    "TIMEOUT",
  );
  assert.equal(
    classifyTaskFailure("HTTP_CALL network error: connection reset")?.category,
    "NETWORK_HTTP",
  );
  assert.equal(
    classifyTaskFailure("Unsupported TRANSFORM operation: BOGUS")?.category,
    "CONFIGURATION",
  );
  assert.equal(
    classifyTaskFailure("Simulated deterministic failure")?.category,
    "EXECUTION",
  );
});

test("all DX snippets pass validateDesignerDraft and buildSanitizedTaskConfigSnippet preserves placeholders", async () => {
  const {
    buildSanitizedTaskConfigSnippet,
    HTTP_CALL_SNIPPETS,
    TRANSFORM_SNIPPETS,
    WHEN_PREDICATE_SNIPPETS,
  } = await dxHelpersPromise;
  for (const httpPreset of HTTP_CALL_SNIPPETS) {
    const draft = makeTwoNodeDraft();
    draft.nodes[0]!.config = {
      method: httpPreset.method,
      url: httpPreset.url,
      headersJson: httpPreset.headersJson,
      bodyText: httpPreset.bodyText,
    };
    const report = validateDesignerDraft(draft);
    assert.equal(report.valid, true, `Preset ${httpPreset.id} failed`);

    const snippet = buildSanitizedTaskConfigSnippet(draft.nodes[0]!);
    assert.equal(snippet.taskKey, "prev_step");
    assert.equal(snippet.taskType, "HTTP_CALL");
  }

  for (const txPreset of TRANSFORM_SNIPPETS) {
    const draft = makeTwoNodeDraft();
    draft.nodes[1]!.config = { rawConfigJson: txPreset.rawConfigJson };
    assert.equal(
      validateDesignerDraft(draft).valid,
      true,
      `Transform preset ${txPreset.id} failed`,
    );
  }

  for (const whenPreset of WHEN_PREDICATE_SNIPPETS) {
    const draft = makeTwoNodeDraft();
    draft.nodes[1]!.whenJson = whenPreset.whenJson;
    assert.equal(
      validateDesignerDraft(draft).valid,
      true,
      `When preset ${whenPreset.id} failed`,
    );
  }
});

test("Audit remediation: buildSanitizedTaskConfigSnippet scrubs credentials while preserving {{secret:...}} refs, and UTF-8 byte limits handle multi-byte chars", async () => {
  const { buildSanitizedTaskConfigSnippet, classifyTaskFailure } =
    await dxHelpersPromise;

  const draft = makeTwoNodeDraft();
  draft.nodes[0]!.config = {
    method: "POST",
    url: "https://user:secretpass@api.example.com/v1/hook",
    headersJson: JSON.stringify({
      Authorization: "Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig",
      "X-Vault-Ref": "Bearer {{secret:API_INGEST_TOKEN}}",
    }),
    bodyText: "token=sk-live-123456",
  };
  const snippet = buildSanitizedTaskConfigSnippet(draft.nodes[0]!);
  const serialized = JSON.stringify(snippet);
  assert.equal(serialized.includes("secretpass"), false);
  assert.equal(serialized.includes("eyJhbGciOiJIUzI1NiJ9"), false);
  assert.equal(serialized.includes("{{secret:API_INGEST_TOKEN}}"), true);

  // HTTP 404 on /api/v1/secrets should not be misclassified as SECRET_ERROR
  assert.equal(
    classifyTaskFailure("HTTP_CALL failed with status 404 on /api/v1/secrets")
      ?.category,
    "NETWORK_HTTP",
  );

  // 4100 4-byte emoji chars = 8200 UTF-16 code units, 16400 UTF-8 bytes (> 16384)
  const unicodeDraft = makeTwoNodeDraft();
  unicodeDraft.nodes[1]!.config.rawConfigJson = JSON.stringify({
    operation: "UPPERCASE",
    value: "🚀".repeat(4100),
  });
  assert.ok(
    validateDesignerDraft(unicodeDraft).issues.some(
      (i) => i.code === "CONFIG_BYTES_EXCEEDED",
    ),
  );
});
