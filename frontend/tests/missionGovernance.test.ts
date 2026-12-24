import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";

test("mission governance panel and lifecycle types exist with server-confirmed controls", () => {
  const panelPath = path.resolve(
    "src/components/agents/MissionGovernancePanel.tsx",
  );
  const typesPath = path.resolve("src/types/missionLifecycle.ts");

  assert.equal(fs.existsSync(panelPath), true);
  assert.equal(fs.existsSync(typesPath), true);

  const panel = fs.readFileSync(panelPath, "utf8");
  assert.match(panel, /Governance:/);
  assert.match(panel, /allowedTransitions\.includes\("PAUSED"\)/);
  assert.match(panel, /allowedTransitions\.includes\("CANCELLED"\)/);
  assert.match(panel, /Audit Timeline/);
  assert.match(panel, /Approve v/);

  const types = fs.readFileSync(typesPath, "utf8");
  assert.match(types, /AWAITING_APPROVAL/);
  assert.match(types, /EXPIRED/);
  assert.match(types, /planHash/);
});
