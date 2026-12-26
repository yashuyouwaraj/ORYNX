import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";

test("ai kernel panel and types expose routing, provider status, and governance indicators", () => {
  const panelPath = path.resolve("src/components/agents/AiKernelPanel.tsx");
  const typesPath = path.resolve("src/types/aiKernel.ts");

  assert.equal(fs.existsSync(panelPath), true);
  assert.equal(fs.existsSync(typesPath), true);

  const panel = fs.readFileSync(panelPath, "utf8");
  assert.match(panel, /AI Kernel/);
  assert.match(panel, /selectedModelId/);
  assert.match(panel, /resolvedPolicy/);
  assert.match(panel, /providerStatus/);
  assert.match(panel, /FALLBACK/);
  assert.match(panel, /Approval Required/);

  const types = fs.readFileSync(typesPath, "utf8");
  assert.match(types, /UNCONFIGURED/);
  assert.match(types, /LONG_CONTEXT/);
  assert.match(types, /authorizesSensitiveOperations: boolean/);
});
