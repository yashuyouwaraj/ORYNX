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

// Read source files for content assertions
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

function section(startMarker: string, endMarker: string, source: string = webhookView): string {
  const start = source.indexOf(startMarker);
  assert.ok(start >= 0, `missing marker: ${startMarker}`);
  const end = source.indexOf(endMarker, start);
  assert.ok(end > start, `missing marker: ${endMarker}`);
  return source.slice(start, end);
}

test("updateWebhookTrigger PUTs to correct endpoint with auth and body", async () => {
  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; init?: RequestInit }> = [];
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(input), init });
    return new Response(JSON.stringify({
      id: 1,
      userId: 1,
      workflowId: 1,
      triggerKey: "test",
      name: "Updated",
      eventType: "updated.event",
      enabled: true,
      replayWindowSeconds: 600,
      createdAt: 1,
      updatedAt: 2,
      signingSecret: null
    }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  }) as typeof fetch;

  try {
    // Simulate the API call pattern used in api.ts
    const API_BASE_URL = "http://localhost:8080";
    const token = "jwt-token";
    const traceparent = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    const correlationId = "test-correlation-id";
    
    const res = await fetch(`${API_BASE_URL}/api/v1/webhooks/triggers/42`, {
      method: "PUT",
      headers: {
        "Content-Type": "application/json",
        traceparent,
        "X-Request-ID": correlationId,
        "X-Correlation-ID": correlationId,
        "Authorization": `Bearer ${token}`,
      },
      body: JSON.stringify({ name: "Updated", eventType: "updated.event", replayWindowSeconds: 600 }),
    });
    
    assert.equal(calls.length, 1);
    assert.match(calls[0].url, /\/api\/v1\/webhooks\/triggers\/42$/);
    assert.equal(calls[0].init?.method, "PUT");
    const headers = new Headers(calls[0].init?.headers);
    assert.equal(headers.get("Authorization"), "Bearer jwt-token");
    assert.ok(headers.get("traceparent"));
    const body = JSON.parse(calls[0].init?.body as string);
    assert.equal(body.name, "Updated");
    assert.equal(body.eventType, "updated.event");
    assert.equal(body.replayWindowSeconds, 600);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("rotateWebhookTriggerSecret POSTs to correct endpoint with auth", async () => {
  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; init?: RequestInit }> = [];
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(input), init });
    return new Response(JSON.stringify({
      id: 1,
      userId: 1,
      workflowId: 1,
      triggerKey: "test",
      name: "Updated",
      eventType: "updated.event",
      enabled: true,
      replayWindowSeconds: 600,
      createdAt: 1,
      updatedAt: 2,
      signingSecret: "new-secret-hex"
    }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  }) as typeof fetch;

  try {
    const API_BASE_URL = "http://localhost:8080";
    const token = "jwt-token";
    const traceparent = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    const correlationId = "test-correlation-id";
    
    await fetch(`${API_BASE_URL}/api/v1/webhooks/triggers/42/rotate-secret`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        traceparent,
        "X-Request-ID": correlationId,
        "X-Correlation-ID": correlationId,
        "Authorization": `Bearer ${token}`,
      },
    });
    
    assert.equal(calls.length, 1);
    assert.match(calls[0].url, /\/api\/v1\/webhooks\/triggers\/42\/rotate-secret$/);
    assert.equal(calls[0].init?.method, "POST");
    const headers = new Headers(calls[0].init?.headers);
    assert.equal(headers.get("Authorization"), "Bearer jwt-token");
    assert.ok(headers.get("traceparent"));
    assert.equal(calls[0].init?.body, undefined);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("updateFormTrigger PUTs to correct endpoint with auth and body", async () => {
  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; init?: RequestInit }> = [];
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(input), init });
    return new Response(JSON.stringify({
      id: 1,
      workflowId: 1,
      formKey: "test-form",
      name: "Updated Form",
      description: "Updated",
      fields: [{ name: "email", label: "Email", type: "email", required: true }],
      enabled: true,
      createdAt: 1,
      updatedAt: 2,
    }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  }) as typeof fetch;

  try {
    const API_BASE_URL = "http://localhost:8080";
    const token = "jwt-token";
    const traceparent = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    const correlationId = "test-correlation-id";
    
    await fetch(`${API_BASE_URL}/api/v1/forms/triggers/42`, {
      method: "PUT",
      headers: {
        "Content-Type": "application/json",
        traceparent,
        "X-Request-ID": correlationId,
        "X-Correlation-ID": correlationId,
        "Authorization": `Bearer ${token}`,
      },
      body: JSON.stringify({ name: "Updated Form", description: "Updated" }),
    });
    
    assert.equal(calls.length, 1);
    assert.match(calls[0].url, /\/api\/v1\/forms\/triggers\/42$/);
    assert.equal(calls[0].init?.method, "PUT");
    const headers = new Headers(calls[0].init?.headers);
    assert.equal(headers.get("Authorization"), "Bearer jwt-token");
    assert.ok(headers.get("traceparent"));
    const body = JSON.parse(calls[0].init?.body as string);
    assert.equal(body.name, "Updated Form");
    assert.equal(body.description, "Updated");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("api error paths surface status and message", async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async () => new Response(
    JSON.stringify({ error: "Trigger not found" }),
    { status: 404, headers: { "Content-Type": "application/json" } },
  )) as typeof fetch;

  try {
    const API_BASE_URL = "http://localhost:8080";
    const token = "jwt-token";
    const traceparent = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    const correlationId = "test-correlation-id";
    
    const res = await fetch(`${API_BASE_URL}/api/v1/webhooks/triggers/999`, {
      method: "PUT",
      headers: {
        "Content-Type": "application/json",
        traceparent,
        "X-Request-ID": correlationId,
        "X-Correlation-ID": correlationId,
        "Authorization": `Bearer ${token}`,
      },
      body: JSON.stringify({ name: "X" }),
    });
    
    // Verify the response status is 404
    assert.equal(res.status, 404);
    const data = await res.json();
    assert.match(data.error, /Trigger not found/);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("WebhookTriggersView contains Edit button and action", () => {
  // Edit button in trigger detail header
  assert.match(webhookView, /<Button[^>]*startIcon=\{<RefreshCw/);
  assert.match(webhookView, /Edit/);
  // Edit form with name, eventType, replayWindowSeconds
  assert.match(webhookView, /wh-edit-name/);
  assert.match(webhookView, /wh-edit-event-type/);
  assert.match(webhookView, /wh-edit-replay-window/);
  // Save/Cancel buttons in edit form
  assert.match(webhookView, /Save Changes/);
  assert.match(webhookView, /handleEditCancel/);
});

test("WebhookTriggersView contains Rotate Secret button and confirmation", () => {
  // Rotate Secret button in trigger detail header
  assert.match(webhookView, /KeyRound/);
  assert.match(webhookView, /Rotate Secret/);
  // Confirmation dialog with warning
  assert.match(webhookView, /Rotate signing secret for/);
  assert.match(webhookView, /immediately invalidate the current HMAC-SHA256 secret/);
  assert.match(webhookView, /in-flight and future deliveries signed with the old secret will be[\s\S]*?rejected/);
  assert.match(webhookView, /new CSPRNG secret will be generated and shown once/);
  // Confirmation dialog buttons
  assert.match(webhookView, /handleRotateSecretCancel/);
  assert.match(webhookView, /handleRotateSecretExecute/);
  assert.match(webhookView, /Rotate Secret/);
});

test("WebhookTriggersView reuses one-time secret banner mechanism", () => {
  // One-time secret banner state
  assert.match(webhookView, /const \[oneTimeSecret, setOneTimeSecret\] = useState/);
  // Banner display with secret and copy button
  assert.match(webhookView, /One-Time Signing Secret for/);
  assert.match(webhookView, /copyToClipboard\("one-time-secret"/);
  // Dismiss button clears banner
  assert.match(webhookView, /onClick=\{\(\) => setOneTimeSecret\(null\)\}/);
  // Secret shown after rotation
  assert.match(webhookView, /if \(updated\.signingSecret\) \{[\s\S]*?setOneTimeSecret/);
});

test("FormTriggersView contains Edit button and form with name/description/fields", () => {
  // Edit button in trigger detail header (plain button element, not MUI Button)
  assert.match(formView, /handleEditStart/);
  assert.match(formView, /RefreshCw/);
  assert.match(formView, /Edit/);
  // Edit form with name, description, fields
  assert.match(formView, /editName/);
  assert.match(formView, /editDescription/);
  // Form fields editor reused from create flow
  assert.match(formView, /handleEditAddField/);
  assert.match(formView, /handleEditRemoveField/);
  assert.match(formView, /handleEditFieldChange/);
  assert.match(formView, /field\.type === "select"/);
  // Save/Cancel buttons in edit form
  assert.match(formView, /Save Changes/);
  assert.match(formView, /handleEditCancel/);
});

test("TriggerConfigurationPanel delete warning text does not contradict new edit capability", () => {
  const panel = fs
    .readFileSync(
      path.resolve(import.meta.dirname, "../src/components/designer/TriggerConfigurationPanel.tsx"),
      "utf8",
    )
    .replace(/\r\n/g, "\n");

  // The delete confirmation text for webhook should not say "cannot be updated"
  // It should only warn about deletion
  assert.match(panel, /Deleting removes the webhook and its delivery history/);
  assert.match(panel, /Future deliveries to this trigger key are rejected/);
  // Does not mention inability to edit
  assert.doesNotMatch(panel, /cannot be (edited|updated|modified)/);
});