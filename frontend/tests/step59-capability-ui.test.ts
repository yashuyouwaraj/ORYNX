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
    if (
      specifier.startsWith("./") &&
      !specifier.endsWith(".ts") &&
      context &&
      typeof context === "object" &&
      "parentURL" in context
    ) {
      const parentUrl = (context as { parentURL?: string }).parentURL;
      if (parentUrl && parentUrl.startsWith("file://")) {
        const target = path.resolve(
          path.dirname(fileURLToPath(parentUrl)),
          `${specifier}.ts`,
        );
        return { shortCircuit: true, url: pathToFileURL(target).href };
      }
    }
    return nextResolve(specifier, context);
  },
});

import {
  CAPABILITY_EXECUTION_TYPES,
  isAdminRole,
  MAX_CAPABILITY_DESCRIPTION_LENGTH,
  MAX_DEPRECATION_REASON_LENGTH,
  MAX_METADATA_BYTES,
  MAX_SCHEMA_BYTES,
  normalizeCategoryFilter,
  pickLatestActiveCapability,
  validateDeprecateCapabilityReason,
  validateRegisterCapabilityForm,
} from "../src/lib/capabilities/helpers.ts";
import { validateDesignerDraft } from "../src/lib/designer/validation.ts";
import type { DesignerDraft } from "../src/lib/designer/types.ts";
import type { Capability } from "../src/types/capability.ts";

const sampleCapabilities: Capability[] = [
  {
    id: 1,
    capabilityKey: "http.request",
    version: "1.2.0",
    displayName: "HTTP Request",
    category: "INTEGRATION",
    executionType: "HTTP_CALL",
    status: "ACTIVE",
    createdAt: 1000,
    updatedAt: 1000,
  },
  {
    id: 2,
    capabilityKey: "http.request",
    version: "1.10.0",
    displayName: "HTTP Request v1.10",
    category: "INTEGRATION",
    executionType: "HTTP_CALL",
    status: "DEPRECATED",
    deprecatedReason: "Use 1.2.0",
    deprecatedAt: 2000,
    createdAt: 1500,
    updatedAt: 2000,
  },
];

test("isAdminRole and validateRegisterCapabilityForm enforce capability contract", () => {
  assert.equal(isAdminRole("ADMIN"), true);
  assert.equal(isAdminRole("ROLE_ADMIN"), true);
  assert.equal(isAdminRole("USER"), false);
  assert.equal(isAdminRole(null), false);

  assert.equal(
    validateRegisterCapabilityForm({
      capabilityKey: "ab",
      version: "1.0.0",
      displayName: "Short",
      category: "INTEGRATION",
      executionType: "HTTP_CALL",
    }),
    "Capability key must be 3-64 chars (lowercase letters, digits, ., _, -).",
  );

  assert.equal(
    validateRegisterCapabilityForm({
      capabilityKey: "http.request",
      version: "1.0.0",
      displayName: "HTTP",
      category: "INTEGRATION",
      executionType: "HTTP_CALL",
      inputSchemaJson: '{"token":"{{secret:API_KEY}}"}',
    }),
    "Input schema must not contain {{secret:...}} syntax.",
  );

  assert.equal(
    validateRegisterCapabilityForm({
      capabilityKey: "http.request",
      version: "1.0.0",
      displayName: "HTTP",
      category: "INTEGRATION",
      executionType: "HTTP_CALL",
      inputSchemaJson: '{"type":"object"}',
    }),
    null,
  );
});

test("pickLatestActiveCapability skips DEPRECATED versions", () => {
  const latest = pickLatestActiveCapability(sampleCapabilities, "http.request");
  assert.equal(latest?.version, "1.2.0");
});

