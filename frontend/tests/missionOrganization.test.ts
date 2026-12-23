import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";

test("mission organization panel, materialize API, and live WS wiring exist", () => {
  const panelPath = path.resolve(
    "src/components/agents/MissionOrganizationPanel.tsx",
  );
  const typesPath = path.resolve("src/types/missionOrg.ts");
  const apiPath = path.resolve("src/services/api.ts");
  const registryPath = path.resolve(
    "src/components/agents/AgentRegistryView.tsx",
  );

  assert.equal(fs.existsSync(panelPath), true);
  assert.equal(fs.existsSync(typesPath), true);

  const apiContent = fs.readFileSync(apiPath, "utf8");
  assert.match(apiContent, /\/api\/v1\/agents\/missions\/plan/);
  assert.match(apiContent, /\/api\/v1\/agents\/missions\/provision/);
  assert.match(apiContent, /\/api\/v1\/agents\/missions\/materialize/);

  const panelContent = fs.readFileSync(panelPath, "utf8");
  assert.match(panelContent, /Dynamic Mission Organization/);
  assert.match(panelContent, /AI Planner/);
  assert.match(panelContent, /Create Executable Workflow/);
  assert.match(panelContent, /connectWebSocket/);
  assert.match(panelContent, /PLANNED/);
  assert.match(panelContent, /APPROVAL_REQUIRED/);
  assert.match(panelContent, /HITL:/);
  assert.match(panelContent, /Loop-Safe Agent Handoffs/);
  assert.match(panelContent, /Completion Criteria/);

  const registryContent = fs.readFileSync(registryPath, "utf8");
  assert.match(registryContent, /MissionOrganizationPanel/);
});
