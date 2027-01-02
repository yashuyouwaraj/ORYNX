import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";

test("semantic memory status contract and panel include outboxProcessing", () => {
  const typesPath = path.resolve("src/types/memory.ts");
  const panelPath = path.resolve("src/components/memory/SemanticMemorySearchPanel.tsx");

  assert.equal(fs.existsSync(typesPath), true);
  assert.equal(fs.existsSync(panelPath), true);

  const types = fs.readFileSync(typesPath, "utf8");
  assert.match(types, /outboxPending:\s*number;/);
  assert.match(types, /outboxProcessing:\s*number;/);
  assert.match(types, /outboxFailed:\s*number;/);
  assert.match(types, /outboxCompleted:\s*number;/);

  const panel = fs.readFileSync(panelPath, "utf8");
  assert.match(panel, /status\.outboxPending/);
  assert.match(panel, /status\.outboxProcessing/);
  assert.match(panel, /status\.outboxFailed/);
  assert.match(panel, /status\.outboxCompleted/);
  assert.match(panel, /Live embedding provider deferred/);
});
