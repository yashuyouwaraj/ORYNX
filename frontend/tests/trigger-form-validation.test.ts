import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";

import {
  createScheduleTriggerForm,
  validateScheduleTriggerFields,
  validateScheduleTriggerForm,
} from "../src/lib/designer/triggerConfiguration.ts";
import {
  validateCreateFormTriggerFields,
  validateCreateFormTriggerForm,
} from "../src/lib/forms/helpers.ts";
import {
  validateCreateWebhookTriggerFields,
  validateCreateWebhookTriggerForm,
} from "../src/lib/webhooks/helpers.ts";

const panel = fs.readFileSync(
  path.resolve(import.meta.dirname, "../src/components/designer/TriggerConfigurationPanel.tsx"),
  "utf8",
);

test("schedule field validation maps every editable error without changing the legacy result", () => {
  const input = {
    ...createScheduleTriggerForm(7, 3, "UTC"),
    name: "",
    cronExpression: "bad",
    timezone: "Mars/Olympus",
    versionPolicy: "PINNED_VERSION" as const,
    pinnedVersionInput: "0",
  };
  const result = validateScheduleTriggerFields(input);
  assert.equal(result.ok, false);
  if (!result.ok) {
    assert.equal(result.error, "Schedule name is required (max 255 characters).");
    assert.deepEqual(result.fieldErrors, {
      name: "Schedule name is required (max 255 characters).",
      cronExpression: "Enter a 5-field Unix or 6-field Spring cron expression (max 128 characters).",
      timezone: "Enter a valid IANA timezone, such as UTC or Asia/Kolkata.",
      pinnedVersion: "Pinned workflow version must be a positive integer.",
    });
  }
  assert.deepEqual(validateScheduleTriggerForm(input), {
    ok: false,
    error: "Schedule name is required (max 255 characters).",
  });
});

test("webhook field validation maps keys, names, events, secrets, and replay windows", () => {
  const input = {
    workflowId: "7",
    triggerKey: "INVALID KEY",
    name: "",
    eventType: "!",
    signingSecret: "short",
    replayWindowSeconds: "5",
  };
  const result = validateCreateWebhookTriggerFields(input);
  assert.equal(result.ok, false);
  if (!result.ok) {
    assert.deepEqual(result.fieldErrors, {
      triggerKey: "Trigger key must be 3-64 lowercase characters (a-z, 0-9, '-', '_'), starting with alphanumeric.",
      name: "Name is required (max 120 characters).",
      eventType: "Event type must be 2-64 characters matching ^[a-z0-9][a-z0-9._-]{1,63}$.",
      signingSecret: "Custom signing secret must be between 16 and 256 characters (or leave blank to auto-generate).",
      replayWindowSeconds: "Replay window must be an integer between 30 and 3600 seconds.",
    });
    assert.equal(result.error, result.fieldErrors.triggerKey);
  }
  assert.deepEqual(validateCreateWebhookTriggerForm(input), {
    ok: false,
    error: "Trigger key must be 3-64 lowercase characters (a-z, 0-9, '-', '_'), starting with alphanumeric.",
  });
});

test("webhook field validation matches the orchestrator trigger key, event type and secret rules", () => {
  // The orchestrator accepts ^[a-z0-9][a-z0-9_-]{2,63}$ for trigger keys (no dot).
  const dotted = validateCreateWebhookTriggerFields({
    workflowId: "7",
    triggerKey: "my.trigger",
    name: "Dotted key",
    eventType: "push",
  });
  assert.equal(dotted.ok, false);
  if (!dotted.ok) {
    assert.equal(
      dotted.fieldErrors.triggerKey,
      "Trigger key must be 3-64 lowercase characters (a-z, 0-9, '-', '_'), starting with alphanumeric.",
    );
  }

  // Event types are lower-cased before validation, like WebhookSecurityValidator.
  const upper = validateCreateWebhookTriggerFields({
    workflowId: "7",
    triggerKey: "GitHub-Deploy",
    name: "Upper event",
    eventType: "GitHub.Push",
  });
  assert.equal(upper.ok, true);
  if (upper.ok) {
    assert.equal(upper.payload.triggerKey, "github-deploy");
    assert.equal(upper.payload.eventType, "github.push");
  }

  // Secrets are limited to 16..256 characters by the orchestrator.
  const tooLong = validateCreateWebhookTriggerFields({
    workflowId: "7",
    triggerKey: "valid-key",
    name: "Long secret",
    eventType: "push",
    signingSecret: "x".repeat(257),
  });
  assert.equal(tooLong.ok, false);
  if (!tooLong.ok) {
    assert.equal(
      tooLong.fieldErrors.signingSecret,
      "Custom signing secret must be between 16 and 256 characters (or leave blank to auto-generate).",
    );
  }

  // The orchestrator also rejects whitespace and control characters in secrets.
  const spaced = validateCreateWebhookTriggerFields({
    workflowId: "7",
    triggerKey: "valid-key",
    name: "Spaced secret",
    eventType: "push",
    signingSecret: "abcdefghij klmnop",
  });
  assert.equal(spaced.ok, false);
  if (!spaced.ok) {
    assert.equal(
      spaced.fieldErrors.signingSecret,
      "Custom signing secret must not contain whitespace or control characters.",
    );
  }
});

