import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import * as nodeModule from "node:module";
import test from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";

const registerHooks = (
  nodeModule as unknown as {
    registerHooks?: (hooks: {
      resolve: (
        specifier: string,
        context: unknown,
        nextResolve: (specifier: string, context: unknown) => unknown,
      ) => unknown;
    }) => void;
  }
).registerHooks;

registerHooks?.({
  resolve(specifier, context, nextResolve) {
    if (specifier.startsWith("@/")) {
      const target = path.resolve(
        path.dirname(fileURLToPath(import.meta.url)),
        "..",
        "src",
        `${specifier.slice(2)}.ts`,
      );
      return { shortCircuit: true, url: pathToFileURL(target).href };
    }
    return nextResolve(specifier, context);
  },
});

const webhookView = fs
  .readFileSync(
    path.resolve(import.meta.dirname, "../src/components/webhooks/WebhookTriggersView.tsx"),
    "utf8",
  )
  .replace(/\r\n/g, "\n");

const formView = fs
  .readFileSync(
    path.resolve(import.meta.dirname, "../src/components/forms/FormTriggersView.tsx"),
    "utf8",
  )
  .replace(/\r\n/g, "\n");

test("webhook view contains simulation warning text", () => {
  assert.ok(webhookView.includes("Test only — no workflow execution will be created."));
});

test("webhook view contains test panel controls", () => {
  assert.ok(webhookView.includes("Test Trigger (simulation)"));
  assert.ok(webhookView.includes("Run Test"));
  assert.ok(webhookView.includes("testPayload"));
});

test("form view contains simulation warning text", () => {
  assert.ok(formView.includes("Test only — no workflow execution will be created."));
});

test("form view contains test panel controls", () => {
  assert.ok(formView.includes("Test Trigger (simulation)"));
  assert.ok(formView.includes("handleTestForm") || formView.includes("testFormTrigger"));
  assert.ok(formView.includes("Run Test"));
});
