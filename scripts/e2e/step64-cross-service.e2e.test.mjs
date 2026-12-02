/**
 * OrynX Step 64 — Automated Cross-Service E2E Regression Suite
 *
 * Uses Node's built-in test runner (`node:test`) with zero external dependencies.
 *
 * Required environment variables:
 *   ORYNX_E2E_GATEWAY_URL      Base URL of api-gateway (e.g. http://localhost:8080)
 *   ORYNX_E2E_FRONTEND_URL     Base URL of frontend    (e.g. http://localhost:3000)
 *
 * Safety guardrails (matching scripts/smoke/smoke-test.sh):
 *   ORYNX_E2E_ALLOW_LOCALHOST  Must be set to "true" when targeting localhost / 127.0.0.1 / ::1
 *                              to avoid accidentally mutating a developer's local stack.
 *
 * Optional environment variables:
 *   ORYNX_E2E_POLL_TIMEOUT_MS  Async polling timeout in ms (default: 30000)
 *
 * Security hygiene:
 *   - Uses a unique disposable test user and ephemeral random password per run.
 *   - Never logs passwords, JWTs, or webhook signing secrets.
 *   - Revokes the disposable JWT via /api/v1/users/logout in after() cleanup.
 *
 * Run example (against local Docker Compose stack):
 *   ORYNX_E2E_GATEWAY_URL=http://localhost:8080 \
 *   ORYNX_E2E_FRONTEND_URL=http://localhost:3000 \
 *   ORYNX_E2E_ALLOW_LOCALHOST=true \
 *   node --test scripts/e2e/step64-cross-service.e2e.test.mjs
 */