test("schedule cron validation mirrors the orchestrator normalization limits", () => {
  // A 5-field expression is normalized by prepending "0 ", so the normalized
  // length must stay within 128 characters as well.
  const allowed = `*/5 * * * ${"*".repeat(116)}`;
  assert.equal(allowed.trim().length, 126);
  const allowedResult = validateScheduleTriggerFields({
    ...createScheduleTriggerForm(7, 3, "UTC"),
    cronExpression: allowed,
  });
  assert.equal(allowedResult.ok, true);

  const rejected = `*/5 * * * ${"*".repeat(118)}`;
  assert.equal(rejected.trim().length, 128);
  const rejectedResult = validateScheduleTriggerFields({
    ...createScheduleTriggerForm(7, 3, "UTC"),
    cronExpression: rejected,
  });
  assert.equal(rejectedResult.ok, false);
  if (!rejectedResult.ok) {
    assert.equal(
      rejectedResult.fieldErrors.cronExpression,
      "Enter a 5-field Unix or 6-field Spring cron expression (max 128 characters).",
    );
  }
});

test("form field validation uses stable nested keys and preserves the first legacy error", () => {
  const input = {
    workflowId: "7",
    formKey: "BAD KEY",
    name: "",
    description: "x".repeat(501),
    fields: [
      { name: "1bad", label: "", type: "bogus", required: false },
      { name: "plan", label: "Plan", type: "select", required: true, optionsText: "" },
    ],
  };
  const result = validateCreateFormTriggerFields(input);
  assert.equal(result.ok, false);
  if (!result.ok) {
    assert.deepEqual(result.fieldErrors, {
      formKey: "Form key must be 3-64 lowercase characters (a-z, 0-9, '-', '_'), starting with alphanumeric.",
      name: "Name is required (max 120 characters).",
      description: "Description must not exceed 500 characters.",
      "fields.0.name": "Invalid field name \"1bad\". Start with a letter and use letters, digits, ., _, or -.",
      "fields.0.label": "Field \"1bad\" label must be 1-120 characters.",
      "fields.0.type": "Unsupported field type \"bogus\" for \"1bad\".",
      "fields.1.options": "Select field \"plan\" must include 1-50 comma-separated options.",
    });
    assert.equal(result.error, result.fieldErrors.formKey);
  }
  assert.deepEqual(validateCreateFormTriggerForm(input), {
    ok: false,
    error: "Form key must be 3-64 lowercase characters (a-z, 0-9, '-', '_'), starting with alphanumeric.",
  });

  const duplicate = validateCreateFormTriggerFields({
    workflowId: "7",
    formKey: "valid-key",
    name: "Valid name",
    fields: [
      { name: "email", label: "Email", type: "email", required: true },
      { name: "email", label: "Other email", type: "email", required: false },
    ],
  });
  assert.equal(duplicate.ok, false);
  if (!duplicate.ok) {
    assert.equal(duplicate.fieldErrors["fields.1.name"], "Duplicate field name \"email\".");
  }
});

test("same-tab links use dirty confirmation then router push while public forms open a new tab", () => {
  const linkHandlerStart = panel.indexOf("const requestLinkNavigation");
  const confirmHandlerStart = panel.indexOf("const confirmNavigation");
  const linkHandler = panel.slice(linkHandlerStart, confirmHandlerStart);
  const confirmHandler = panel.slice(confirmHandlerStart, panel.indexOf("const requireToken"));

  assert.ok(linkHandlerStart >= 0);
  assert.match(panel, /const router = useRouter\(\);/);
  assert.match(linkHandler, /event\.preventDefault\(\);/);
  assert.match(linkHandler, /setPendingNavigation\(\{ kind: "link", href \}\)/);
  assert.match(linkHandler, /else router\.push\(href\);/);
  assert.ok(confirmHandler.indexOf("resetCurrentDraft();") < confirmHandler.indexOf("router.push(pending.href)"));
  assert.match(confirmHandler, /pending\?\.kind === "link"\) router\.push\(pending\.href\)/);
  assert.equal((panel.match(/onClick=\{\(event\) => requestLinkNavigation\(event,/g) ?? []).length, 2);
  assert.match(panel, /Discard unsaved trigger changes\?/);
  assert.match(panel, /beforeunload/);

  const publicLinkStart = panel.indexOf("<Link href={buildPublicFormPath(selectedForm.formKey)}");
  const publicLink = panel.slice(publicLinkStart, panel.indexOf("</Link>", publicLinkStart));
  assert.ok(publicLinkStart >= 0);
  assert.match(publicLink, /target="_blank"/);
  assert.match(publicLink, /rel="noopener noreferrer"/);
  assert.doesNotMatch(publicLink, /requestLinkNavigation/);
});

test("editable areas are forms with focused error summaries and associated inline errors", () => {
  assert.equal((panel.match(/<form\r?\n/g) ?? []).length, 3);
  assert.equal((panel.match(/onSubmit=\{\(event\) => \{/g) ?? []).length, 3);
  assert.equal((panel.match(/type="submit"/g) ?? []).length, 3);
  assert.equal((panel.match(/<fieldset disabled=\{readOnly\}/g) ?? []).length, 3);
  assert.match(panel, /ref=\{errorSummaryRef\}/);
  assert.match(panel, /role="alert"/);
  assert.match(panel, /tabIndex=\{-1\}/);
  assert.match(panel, /errorSummaryRef\.current\?\.focus\(\)/);
  assert.match(panel, /onClick=\{\(\) => focusTriggerField\(field\)\}/);
  assert.match(panel, /id=\{triggerFieldErrorId\(field\)\}/);
  assert.ok((panel.match(/aria-invalid=\{/g) ?? []).length >= 15);
  assert.ok((panel.match(/aria-describedby=\{/g) ?? []).length >= 15);
  assert.match(panel, /clearValidationField\(nameKey\)/);
  assert.match(panel, /feedbackError &&/);
});
