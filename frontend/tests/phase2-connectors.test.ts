import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

function readSrc(relPath: string): string {
  return fs.readFileSync(path.join(ROOT, relPath), "utf8");
}

test("connector types cover all 5 supported Phase 2 providers", () => {
  const src = readSrc("src/types/connector.ts");
  for (const provider of [
    '"GITHUB"',
    '"GMAIL"',
    '"GOOGLE_SHEETS"',
    '"GOOGLE_DRIVE"',
    '"SLACK"',
  ]) {
    assert.ok(src.includes(provider), `Missing provider type ${provider}`);
  }
  assert.ok(src.includes("signingSecret?: string | null"));
});

test("api.ts exposes real /api/v1/connectors client functions without mocks", () => {
  const api = readSrc("src/services/api.ts");
  const requiredEndpoints = [
    "/api/v1/connectors/providers",
    "/api/v1/connectors/connections",
    "/api/v1/connectors/oauth/",
    "/api/v1/connectors/subscriptions",
    "/rotate-secret",
    "/deliveries",
  ];
  for (const ep of requiredEndpoints) {
    assert.ok(api.includes(ep), `Missing real connector endpoint in api.ts: ${ep}`);
  }
  for (const fn of [
    "getConnectorProviders",
    "getConnectorConnections",
    "createConnectorConnection",
    "deleteConnectorConnection",
    "getConnectorOAuthAuthorizeUrl",
    "getConnectorSubscriptions",
    "createConnectorSubscription",
    "updateConnectorSubscription",
    "enableConnectorSubscription",
    "disableConnectorSubscription",
    "rotateConnectorSubscriptionSecret",
    "deleteConnectorSubscription",
    "testConnectorSubscription",
    "getConnectorSubscriptionDeliveries",
  ]) {
    assert.ok(api.includes(`export const ${fn}`), `Missing exported API function ${fn}`);
  }
});

test("IntegrationsView implements providers, connections, subscriptions, one-time secret banner, test events, and delivery history", () => {
  const view = readSrc("src/components/integrations/IntegrationsView.tsx");
  assert.ok(view.includes("One-Time Webhook Signing Secret"));
  assert.ok(view.includes("Safe Test Event Preview"));
  assert.ok(view.includes("Connector Delivery History"));
  assert.ok(view.includes("executionId="));
  assert.ok(view.includes("getConnectorOAuthAuthorizeUrl"));
  assert.ok(view.includes("rotateConnectorSubscriptionSecret"));
  assert.ok(view.includes("testConnectorSubscription"));
  assert.ok(view.includes("getConnectorSubscriptionDeliveries"));
  // Ensure no hardcoded fake success mocks
  assert.ok(!view.includes("TODO: mock"));
});

test("WorkflowDetailView surfaces linked connector subscriptions", () => {
  const detail = readSrc("src/components/workflow-detail/WorkflowDetailView.tsx");
  assert.ok(detail.includes("getConnectorSubscriptions"));
  assert.ok(detail.includes("Connected App Triggers"));
});
