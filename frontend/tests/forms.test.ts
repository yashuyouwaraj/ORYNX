import assert from "node:assert/strict";
import fs from "node:fs";
import * as nodeModule from "node:module";
import path from "node:path";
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

import {
  buildPublicFormPath,
  generateFormIdempotencyKey,
  isPublicFormPath,
  isValidSubmissionKey,
  validateCreateFormTriggerForm,
  validatePublicFormSubmission,
} from "../src/lib/forms/helpers.ts";
import {
  NAV_SECTIONS,
  PRIMARY_NAV_ITEMS,
  resolveRouteContext,
} from "../src/components/shell/navigation.ts";
import {
  getStoredAuthToken,
  setStoredAuthToken,
} from "../src/lib/auth/session.ts";

test("form helpers validate formKey, field schemas, and public URL paths", () => {
  assert.equal(buildPublicFormPath("contact-intake"), "/forms/public/contact-intake");
  assert.equal(buildPublicFormPath("  contact-intake  "), "/forms/public/contact-intake");
  assert.equal(buildPublicFormPath("  lead intake  "), "/forms/public/lead%20intake");
  assert.equal(isPublicFormPath("/forms/public/contact-intake"), true);
  assert.equal(isPublicFormPath("/forms"), false);
  assert.equal(isPublicFormPath("/forms/triggers"), false);
  assert.equal(isPublicFormPath("/forms/public"), false);
  assert.equal(isPublicFormPath("/forms/public/"), false);
  assert.equal(isPublicFormPath("/forms/public/   "), false);
  assert.equal(isPublicFormPath("/forms/public/contact-intake/"), false);
  assert.equal(isPublicFormPath("/forms/public/contact-intake/extra"), false);
  assert.equal(isPublicFormPath("/forms/public//contact-intake"), false);

  const key1 = generateFormIdempotencyKey();
  const key2 = generateFormIdempotencyKey();
  assert.notEqual(key1, key2);
  assert.ok(key1.length >= 10 && key1.length <= 96);
  assert.equal(isValidSubmissionKey(key1), true);

  const valid = validateCreateFormTriggerForm({
    workflowId: "42",
    formKey: "  Lead_Capture-01  ",
    name: "Lead Capture",
    description: "Public lead form",
    fields: [
      { name: "email", label: "Work Email", type: "email", required: true },
      {
        name: "plan",
        label: "Plan",
        type: "select",
        required: true,
        optionsText: "starter, pro, enterprise",
      },
    ],
  });
  assert.equal(valid.ok, true);
  if (valid.ok) {
    assert.equal(valid.payload.formKey, "lead_capture-01");
    assert.deepEqual(valid.payload.fields[1].options, [
      "starter",
      "pro",
      "enterprise",
    ]);
  }

  const dup = validateCreateFormTriggerForm({
    workflowId: "42",
    formKey: "bad-dup",
    name: "Dup",
    fields: [
      { name: "a", label: "A", type: "text", required: true },
      { name: "a", label: "B", type: "text", required: false },
    ],
  });
  assert.equal(dup.ok, false);
});

test("public form submission validation enforces required fields and types", () => {
  const fields = [
    { name: "email", label: "Work Email", type: "email" as const, required: true },
    { name: "seats", label: "Seats", type: "number" as const, required: true },
    { name: "agree", label: "Agree", type: "boolean" as const, required: false },
    {
      name: "tier",
      label: "Tier",
      type: "select" as const,
      required: true,
      options: ["basic", "pro"],
    },
  ];

  const bad = validatePublicFormSubmission(fields, {
    email: "not-an-email",
    seats: "abc",
    agree: false,
    tier: "pro",
  });
  assert.equal(bad.ok, false);
  if (!bad.ok) {
    assert.ok(bad.fieldErrors.email);
    assert.ok(bad.fieldErrors.seats);
  }

  const ok = validatePublicFormSubmission(fields, {
    email: "ops@orynx.io",
    seats: "12",
    agree: true,
    tier: "pro",
  });
  assert.equal(ok.ok, true);
  if (ok.ok) {
    assert.deepEqual(ok.payload, {
      email: "ops@orynx.io",
      seats: 12,
      agree: true,
      tier: "pro",
    });
  }
});

