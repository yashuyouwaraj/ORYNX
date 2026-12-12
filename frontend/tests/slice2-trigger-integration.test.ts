import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";

import { reconcileTriggerSelection } from "../src/lib/designer/triggerConfiguration.ts";

const panel = fs
  .readFileSync(
    path.resolve(import.meta.dirname, "../src/components/designer/TriggerConfigurationPanel.tsx"),
    "utf8",
  )
  .replace(/\r\n/g, "\n");
const designer = fs
  .readFileSync(
    path.resolve(import.meta.dirname, "../src/components/designer/WorkflowDesigner.tsx"),
    "utf8",
  )
  .replace(/\r\n/g, "\n");

function section(startMarker: string, endMarker: string): string {
  const start = panel.indexOf(startMarker);
  assert.ok(start >= 0, `missing marker: ${startMarker}`);
  const end = panel.indexOf(endMarker, start);
  assert.ok(end > start, `missing marker: ${endMarker}`);
  return panel.slice(start, end);
}

test("selection reconciliation keeps the chosen record and falls back to the first one", () => {
  const records = [{ id: 7 }, { id: 9 }];
  assert.deepEqual(reconcileTriggerSelection(records, 9), { id: 9 });
  assert.deepEqual(reconcileTriggerSelection(records, 7), { id: 7 });
  // The selected record disappeared (deleted elsewhere): fall back to the first one.
  assert.deepEqual(reconcileTriggerSelection(records, 42), { id: 7 });
  // Nothing selected yet: the first record is used.
  assert.deepEqual(reconcileTriggerSelection(records, null), { id: 7 });
  // No records left: the caller switches to a new draft.
  assert.equal(reconcileTriggerSelection([], 7), null);
});

test("the trigger summary is loaded on workflow selection, not only when the drawer opens", () => {
  const loadEffect = section("useEffect(() => {\n    if (!workflowId || loadedRequestKey === requestKey) return;", "}, [activateMode, loadedRequestKey, onSummaryChange, reconcileMode");
  assert.doesNotMatch(loadEffect, /!open/);
  assert.match(panel, /const requestKey = `\$\{workflowId \?\? "new"\}:\$\{openSession\}:\$\{reloadNonce\}`;/);
  // Opening the drawer starts a fresh read session (render-phase adjustment).
  assert.match(panel, /if \(open !== previousOpen\) \{/);
  assert.match(panel, /if \(open\) setOpenSession\(\(value\) => value \+ 1\);/);
  assert.match(panel, /const loading = Boolean\(workflowId && !triggers && refreshing\);/);
  // The panel is remounted per workflow, so a new workflow starts from a clean context.
  assert.match(designer, /<TriggerConfigurationPanel\n\s+key=\{workflowId \?\? "new"\}/);
  // The summary shown in the Designer strip belongs to the loaded workflow.
  assert.match(designer, /triggerSummaryState\.workflowId === workflowId/);
});

test("a refresh reconciles the selected record instead of resetting to the first one", () => {
  const reconcile = section("const reconcileMode = useCallback(", "  );\n\n  // The panel is remounted per workflow");
  assert.match(reconcile, /reconcileTriggerSelection\(records, selectedScheduleId\)/);
  assert.match(reconcile, /reconcileTriggerSelection\(records, selectedWebhookId\)/);
  assert.match(reconcile, /reconcileTriggerSelection\(records, selectedFormId\)/);
  // The reconciler is used by the load path when there is no unsaved draft.
  assert.match(panel, /reconcileMode\(data\);/);
  assert.match(panel, /!dirtyRef\.current/);
});

test("the one-time signing secret is cleared whenever its context changes", () => {
  const activateMode = section("const activateMode = useCallback(", "const reconcileMode = useCallback(");
  const selectRecord = section("const selectRecord = (id: number) => {", "const currentRecords =");
  const requestClose = section("const requestClose = useCallback(", "const requestLinkNavigation");
  const confirmNavigation = section("const confirmNavigation = () => {", "const requireToken");

  assert.match(activateMode, /setOneTimeSecret\(null\)/);
  assert.match(selectRecord, /setOneTimeSecret\(null\)/);
  assert.match(requestClose, /setOneTimeSecret\(null\)/);
  assert.match(confirmNavigation, /setOneTimeSecret\(null\)/);
  assert.match(panel, /const beginNew = \(\) => \{[\s\S]*?setOneTimeSecret\(null\);/);
  // A workflow change remounts the panel, so no secret can survive the switch.
  assert.match(designer, /key=\{workflowId \?\? "new"\}/);
  // The secret is still shown right after creation.
  assert.match(panel, /setOneTimeSecret\(created\.signingSecret \?\? null\);/);
});

test("deletes reuse the authoritative delete endpoints behind an explicit confirmation", () => {
  assert.match(panel, /await deleteSchedule\(confirmation\.id, token\);/);
  assert.match(panel, /await deleteWebhookTrigger\(confirmation\.id, token\);/);
  assert.match(panel, /await deleteFormTrigger\(confirmation\.id, token\);/);
  assert.match(panel, /setDeleteConfirmation\(\{ type, id, name \}\)/);
  assert.match(panel, /aria-labelledby="trigger-delete-title"/);
  assert.match(panel, /delivery history/);
  assert.match(panel, /submission history/);
  assert.match(panel, /schedule dispatch history is retained/);
  // A delete always reloads the authoritative list and clears the selection.
  assert.match(panel, /setReloadNonce\(\(value\) => value \+ 1\);/);
});

test("manual mode explains that other saved triggers stay active", () => {
  assert.doesNotMatch(panel, /The workflow starts only when you use Run/);
  assert.match(panel, /stays active independently of Run/);
  assert.match(panel, /immutable version selected in this Designer/);
});

test("a new pinned schedule defaults to the visible current workflow version", () => {
  const beginNew = section("const beginNew = () => {", "const selectRecord = (id: number) => {");
  assert.match(beginNew, /triggers\?\.currentVersion \?\? loadedVersion \?\? 1/);
  assert.match(panel, /const currentVersion = data\?\.currentVersion \?\? loadedVersion \?\? 1;/);
});

test("the Designer strip blocks a trigger-type switch while a draft is dirty", () => {
  assert.match(designer, /if \(triggerDirty && triggerMode !== opt\.id\)/);
  assert.match(
    designer,
    /Unsaved trigger changes: save or discard them in the trigger panel before switching trigger type\./,
  );
});
