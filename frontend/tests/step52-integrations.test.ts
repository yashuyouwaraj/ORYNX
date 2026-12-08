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
  INTEGRATION_AVAILABILITIES,
  INTEGRATION_CAPABILITIES,
  INTEGRATION_CATEGORIES,
  INTERNAL_INFRASTRUCTURE_NOTES,
} from "../src/data/integrationsCatalog.ts";
import {
  filterIntegrations,
  isOperationalAvailability,
  summarizeIntegrationCatalog,
} from "../src/utils/integrationHelpers.ts";

test("INTEGRATION_CAPABILITIES catalog has unique IDs, valid metadata, and zero hardcoded credentials", () => {
  assert.ok(INTEGRATION_CAPABILITIES.length >= 10);
  const seenIds = new Set<string>();
  const categorySet = new Set<string>(INTEGRATION_CATEGORIES);
  const availabilitySet = new Set<string>(INTEGRATION_AVAILABILITIES);

  for (const item of INTEGRATION_CAPABILITIES) {
    assert.equal(seenIds.has(item.id), false, `Duplicate id: ${item.id}`);
    seenIds.add(item.id);
    assert.ok(categorySet.has(item.category), `Invalid category: ${item.category}`);
    assert.ok(
      availabilitySet.has(item.availability),
      `Invalid availability: ${item.availability}`,
    );
    assert.ok(item.description.trim().length > 0);
    assert.ok(item.limitations.length > 0, `${item.id} must disclose limitations`);

    if (item.exampleConfig) {
      // Only operational capabilities may present executable task config examples
      assert.equal(
        isOperationalAvailability(item.availability),
        true,
        `Non-operational item ${item.id} must not expose executable exampleConfig`,
      );
      const serialized = JSON.stringify(item.exampleConfig.payload);
      assert.equal(serialized.includes("sk_live"), false);
      assert.equal(serialized.includes("ghp_"), false);
      assert.equal(serialized.includes("Bearer {{secret:"), true);
    }
  }
});

test("catalog accurately distinguishes operational HTTP/Secrets, inbound webhooks, honest planned connectors, and internal infra", () => {
  const http = INTEGRATION_CAPABILITIES.find((i) => i.id === "outbound-http-rest");
  const webhookOut = INTEGRATION_CAPABILITIES.find((i) => i.id === "outbound-webhooks");
  const webhookIn = INTEGRATION_CAPABILITIES.find((i) => i.id === "inbound-webhooks");
  const secrets = INTEGRATION_CAPABILITIES.find((i) => i.id === "tenant-secrets-vault");
  const github = INTEGRATION_CAPABILITIES.find((i) => i.id === "github-connector");
  const gmail = INTEGRATION_CAPABILITIES.find((i) => i.id === "gmail-connector");
  const excel = INTEGRATION_CAPABILITIES.find((i) => i.id === "excel-connector");
  const sheets = INTEGRATION_CAPABILITIES.find((i) => i.id === "google-sheets-connector");

  assert.equal(http?.availability, "Available");
  assert.equal(http?.taskType, "HTTP_CALL");
  assert.equal(webhookOut?.availability, "Supported via HTTP");
  assert.equal(webhookIn?.availability, "Available");
  assert.equal(secrets?.availability, "Configurable");
  assert.equal(github?.availability, "Planned");
  assert.equal(gmail?.availability, "Planned");
  assert.equal(gmail?.exampleConfig, undefined);
  assert.equal(excel?.availability, "Planned");
  assert.equal(excel?.exampleConfig, undefined);
  assert.equal(sheets?.availability, "Planned");
  assert.equal(sheets?.exampleConfig, undefined);

  assert.ok(INTERNAL_INFRASTRUCTURE_NOTES.length >= 4);
  for (const infra of INTERNAL_INFRASTRUCTURE_NOTES) {
    assert.equal(infra.externalIntegration, false);
  }
});

