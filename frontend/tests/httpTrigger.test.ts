import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";

test("sync HTTP trigger types and API client exports exist", () => {
  const typesPath = path.resolve("src/types/httpTrigger.ts");
  const apiPath = path.resolve("src/services/api.ts");
  const panelPath = path.resolve("src/components/designer/HttpSyncTriggerPanel.tsx");
  const palettePath = path.resolve("src/components/designer/NodePalette.tsx");

  const types = fs.readFileSync(typesPath, "utf8");
  assert.match(types, /HttpTriggerMethod = "GET" \| "POST" \| "PUT" \| "PATCH"/);
  assert.match(types, /HttpTriggerAuthMode = "JWT" \| "API_KEY"/);

  const api = fs.readFileSync(apiPath, "utf8");
  for (const fn of [
    "getHttpSyncTriggers",
    "createHttpSyncTrigger",
    "updateHttpSyncTrigger",
    "setHttpSyncTriggerEnabled",
    "rotateHttpSyncTriggerKey",
    "deleteHttpSyncTrigger",
  ]) {
    assert.match(api, new RegExp(`export const ${fn}`), `missing ${fn}`);
  }
  assert.match(api, /\/api\/v1\/http-triggers/);

  const panel = fs.readFileSync(panelPath, "utf8");
  assert.match(panel, /Synchronous HTTP Triggers/);
  assert.match(panel, /X-Trigger-Key/);
  assert.match(panel, /responseTimeoutMs/);

  const palette = fs.readFileSync(palettePath, "utf8");
  assert.match(palette, /case "GOOGLE_CONNECTOR":/);
});