test("validateDesignerDraft validates capability references when catalog is provided and stays backward compatible when omitted", () => {
  const baseDraft: DesignerDraft = {
    name: "Cap Workflow",
    goal: "Test capability validation",
    edges: [],
    nodes: [
      {
        id: "n1",
        taskKey: "fetch",
        name: "Fetch",
        taskType: "HTTP_CALL",
        position: { x: 0, y: 0 },
        joinPolicy: "ALL_SUCCESS",
        timeoutMs: 10000,
        maxRetries: 1,
        retryPolicy: {},
        config: {
          method: "GET",
          url: "https://example.com/api",
          capabilityKey: "http.request",
          capabilityVersion: "1.2.0",
        },
        whenJson: "",
      },
    ],
  };

  // Valid active binding
  const validReport = validateDesignerDraft(baseDraft, {
    capabilities: sampleCapabilities,
  });
  assert.equal(validReport.valid, true);
  assert.equal(validReport.warningCount, 0);

  // Deprecated capability -> warning
  const depDraft: DesignerDraft = {
    ...baseDraft,
    nodes: [
      {
        ...baseDraft.nodes[0]!,
        config: { ...baseDraft.nodes[0]!.config, capabilityVersion: "1.10.0" },
      },
    ],
  };
  const depReport = validateDesignerDraft(depDraft, {
    capabilities: sampleCapabilities,
  });
  assert.equal(depReport.valid, true);
  assert.ok(depReport.issues.some((i) => i.code === "DEPRECATED_CAPABILITY"));

  // Incompatible taskType -> error
  const badTypeDraft: DesignerDraft = {
    ...baseDraft,
    nodes: [
      {
        ...baseDraft.nodes[0]!,
        taskType: "ECHO",
        config: { capabilityKey: "http.request", capabilityVersion: "1.2.0" },
      },
    ],
  };
  const badTypeReport = validateDesignerDraft(badTypeDraft, {
    capabilities: sampleCapabilities,
  });
  assert.equal(badTypeReport.valid, false);
  assert.ok(
    badTypeReport.issues.some((i) => i.code === "INCOMPATIBLE_CAPABILITY_TYPE"),
  );

  // Unknown capability -> warning
  const unknownDraft: DesignerDraft = {
    ...baseDraft,
    nodes: [
      {
        ...baseDraft.nodes[0]!,
        config: {
          ...baseDraft.nodes[0]!.config,
          capabilityKey: "missing.cap",
        },
      },
    ],
  };
  const unknownReport = validateDesignerDraft(unknownDraft, {
    capabilities: sampleCapabilities,
  });
  assert.ok(
    unknownReport.issues.some((i) => i.code === "UNKNOWN_CAPABILITY"),
  );

  // Omitted capabilities -> backward compatible
  const omittedReport = validateDesignerDraft(unknownDraft);
  assert.equal(omittedReport.valid, true);
  assert.equal(omittedReport.warningCount, 0);
});

