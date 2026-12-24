import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";

test("mission coordination panel and types expose real delegation, review, conflict, and workload visibility", () => {
  const panelPath = path.resolve(
    "src/components/agents/MissionCoordinationPanel.tsx",
  );
  const typesPath = path.resolve("src/types/missionCoordination.ts");

  assert.equal(fs.existsSync(panelPath), true);
  assert.equal(fs.existsSync(typesPath), true);

  const panel = fs.readFileSync(panelPath, "utf8");
  assert.match(panel, /Organization Coordination/);
  assert.match(panel, /Agent Workload/);
  assert.match(panel, /Delegations \(/);
  assert.match(panel, /Peer Reviews \(/);
  assert.match(panel, /Conflicts &amp; Escalations \(/);
  assert.match(panel, /Coordinator Decisions \(/);
  assert.match(panel, /wsState === "connected"/);

  const types = fs.readFileSync(typesPath, "utf8");
  assert.match(types, /DelegationRecord/);
  assert.match(types, /PeerReviewResult/);
  assert.match(types, /ConflictResolutionDecision/);
  assert.match(types, /CoordinatorAssessment/);
  assert.match(types, /authorizesSensitiveOperations: boolean/);

  assert.match(panel, /Loading persisted delegations\.\.\./);
  assert.match(panel, /No persisted delegations for this execution yet\./);
  assert.match(panel, /delegationsError/);

  const orgPanel = fs.readFileSync(
    path.resolve("src/components/agents/MissionOrganizationPanel.tsx"),
    "utf8",
  );
  assert.match(orgPanel, /listMissionDelegations/);
  assert.match(orgPanel, /selectedExecutionId/);
  assert.match(orgPanel, /delegationRefreshSeq/);
  assert.match(orgPanel, /if \(!cancelled\)/);
  assert.doesNotMatch(orgPanel, /delegations=\{\[\]\}/);
});