test("filterIntegrations and summarizeIntegrationCatalog filter and count deterministically", () => {
  const summary = summarizeIntegrationCatalog(INTEGRATION_CAPABILITIES);
  assert.equal(summary.total, INTEGRATION_CAPABILITIES.length);
  assert.equal(
    summary.operational + summary.planned + summary.notImplemented,
    summary.total,
  );
  assert.equal(summary.operational, 4);
  assert.equal(summary.notImplemented, 0);

  const webhooks = filterIntegrations(
    INTEGRATION_CAPABILITIES,
    "",
    "Webhooks",
    "ALL",
  );
  assert.equal(webhooks.length, 2);

  const availableOnly = filterIntegrations(
    INTEGRATION_CAPABILITIES,
    "",
    "ALL",
    "Available",
  );
  assert.equal(availableOnly.length, 2);
  assert.ok(availableOnly.some((i) => i.id === "outbound-http-rest"));
  assert.ok(availableOnly.some((i) => i.id === "inbound-webhooks"));

  const searchSsrf = filterIntegrations(
    INTEGRATION_CAPABILITIES,
    "ssrf",
    "ALL",
    "ALL",
  );
  assert.ok(searchSsrf.some((i) => i.id === "outbound-http-rest"));

  const empty = filterIntegrations(
    INTEGRATION_CAPABILITIES,
    "nonexistent-connector-999",
    "ALL",
    "ALL",
  );
  assert.equal(empty.length, 0);
});

test("navigation exposes /integrations and getTenantSecrets sends correlation headers without secret values", async () => {
  assert.ok(PRIMARY_NAV_ITEMS.some((item) => item.href === "/integrations"));
  assert.deepEqual(resolveRouteContext("/integrations"), {
    title: "Integrations",
    section: "Connectivity",
  });

  const { getTenantSecrets } = await import("../src/services/api.ts");
  const originalFetch = globalThis.fetch;

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const headers = (init?.headers ?? {}) as Record<string, string>;
    assert.ok(url.endsWith("/api/v1/secrets"));
    assert.equal(headers["Authorization"], "Bearer test-jwt");
    assert.ok(headers["traceparent"]);
    assert.ok(headers["X-Correlation-ID"]);
    return new Response(
      JSON.stringify([
        {
          id: 1,
          secretKey: "API_INGEST_TOKEN",
          createdAt: "2026-12-01T10:00:00Z",
          updatedAt: "2026-12-01T10:00:00Z",
        },
      ]),
      { status: 200 },
    );
  }) as typeof fetch;

  try {
    const list = await getTenantSecrets("test-jwt");
    assert.equal(list.length, 1);
    assert.equal(list[0]?.secretKey, "API_INGEST_TOKEN");
    assert.equal(
      Object.prototype.hasOwnProperty.call(list[0], "secretValue"),
      false,
    );
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("Audit remediation: filterIntegrations handles trimming, case-insensitivity, combined filters, and availability classification", () => {
  assert.equal(isOperationalAvailability("Available"), true);
  assert.equal(isOperationalAvailability("Configurable"), true);
  assert.equal(isOperationalAvailability("Supported via HTTP"), true);
  assert.equal(isOperationalAvailability("Planned"), false);
  assert.equal(isOperationalAvailability("Not implemented"), false);

  const combined = filterIntegrations(
    INTEGRATION_CAPABILITIES,
    "  WEBHOOK  ",
    "Webhooks",
    "Supported via HTTP",
  );
  assert.equal(combined.length, 1);
  assert.equal(combined[0]?.id, "outbound-webhooks");

  const none = filterIntegrations(
    INTEGRATION_CAPABILITIES,
    "github",
    "Webhooks",
    "ALL",
  );
  assert.equal(none.length, 0);
});

test("Audit remediation: getTenantSecrets preserves 401 and 403 status codes on auth/permission failures", async () => {
  const { getTenantSecrets } = await import("../src/services/api.ts");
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
        () => getTenantSecrets("expired-jwt"),
        (err: unknown) => extractHttpStatus(err) === status,
      );
    } finally {
      globalThis.fetch = originalFetch;
    }
  }
});