test("navigation and WorkflowDesigner expose Forms and Form Submission chip", () => {
  const formsNav = PRIMARY_NAV_ITEMS.find((item) => item.id === "forms");
  assert.ok(formsNav);
  assert.equal(formsNav.href, "/forms");

  const buildSection = NAV_SECTIONS.find((sec) => sec.id === "build");
  assert.ok(buildSection);
  assert.ok(buildSection.items.some((item) => item.id === "forms"));

  assert.deepEqual(resolveRouteContext("/forms"), {
    title: "Form Triggers",
    section: "Connectivity",
  });

  const designerSource = fs.readFileSync(
    path.resolve(import.meta.dirname, "../src/components/designer/WorkflowDesigner.tsx"),
    "utf8",
  );
  assert.match(designerSource, /id:\s*"FORM"/);
  assert.match(designerSource, /href="\/forms"/);
});

test("public form APIs never attach Authorization headers or clear stored session on error", async () => {
  const { getPublicFormMetadata, PublicFormApiError, submitPublicForm } =
    await import("../src/services/api.ts");
  const originalFetch = globalThis.fetch;
  const originalWindow = (globalThis as { window?: unknown }).window;
  const storage = new Map<string, string>();
  const mockLocalStorage = {
    getItem: (k: string) => storage.get(k) ?? null,
    setItem: (k: string, v: string) => storage.set(k, v),
    removeItem: (k: string) => storage.delete(k),
  };
  const originalLocalStorage = (globalThis as { localStorage?: unknown })
    .localStorage;

  (globalThis as { localStorage?: unknown }).localStorage = mockLocalStorage;
  (globalThis as { window?: unknown }).window = {
    localStorage: mockLocalStorage,
    dispatchEvent: () => true,
  };
  const fakePayload = Buffer.from(
    JSON.stringify({
      sub: "ops@orynx.io",
      userId: 1,
      exp: Math.floor(Date.now() / 1000) + 3600,
    }),
  ).toString("base64url");
  const validShapeToken = `eyJhbGciOiJSUzI1NiJ9.${fakePayload}.sig`;

  setStoredAuthToken(validShapeToken);

  const calls: Array<{ url: string; init?: RequestInit }> = [];
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(input), init });
    if (String(input).includes("/api/v1/forms/public/disabled-form")) {
      return new Response(
        JSON.stringify({ error: "Form trigger 'disabled-form' is disabled" }),
        { status: 409, headers: { "Content-Type": "application/json" } },
      );
    }
    if (String(input).includes("/api/v1/forms/submit/rate-limited")) {
      return new Response(JSON.stringify({ error: "Rate limit exceeded" }), {
        status: 429,
        headers: {
          "Content-Type": "application/json",
          "Retry-After": "15",
        },
      });
    }
    return new Response(
      JSON.stringify({
        formKey: "contact",
        submissionKey: "sub-1",
        status: "DISPATCHED",
        executionId: 99,
        duplicate: false,
      }),
      { status: 202, headers: { "Content-Type": "application/json" } },
    );
  }) as typeof fetch;

  try {
    await assert.rejects(
      () => getPublicFormMetadata("disabled-form"),
      (err: unknown) =>
        err instanceof PublicFormApiError && err.status === 409,
    );
    assert.equal(getStoredAuthToken(), validShapeToken);

    await assert.rejects(
      () => submitPublicForm("rate-limited", { email: "a@b.co" }, "sub-rl-1"),
      (err: unknown) =>
        err instanceof PublicFormApiError &&
        err.status === 429 &&
        err.retryAfterSeconds === 15,
    );
    assert.equal(getStoredAuthToken(), validShapeToken);

    const ok = await submitPublicForm("contact", { email: "a@b.co" }, "sub-1");
    assert.equal(ok.executionId, 99);
    assert.equal(ok.status, "DISPATCHED");

    for (const call of calls) {
      const headers = new Headers(call.init?.headers);
      assert.equal(headers.has("Authorization"), false);
    }
    const lastHeaders = new Headers(calls[calls.length - 1].init?.headers);
    assert.equal(lastHeaders.get("Idempotency-Key"), "sub-1");
  } finally {
    globalThis.fetch = originalFetch;
    if (originalLocalStorage === undefined) {
      delete (globalThis as { localStorage?: unknown }).localStorage;
    } else {
      (globalThis as { localStorage?: unknown }).localStorage =
        originalLocalStorage;
    }
    if (originalWindow === undefined) {
      delete (globalThis as { window?: unknown }).window;
    } else {
      (globalThis as { window?: unknown }).window = originalWindow;
    }
  }
});
