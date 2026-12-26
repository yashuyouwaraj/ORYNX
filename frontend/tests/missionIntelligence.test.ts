import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";

test("mission intelligence panel and types distinguish assessment, proposal, and approval gates", () => {
  const panelPath = path.resolve(
    "src/components/agents/MissionIntelligencePanel.tsx",
  );
  const typesPath = path.resolve("src/types/missionIntelligence.ts");

  assert.equal(fs.existsSync(panelPath), true);
  assert.equal(fs.existsSync(typesPath), true);

  const panel = fs.readFileSync(panelPath, "utf8");
  assert.match(panel, /Mission Intelligence/);
  assert.match(panel, /Recommendations \(/);
  assert.match(panel, /requiresApproval/);
  assert.match(panel, /Evaluating mission intelligence context/);
  assert.match(panel, /No intelligence assessment available/);

  const types = fs.readFileSync(typesPath, "utf8");
  assert.match(types, /REVISE_PLAN/);
  assert.match(types, /ESCALATE_HUMAN/);
  assert.match(types, /authorizesSensitiveOperations: boolean/);
  assert.match(types, /ProposedAdaptivePlanResponse/);

  const orgPanel = fs.readFileSync(
    path.resolve("src/components/agents/MissionOrganizationPanel.tsx"),
    "utf8",
  );
  assert.match(orgPanel, /<MissionIntelligencePanel/);
  assert.match(orgPanel, /assessMissionIntelligence/);
  assert.match(orgPanel, /proposeAdaptiveMissionPlan/);
  assert.match(orgPanel, /handleProposeRevision/);
  assert.match(orgPanel, /intelError/);
  assert.match(orgPanel, /intelLoading/);
  assert.match(panel, /Propose Revision/);
});