test("capability API client sends list, get, register, and deprecate requests with auth and correlation headers", async () => {
  const {
    deprecateCapability,
    getCapabilitiesPage,
    getCapabilityLatest,
    registerCapability,
  } = await import("../src/services/api.ts");

  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; method?: string; auth?: string }> = [];

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const headers = (init?.headers ?? {}) as Record<string, string>;
    calls.push({
      url,
      method: init?.method ?? "GET",
      auth: headers["Authorization"],
    });
    if (url.includes("/deprecate")) {
      return new Response(JSON.stringify(sampleCapabilities[1]), { status: 200 });
    }
    if (init?.method === "POST") {
      return new Response(JSON.stringify(sampleCapabilities[0]), { status: 201 });
    }
    if (url.includes("/api/v1/capabilities?")) {
      return new Response(
        JSON.stringify({ content: sampleCapabilities, totalElements: 2, totalPages: 1 }),
        { status: 200 },
      );
    }
    return new Response(JSON.stringify(sampleCapabilities[0]), { status: 200 });
  }) as typeof fetch;

  try {
    const page = await getCapabilitiesPage({ status: "ACTIVE", q: "http" }, "jwt-1");
    assert.equal(page.content.length, 2);

    const latest = await getCapabilityLatest("http.request", "jwt-1");
    assert.equal(latest.capabilityKey, "http.request");

    await registerCapability(
      {
        capabilityKey: "http.request",
        version: "1.2.0",
        displayName: "HTTP Request",
        category: "INTEGRATION",
        executionType: "HTTP_CALL",
      },
      "jwt-admin",
    );

    await deprecateCapability(
      "http.request",
      "1.2.0",
      { reason: "Replaced" },
      "jwt-admin",
    );

    assert.equal(calls.length, 4);
    assert.ok(calls[0]?.url.includes("status=ACTIVE"));
    assert.ok(calls[0]?.url.includes("q=http"));
    assert.equal(calls[2]?.auth, "Bearer jwt-admin");
    assert.equal(calls[3]?.method, "POST");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("capability form and filter helpers enforce bounds, depth, reason, and HUMAN_WAIT support", () => {
  assert.ok(CAPABILITY_EXECUTION_TYPES.includes("HUMAN_WAIT"));

  // Category filter normalization prevents premature 400 requests while typing
  assert.deepEqual(normalizeCategoryFilter("  "), { value: undefined, error: null });
  assert.deepEqual(normalizeCategoryFilter(" integration "), {
    value: "INTEGRATION",
    error: null,
  });
  assert.equal(normalizeCategoryFilter("i").value, undefined);
  assert.ok(normalizeCategoryFilter("i").error?.includes("2-40"));
  assert.ok(normalizeCategoryFilter("bad-token").error?.includes("2-40"));

  // Deprecation reason bounds
  assert.equal(
    validateDeprecateCapabilityReason("   "),
    "Deprecation reason is required.",
  );
  assert.equal(
    validateDeprecateCapabilityReason("x".repeat(MAX_DEPRECATION_REASON_LENGTH + 1)),
    `Deprecation reason must not exceed ${MAX_DEPRECATION_REASON_LENGTH} characters.`,
  );
  assert.equal(validateDeprecateCapabilityReason("Superseded by v2.0.0"), null);

  // Description max length
  assert.equal(
    validateRegisterCapabilityForm({
      capabilityKey: "approval.gate",
      version: "1.0.0",
      displayName: "Approval Gate",
      description: "d".repeat(MAX_CAPABILITY_DESCRIPTION_LENGTH + 1),
      category: "WORKFLOW",
      executionType: "HUMAN_WAIT",
    }),
    `Description must not exceed ${MAX_CAPABILITY_DESCRIPTION_LENGTH} characters.`,
  );

  // Metadata size bound
  const oversizedMetadata = JSON.stringify({
    blob: "a".repeat(MAX_METADATA_BYTES),
  });
  assert.equal(
    validateRegisterCapabilityForm({
      capabilityKey: "approval.gate",
      version: "1.0.0",
      displayName: "Approval Gate",
      category: "WORKFLOW",
      executionType: "HUMAN_WAIT",
      metadataJson: oversizedMetadata,
    }),
    `Metadata exceeds maximum size of ${MAX_METADATA_BYTES} bytes.`,
  );

  // Schema size bound (> 32 KB)
  const oversizedSchema = JSON.stringify({
    blob: "s".repeat(MAX_SCHEMA_BYTES),
  });
  assert.equal(
    validateRegisterCapabilityForm({
      capabilityKey: "approval.gate",
      version: "1.0.0",
      displayName: "Approval Gate",
      category: "WORKFLOW",
      executionType: "HUMAN_WAIT",
      inputSchemaJson: oversizedSchema,
    }),
    `Input schema exceeds maximum size of ${MAX_SCHEMA_BYTES} bytes.`,
  );

  // JSON nesting depth boundary (depth 8 passes, depth 9 fails)
  const maxAllowedDepthSchema = JSON.stringify({
    a: { b: { c: { d: { e: { f: { g: 1 } } } } } },
  });
  assert.equal(
    validateRegisterCapabilityForm({
      capabilityKey: "approval.gate",
      version: "1.0.0",
      displayName: "Approval Gate",
      category: "WORKFLOW",
      executionType: "HUMAN_WAIT",
      inputSchemaJson: maxAllowedDepthSchema,
    }),
    null,
  );

  const deepSchema = JSON.stringify({
    a: { b: { c: { d: { e: { f: { g: { h: { i: 1 } } } } } } } },
  });
  assert.equal(
    validateRegisterCapabilityForm({
      capabilityKey: "approval.gate",
      version: "1.0.0",
      displayName: "Approval Gate",
      category: "WORKFLOW",
      executionType: "HUMAN_WAIT",
      inputSchemaJson: deepSchema,
    }),
    "Input schema exceeds maximum nesting depth of 8.",
  );

  // Valid HUMAN_WAIT capability with metadata passes
  assert.equal(
    validateRegisterCapabilityForm({
      capabilityKey: "approval.gate",
      version: "1.0.0",
      displayName: "Approval Gate",
      description: "Pauses workflow for human approval.",
      category: "WORKFLOW",
      executionType: "HUMAN_WAIT",
      inputSchemaJson: '{"type":"object","properties":{"prompt":{"type":"string"}}}',
      outputSchemaJson: '{"type":"object"}',
      metadataJson: '{"owner":"platform"}',
    }),
    null,
  );
});