import { describe, it, before, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";

const GATEWAY_URL = (process.env.ORYNX_E2E_GATEWAY_URL ?? "").replace(/\/+$/, "");
const FRONTEND_URL = (process.env.ORYNX_E2E_FRONTEND_URL ?? "").replace(/\/+$/, "");
const ALLOW_LOCALHOST = (process.env.ORYNX_E2E_ALLOW_LOCALHOST ?? "").toLowerCase() === "true";
const POLL_TIMEOUT_MS = Number.parseInt(process.env.ORYNX_E2E_POLL_TIMEOUT_MS ?? "30000", 10);

function isLocalhostUrl(urlStr) {
  try {
    const { hostname } = new URL(urlStr);
    return hostname === "localhost" || hostname === "127.0.0.1" || hostname === "::1" || hostname === "[::1]";
  } catch {
    return false;
  }
}

function validateConfig() {
  if (!GATEWAY_URL) {
    throw new Error(
      "ORYNX_E2E_GATEWAY_URL is required (e.g. http://localhost:8080). No implicit default is used."
    );
  }
  if (!FRONTEND_URL) {
    throw new Error(
      "ORYNX_E2E_FRONTEND_URL is required (e.g. http://localhost:3000). No implicit default is used."
    );
  }
  if ((isLocalhostUrl(GATEWAY_URL) || isLocalhostUrl(FRONTEND_URL)) && !ALLOW_LOCALHOST) {
    throw new Error(
      `Refusing to run mutating E2E tests against localhost (${GATEWAY_URL}, ${FRONTEND_URL}) ` +
        "without ORYNX_E2E_ALLOW_LOCALHOST=true."
    );
  }
  if (!Number.isFinite(POLL_TIMEOUT_MS) || POLL_TIMEOUT_MS < 1000) {
    throw new Error("ORYNX_E2E_POLL_TIMEOUT_MS must be an integer >= 1000.");
  }
}

async function pollUntil(fn, timeoutMs = POLL_TIMEOUT_MS, intervalMs = 500, label = "condition") {
  const deadline = Date.now() + timeoutMs;
  let lastObservation = null;
  while (Date.now() < deadline) {
    const res = await fn();
    if (res && res.done) {
      return res.value;
    }
    if (res && "observed" in res) {
      lastObservation = res.observed;
    }
    await new Promise((resolve) => setTimeout(resolve, intervalMs));
  }
  const detail = lastObservation !== null ? ` (last observed: ${lastObservation})` : "";
  throw new Error(`Polling timed out after ${timeoutMs}ms waiting for ${label}${detail}`);
}

function assertRateLimitHeaders(response, contextLabel) {
  const limitHeader = response.headers.get("x-ratelimit-limit");
  const remainingHeader = response.headers.get("x-ratelimit-remaining");
  assert.notEqual(limitHeader, null, `${contextLabel}: missing X-RateLimit-Limit header`);
  assert.notEqual(remainingHeader, null, `${contextLabel}: missing X-RateLimit-Remaining header`);

  const limit = Number.parseInt(limitHeader, 10);
  const remaining = Number.parseInt(remainingHeader, 10);
  assert.ok(Number.isFinite(limit) && limit > 0, `${contextLabel}: invalid X-RateLimit-Limit (${limitHeader})`);
  assert.ok(
    Number.isFinite(remaining) && remaining >= 0 && remaining <= limit,
    `${contextLabel}: invalid X-RateLimit-Remaining (${remainingHeader} vs limit ${limitHeader})`
  );
}

describe("OrynX Cross-Service E2E Regression Suite (Step 64)", () => {
  const runId = `${Date.now()}-${crypto.randomBytes(4).toString("hex")}`;
  const testEmail = `e2e-step64-${runId}@orynx.local`;
  const testPassword = `E2e!${crypto.randomBytes(12).toString("base64url")}9A`;

  let authToken = null;
  let authHeaders = null;

  before(async () => {
    validateConfig();

    // Verify gateway readiness before running mutating checks.
    const readinessRes = await fetch(`${GATEWAY_URL}/actuator/health/readiness`);
    assert.equal(
      readinessRes.status,
      200,
      `Gateway readiness probe failed (${readinessRes.status}). Ensure docker compose stack is running.`
    );

    // Register disposable test user (must never echo bcrypt hash).
    const regRes = await fetch(`${GATEWAY_URL}/api/v1/users/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ email: testEmail, password: testPassword }),
    });
    assert.ok(
      regRes.status === 200 || regRes.status === 201,
      `User registration expected 200/201, got ${regRes.status}`
    );
    const regText = await regRes.text();
    assert.ok(!regText.includes("$2a$"), "Registration response leaked bcrypt password hash");

    // Login and obtain disposable JWT.
    const loginRes = await fetch(`${GATEWAY_URL}/api/v1/users/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ email: testEmail, password: testPassword }),
    });
    assert.equal(loginRes.status, 200, `Login expected 200, got ${loginRes.status}`);
    const loginBody = await loginRes.json();
    assert.equal(typeof loginBody.data, "string", "Login response missing JWT token");
    assert.ok(loginBody.data.length > 20, "Login returned unexpectedly short JWT token");

    authToken = loginBody.data;
    authHeaders = {
      Authorization: `Bearer ${authToken}`,
      "Content-Type": "application/json",
    };
  });

  after(async () => {
    // Best-effort revocation of disposable JWT so test session does not remain active.
    if (authToken) {
      try {
        await fetch(`${GATEWAY_URL}/api/v1/users/logout`, {
          method: "POST",
          headers: { Authorization: `Bearer ${authToken}` },
        });
      } catch {
        // Ignore cleanup network errors
      }
      authToken = null;
      authHeaders = null;
    }
  });

  it("1. Auth + Capability Registry + gateway rate-limit headers", async () => {
    const capListRes = await fetch(`${GATEWAY_URL}/api/v1/capabilities`, {
      headers: authHeaders,
    });
    assert.equal(capListRes.status, 200, `GET /api/v1/capabilities expected 200, got ${capListRes.status}`);
    assertRateLimitHeaders(capListRes, "GET /api/v1/capabilities");

    const capCreateRes = await fetch(`${GATEWAY_URL}/api/v1/capabilities`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({
        capabilityKey: `e2e.cap.${runId}`,
        version: "1.0.0",
        displayName: "E2E Unauthorized Cap",
        category: "HTTP",
        executionType: "HTTP_CALL",
      }),
    });
    assert.equal(
      capCreateRes.status,
      403,
      `POST /api/v1/capabilities as USER expected 403, got ${capCreateRes.status}`
    );
  });

  it("2. Webhook trigger creation, HMAC-SHA256 ingress, rate limiting, and duplicate delivery handling", async () => {
    const wfRes = await fetch(`${GATEWAY_URL}/api/v1/workflows`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({
        name: `Step64 Webhook WF ${runId}`,
        goal: "Verify webhook trigger creation and HMAC ingress",
        tasks: [{ taskKey: "step1", name: "Step 1", taskType: "NOOP" }],
      }),
    });
    assert.ok(wfRes.status === 200 || wfRes.status === 201, `Create webhook WF expected 200/201, got ${wfRes.status}`);
    const wf = await wfRes.json();

    const triggerKey = `e2e-hook-${crypto.randomBytes(4).toString("hex")}`;
    const trigCreateRes = await fetch(`${GATEWAY_URL}/api/v1/webhooks/triggers`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({
        workflowId: wf.id,
        triggerKey,
        name: "Step64 E2E Trigger",
        eventType: "deploy_requested",
        replayWindowSeconds: 300,
      }),
    });
    assert.equal(
      trigCreateRes.status,
      201,
      `POST /api/v1/webhooks/triggers expected 201, got ${trigCreateRes.status}` +
        (trigCreateRes.status === 500
          ? " (check that orchestrator-service has a valid 256-bit ORYNX_SECRETS_MASTER_KEY configured)"
          : "")
    );
    const trigger = await trigCreateRes.json();

    // One-time signing secret returned on create, never persisted in logs, never returned on GET.
    const signingSecret = trigger.signingSecret;
    assert.equal(typeof signingSecret, "string", "One-time signingSecret missing on trigger creation");
    assert.ok(signingSecret.length >= 16, "One-time signingSecret unexpectedly short");

    const trigListRes = await fetch(`${GATEWAY_URL}/api/v1/webhooks/triggers`, { headers: authHeaders });
    assert.equal(trigListRes.status, 200, `GET /api/v1/webhooks/triggers expected 200, got ${trigListRes.status}`);
    const trigListBody = await trigListRes.json();
    const listedTrigger = (trigListBody.content ?? trigListBody).find((t) => t.id === trigger.id);
    assert.ok(listedTrigger, "Created webhook trigger not found in list");
    assert.equal(listedTrigger.signingSecret ?? null, null, "signingSecret must not be exposed on GET");

    const rawBody = JSON.stringify({ env: "staging", build: 64 });
    const ts = String(Math.floor(Date.now() / 1000));
    const deliveryId = `deliv-${runId}`;

    // Invalid HMAC -> 401 Unauthorized.
    const badSigRes = await fetch(`${GATEWAY_URL}/api/v1/webhooks/ingest/${triggerKey}`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Webhook-Timestamp": ts,
        "X-Webhook-Event": "deploy_requested",
        "X-Webhook-Delivery": deliveryId,
        "X-Webhook-Signature": "sha256=" + "0".repeat(64),
      },
      body: rawBody,
    });
    assert.equal(badSigRes.status, 401, `Invalid HMAC signature expected 401, got ${badSigRes.status}`);

    // Valid HMAC-SHA256 -> 202 Accepted + rate-limit headers.
    const validSig =
      "sha256=" + crypto.createHmac("sha256", signingSecret).update(`${ts}.${rawBody}`).digest("hex");
    const goodIngestRes = await fetch(`${GATEWAY_URL}/api/v1/webhooks/ingest/${triggerKey}`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Webhook-Timestamp": ts,
        "X-Webhook-Event": "deploy_requested",
        "X-Webhook-Delivery": deliveryId,
        "X-Webhook-Signature": validSig,
      },
      body: rawBody,
    });
    assert.equal(goodIngestRes.status, 202, `Valid HMAC ingest expected 202, got ${goodIngestRes.status}`);
    assertRateLimitHeaders(goodIngestRes, "POST /api/v1/webhooks/ingest");

    // Duplicate delivery with same X-Webhook-Delivery -> 200 OK (idempotent).
    const dupRes = await fetch(`${GATEWAY_URL}/api/v1/webhooks/ingest/${triggerKey}`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Webhook-Timestamp": ts,
        "X-Webhook-Event": "deploy_requested",
        "X-Webhook-Delivery": deliveryId,
        "X-Webhook-Signature": validSig,
      },
      body: rawBody,
    });
    assert.equal(dupRes.status, 200, `Duplicate webhook delivery expected 200, got ${dupRes.status}`);

    // Delivery audit log records DISPATCHED with executionId.
    const delivRes = await fetch(`${GATEWAY_URL}/api/v1/webhooks/triggers/${trigger.id}/deliveries`, {
      headers: authHeaders,
    });
    assert.equal(delivRes.status, 200, `GET webhook deliveries expected 200, got ${delivRes.status}`);
    const delivBody = await delivRes.json();
    const deliveryRecord = (delivBody.content ?? delivBody).find((d) => d.deliveryId === deliveryId);
    assert.ok(deliveryRecord, "Webhook delivery record not found in audit history");
    assert.equal(deliveryRecord.status, "DISPATCHED", `Expected delivery status DISPATCHED, got ${deliveryRecord.status}`);
    assert.ok(deliveryRecord.executionId != null, "Expected non-null executionId on dispatched webhook delivery");
  });

  it("3a. DAG HUMAN_WAIT (APPROVAL) pause -> atomic PAUSED visibility -> approval -> payload dataflow -> completion", async () => {
    const wfRes = await fetch(`${GATEWAY_URL}/api/v1/workflows`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({
        name: `Step64 DAG HITL Approval ${runId}`,
        goal: "Verify DAG-native HUMAN_WAIT APPROVAL and payload dataflow",
        tasks: [
          { taskKey: "prep", name: "Prep", taskType: "NOOP", dependsOn: [] },
          {
            taskKey: "approve_deploy",
            name: "Approve Deploy",
            taskType: "HUMAN_WAIT",
            dependsOn: ["prep"],
            config: {
              waitType: "APPROVAL",
              prompt: "Approve Step 64 E2E deploy",
              timeoutSeconds: 600,
            },
          },
          {
            taskKey: "deploy",
            name: "Deploy",
            taskType: "ECHO",
            dependsOn: ["approve_deploy"],
            config: {
              ticket: "{{tasks.approve_deploy.output.ticket}}",
              approver: "{{tasks.approve_deploy.output.respondedByEmail}}",
            },
          },
        ],
      }),
    });
    assert.ok(wfRes.status === 200 || wfRes.status === 201, `Create HITL approval WF expected 200/201, got ${wfRes.status}`);
    const wf = await wfRes.json();

    const startRes = await fetch(`${GATEWAY_URL}/api/v1/workflows/${wf.id}/executions`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({}),
    });
    assert.ok(
      startRes.status === 200 || startRes.status === 201 || startRes.status === 202,
      `Start execution expected 2xx, got ${startRes.status}`
    );
    const exec = await startRes.json();

    // Poll until PENDING wait for approve_deploy appears.
    const pendingWait = await pollUntil(
      async () => {
        const r = await fetch(`${GATEWAY_URL}/api/v1/human-waits?status=PENDING&executionId=${exec.id}`, {
          headers: authHeaders,
        });
        if (r.status !== 200) return { done: false, observed: `http=${r.status}` };
        const body = await r.json();
        const items = body.content ?? body;
        return items.length > 0 ? { done: true, value: items[0] } : { done: false, observed: "0 pending waits" };
      },
      POLL_TIMEOUT_MS,
      500,
      "PENDING APPROVAL human wait"
    );
    assert.equal(pendingWait.taskKey, "approve_deploy");

    // Step 63 atomicity check: execution must ALREADY be PAUSED once PENDING wait is visible.
    const execCheckRes = await fetch(`${GATEWAY_URL}/api/v1/workflows/${wf.id}/executions/${exec.id}`, {
      headers: authHeaders,
    });
    assert.equal(execCheckRes.status, 200);
    const execState = await execCheckRes.json();
    assert.equal(
      execState.status,
      "PAUSED",
      `Expected execution PAUSED atomically with PENDING wait, got ${execState.status}`
    );

    // Premature manual resume while wait is PENDING must be rejected (400).
    const prematureResumeRes = await fetch(`${GATEWAY_URL}/api/v1/workflows/${wf.id}/executions/${exec.id}/resume`, {
      method: "PATCH",
      headers: authHeaders,
    });
    assert.equal(prematureResumeRes.status, 400, `Premature resume expected 400, got ${prematureResumeRes.status}`);

    // Approve with structured payload.
    const ticketValue = `CHG-E2E-${runId.slice(-6)}`;
    const approveRes = await fetch(`${GATEWAY_URL}/api/v1/human-waits/${pendingWait.id}/respond`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({
        executionId: exec.id,
        decision: "APPROVE",
        comment: "Approved in Step 64 automated E2E",
        payload: { ticket: ticketValue },
      }),
    });
    assert.equal(approveRes.status, 200, `Approve wait expected 200, got ${approveRes.status}`);
    const approvedWait = await approveRes.json();
    assert.equal(approvedWait.status, "APPROVED");
    assert.equal(approvedWait.resumeDispatchStatus, "DISPATCHED");

    // Wait for execution completion and verify downstream payload dataflow.
    await pollUntil(
      async () => {
        const r = await fetch(`${GATEWAY_URL}/api/v1/workflows/${wf.id}/executions/${exec.id}`, {
          headers: authHeaders,
        });
        if (r.status !== 200) return { done: false, observed: `http=${r.status}` };
        const body = await r.json();
        return body.status === "COMPLETED"
          ? { done: true, value: body }
          : { done: false, observed: `status=${body.status}` };
      },
      POLL_TIMEOUT_MS,
      500,
      "APPROVAL execution COMPLETED"
    );

    const tasksRes = await fetch(`${GATEWAY_URL}/api/v1/workflows/${wf.id}/executions/${exec.id}/tasks`, {
      headers: authHeaders,
    });
    assert.equal(tasksRes.status, 200);
    const tasks = await tasksRes.json();
    const deployTask = tasks.find((t) => t.taskKey === "deploy");
    assert.ok(deployTask, "Downstream deploy task missing");
    assert.equal(deployTask.status, "COMPLETED");
    assert.ok(deployTask.outputJson && deployTask.outputJson.includes(ticketValue), "Downstream output missing ticket payload");
    assert.ok(deployTask.outputJson.includes(testEmail), "Downstream output missing respondedByEmail metadata");
  });

  it("3b. DAG HUMAN_WAIT (SIGNAL) pause -> wrong signal rejected -> valid signal -> payload dataflow -> completion", async () => {
    const wfRes = await fetch(`${GATEWAY_URL}/api/v1/workflows`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({
        name: `Step64 DAG HITL Signal ${runId}`,
        goal: "Verify DAG-native HUMAN_WAIT SIGNAL and payload dataflow",
        tasks: [
          {
            taskKey: "wait_qa",
            name: "Wait QA Signoff",
            taskType: "HUMAN_WAIT",
            dependsOn: [],
            config: {
              waitType: "SIGNAL",
              expectedSignalName: "qa_passed",
              prompt: "Emit qa_passed signal with buildSha",
              timeoutSeconds: 600,
            },
          },
          {
            taskKey: "notify",
            name: "Notify Release",
            taskType: "ECHO",
            dependsOn: ["wait_qa"],
            config: {
              buildSha: "{{tasks.wait_qa.output.buildSha}}",
            },
          },
        ],
      }),
    });
    assert.ok(wfRes.status === 200 || wfRes.status === 201, `Create HITL signal WF expected 200/201, got ${wfRes.status}`);
    const wf = await wfRes.json();

    const startRes = await fetch(`${GATEWAY_URL}/api/v1/workflows/${wf.id}/executions`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({}),
    });
    assert.ok(
      startRes.status === 200 || startRes.status === 201 || startRes.status === 202,
      `Start signal execution expected 2xx, got ${startRes.status}`
    );
    const exec = await startRes.json();

    const pendingWait = await pollUntil(
      async () => {
        const r = await fetch(`${GATEWAY_URL}/api/v1/human-waits?status=PENDING&executionId=${exec.id}`, {
          headers: authHeaders,
        });
        if (r.status !== 200) return { done: false, observed: `http=${r.status}` };
        const body = await r.json();
        const items = body.content ?? body;
        return items.length > 0 ? { done: true, value: items[0] } : { done: false, observed: "0 pending waits" };
      },
      POLL_TIMEOUT_MS,
      500,
      "PENDING SIGNAL human wait"
    );
    assert.equal(pendingWait.taskKey, "wait_qa");
    assert.equal(pendingWait.expectedSignalName, "qa_passed");

    // Wrong signal name must be rejected (400).
    const wrongSigRes = await fetch(`${GATEWAY_URL}/api/v1/human-waits/${pendingWait.id}/respond`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({
        executionId: exec.id,
        signalName: "wrong_signal",
        payload: { buildSha: "ignored" },
      }),
    });
    assert.equal(wrongSigRes.status, 400, `Wrong signal name expected 400, got ${wrongSigRes.status}`);

    // Valid signal resumes execution with payload.
    const buildSha = `sha-${runId.slice(-6)}`;
    const signalRes = await fetch(`${GATEWAY_URL}/api/v1/human-waits/${pendingWait.id}/respond`, {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({
        executionId: exec.id,
        signalName: "qa_passed",
        comment: "QA green in Step 64 E2E",
        payload: { buildSha },
      }),
    });
    assert.equal(signalRes.status, 200, `Valid signal expected 200, got ${signalRes.status}`);
    const signalledWait = await signalRes.json();
    assert.equal(signalledWait.status, "SIGNALLED");
    assert.equal(signalledWait.resumeDispatchStatus, "DISPATCHED");

    await pollUntil(
      async () => {
        const r = await fetch(`${GATEWAY_URL}/api/v1/workflows/${wf.id}/executions/${exec.id}`, {
          headers: authHeaders,
        });
        if (r.status !== 200) return { done: false, observed: `http=${r.status}` };
        const body = await r.json();
        return body.status === "COMPLETED"
          ? { done: true, value: body }
          : { done: false, observed: `status=${body.status}` };
      },
      POLL_TIMEOUT_MS,
      500,
      "SIGNAL execution COMPLETED"
    );

    const tasksRes = await fetch(`${GATEWAY_URL}/api/v1/workflows/${wf.id}/executions/${exec.id}/tasks`, {
      headers: authHeaders,
    });
    assert.equal(tasksRes.status, 200);
    const tasks = await tasksRes.json();
    const notifyTask = tasks.find((t) => t.taskKey === "notify");
    assert.ok(notifyTask, "Downstream notify task missing");
    assert.equal(notifyTask.status, "COMPLETED");
    assert.ok(notifyTask.outputJson && notifyTask.outputJson.includes(buildSha), "Downstream output missing buildSha payload");
  });

  it("4. Frontend /approvals and /webhooks routes plus gateway CORS preflight", async () => {
    for (const route of ["/approvals", "/webhooks"]) {
      const feRes = await fetch(`${FRONTEND_URL}${route}`);
      assert.equal(feRes.status, 200, `GET ${FRONTEND_URL}${route} expected 200, got ${feRes.status}`);
      const html = await feRes.text();
      assert.ok(html.includes("__next") || html.includes("OrynX"), `Unexpected HTML content on ${route}`);
    }

    for (const apiPath of ["/api/v1/human-waits", "/api/v1/webhooks/triggers"]) {
      const corsRes = await fetch(`${GATEWAY_URL}${apiPath}`, {
        method: "OPTIONS",
        headers: {
          Origin: FRONTEND_URL,
          "Access-Control-Request-Method": "POST",
          "Access-Control-Request-Headers": "Authorization,Content-Type",
        },
      });
      assert.equal(corsRes.status, 200, `OPTIONS ${apiPath} expected 200, got ${corsRes.status}`);
      assert.equal(
        corsRes.headers.get("access-control-allow-origin"),
        FRONTEND_URL,
        `Unexpected Access-Control-Allow-Origin on ${apiPath}`
      );
    }
  });
});
