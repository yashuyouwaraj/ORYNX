import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";

test("enterprise admin panel and types cover org, policy, usage, audit, and forbidden state", () => {
  const panelPath = path.resolve(
    "src/components/agents/EnterpriseAdminPanel.tsx",
  );
  const typesPath = path.resolve("src/types/enterprise.ts");

  assert.equal(fs.existsSync(panelPath), true);
  assert.equal(fs.existsSync(typesPath), true);

  const panel = fs.readFileSync(panelPath, "utf8");
  assert.match(panel, /Enterprise Administration/);
  assert.match(panel, /Insufficient organization permissions/);
  assert.match(panel, /Daily Budget:/);
  assert.match(panel, /Enterprise Audit/);
  assert.match(panel, /costIsEstimatedOnly/);

  const types = fs.readFileSync(typesPath, "utf8");
  assert.match(types, /ORGANIZATION_OWNER/);
  assert.match(types, /SECURITY_ADMIN/);
  assert.match(types, /AUDITOR/);
  assert.match(types, /SUSPENDED/);
});
