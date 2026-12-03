import assert from "node:assert/strict";
import test from "node:test";

import {
  validateCreateAgentForm,
  validateUpdateAgentForm,
} from "../src/lib/agents/helpers.ts";
import {
  formatMemoryValuePreview,
  isDottedMemoryKey,
  validateUpsertMemoryForm,
} from "../src/lib/memory/helpers.ts";
import {
  PRIMARY_NAV_ITEMS,
  resolveRouteContext,
} from "../src/components/shell/navigation.ts";

test("Step 68 navigation registers /agents and /memory routes cleanly", () => {
  const agentItem = PRIMARY_NAV_ITEMS.find((i) => i.id === "agents");
  const memoryItem = PRIMARY_NAV_ITEMS.find((i) => i.id === "memory");
  assert.ok(agentItem, "Expected agents nav item");
  assert.ok(memoryItem, "Expected memory nav item");
  assert.equal(agentItem.href, "/agents");
  assert.equal(memoryItem.href, "/memory");

  assert.deepEqual(resolveRouteContext("/agents"), {
    title: "Agent Registry",
    section: "Multi-Agent",
  });
  assert.deepEqual(resolveRouteContext("/memory"), {
    title: "Memory Explorer",
    section: "Multi-Agent",
  });
});

test("Agent Registry form validation accepts valid input and normalizes capabilities", () => {
  const res = validateCreateAgentForm({
    agentKey: "  research-agent_1 ",
    displayName: "Research Analyst",
    role: "RESEARCHER",
    allowedCapabilitiesText: "cap.http, cap.transform, cap.http",
    metadataText: '{"team": "platform", "tier": 1}',
  });
  assert.equal(res.ok, true);
  if (res.ok) {
    assert.equal(res.payload.agentKey, "research-agent_1");
    assert.deepEqual(res.payload.allowedCapabilities, [
      "cap.http",
      "cap.transform",
    ]);
    assert.deepEqual(res.payload.metadata, { team: "platform", tier: 1 });
  }
});

test("Agent Registry form validation rejects invalid keys, secret placeholders, and sensitive metadata keys", () => {
  assert.equal(
    validateCreateAgentForm({
      agentKey: "a",
      displayName: "Too Short",
      role: "ROLE",
    }).ok,
    false,
  );

  assert.equal(
    validateCreateAgentForm({
      agentKey: "agent-ok",
      displayName: "Bad {{secret:API_KEY}}",
      role: "ROLE",
    }).ok,
    false,
  );

  assert.equal(
    validateCreateAgentForm({
      agentKey: "agent-ok",
      displayName: "Ok",
      role: "ROLE",
      metadataText: '{"endpoints": [{"apiKey": "raw-secret"}]}',
    }).ok,
    false,
  );

  const upd = validateUpdateAgentForm({
    displayName: "Updated",
    role: "REVIEWER",
    status: "DISABLED",
    allowedCapabilitiesText: "",
    metadataText: '{"ok": true}',
  });
  assert.equal(upd.ok, true);
  if (upd.ok) {
    assert.equal(upd.payload.status, "DISABLED");
    assert.deepEqual(upd.payload.allowedCapabilities, []);
  }
});

test("Memory Explorer form validation handles scopes, CAS version, TTL, and secret rejection", () => {
  // ORG defaults scopeKey to "default"
  const okOrg = validateUpsertMemoryForm({
    scope: "ORG",
    scopeKey: "",
    memoryKey: "env",
    valueText: '{"region": "eu-central-1", "retries": 3}',
    tagsText: "infra, prod, infra",
    ttlSeconds: "3600",
    expectedVersion: "0",
  });
  assert.equal(okOrg.ok, true);
  if (okOrg.ok) {
    assert.equal(okOrg.payload.scopeKey, "default");
    assert.deepEqual(okOrg.payload.tags, ["infra", "prod"]);
    assert.equal(okOrg.payload.ttlSeconds, 3600);
    assert.equal(okOrg.payload.expectedVersion, 0);
  }

  // WORKFLOW requires numeric scopeKey
  assert.equal(
    validateUpsertMemoryForm({
      scope: "WORKFLOW",
      scopeKey: "not-a-number",
      memoryKey: "env",
      valueText: '{"a": 1}',
    }).ok,
    false,
  );

  // Sensitive keys (prefixed/hyphenated) and raw credentials rejected
  for (const badJson of [
    '{"x-api-key": "raw"}',
    '{"db_password": "raw"}',
    '{"note": "{{secret:PROD_KEY}}"}',
    '{"auth": "Bearer abcdef123456"}',
    '{"dsn": "https://svc:pass@db.local:5432/app"}',
  ]) {
    const res = validateUpsertMemoryForm({
      scope: "ORG",
      scopeKey: "default",
      memoryKey: "bad",
      valueText: badJson,
    });
    assert.equal(res.ok, false, `Expected rejection for ${badJson}`);
  }

  assert.equal(isDottedMemoryKey("deploy.region"), true);
  assert.equal(isDottedMemoryKey("env"), false);
  assert.ok(formatMemoryValuePreview({ a: 1 }).includes('"a": 1'));
});
