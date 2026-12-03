/**
 * OrynX Step 67 (Proposed) — Phase 2 Cross-Service E2E Suite
 * (Agent Registry, Shared Organizational Memory, Durable Handoffs & Authenticated STOMP Streaming)
 *
 * Uses Node's built-in test runner (`node:test`) and native WebSocket with zero external dependencies.
 *
 * Required environment variables:
 *   ORYNX_E2E_GATEWAY_URL      Base URL of api-gateway (e.g. http://localhost:8080)
 *
 * Safety guardrails (matching scripts/e2e/step64-cross-service.e2e.test.mjs):
 *   ORYNX_E2E_ALLOW_LOCALHOST  Must be set to "true" when targeting localhost / 127.0.0.1 / ::1
 *
 * Optional environment variables:
 *   ORYNX_E2E_POLL_TIMEOUT_MS  Async polling timeout in ms (default: 30000)
 *
 * Run example (against local Docker Compose stack):
 *   ORYNX_E2E_GATEWAY_URL=http://localhost:8080 \
 *   ORYNX_E2E_ALLOW_LOCALHOST=true \
 *   node --test scripts/e2e/step67-phase2-agents-memory.e2e.test.mjs
 */

import { describe, it, before, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";

const GATEWAY_URL = (process.env.ORYNX_E2E_GATEWAY_URL ?? "").replace(/\/+$/, "");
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
    throw new Error("ORYNX_E2E_GATEWAY_URL is required (e.g. http://localhost:8080).");
  }
  if (isLocalhostUrl(GATEWAY_URL) && !ALLOW_LOCALHOST) {
    throw new Error(
      `Refusing to run mutating E2E tests against localhost (${GATEWAY_URL}) without ORYNX_E2E_ALLOW_LOCALHOST=true.`
    );
  }
  if (!Number.isFinite(POLL_TIMEOUT_MS) || POLL_TIMEOUT_MS < 1000) {
    throw new Error("ORYNX_E2E_POLL_TIMEOUT_MS must be an integer >= 1000.");
  }
}

function buildWsUrl(httpBaseUrl) {
  const u = new URL(httpBaseUrl);
  u.protocol = u.protocol === "https:" ? "wss:" : "ws:";
  u.pathname = "/ws/websocket";
  u.search = "";
  return u.toString();
}

function encodeStompFrame(command, headers = {}, body = "") {
  let frame = `${command}\n`;
  for (const [k, v] of Object.entries(headers)) {
    frame += `${k}:${v}\n`;
  }
  frame += `\n${body}\0`;
  return frame;
}

function parseStompFrame(raw) {
  const clean = String(raw).replace(/\0+$/, "");
  const sep = clean.indexOf("\n\n");
  const headerBlock = sep >= 0 ? clean.slice(0, sep) : clean;
  const body = sep >= 0 ? clean.slice(sep + 2) : "";
  const lines = headerBlock.split(/\r?\n/);
  const command = lines[0] ?? "";
  const headers = {};
  for (let i = 1; i < lines.length; i++) {
    const colon = lines[i].indexOf(":");
    if (colon > 0) {
      headers[lines[i].slice(0, colon)] = lines[i].slice(colon + 1);
    }
  }
  return { command, headers, body };
}

async function openStompSession(wsUrl, jwtToken) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(wsUrl);
    const messages = [];
    const errors = [];
    let connected = false;
    let closed = false;

    const timer = setTimeout(() => {
      if (!connected) {
        try { ws.close(); } catch { /* ignore */ }
        reject(new Error("Timed out waiting for STOMP CONNECTED frame"));
      }
    }, 10_000);

    ws.addEventListener("open", () => {
      ws.send(encodeStompFrame("CONNECT", {
        "accept-version": "1.2",
        "heart-beat": "0,0",
        Authorization: `Bearer ${jwtToken}`,
      }));
    });

    ws.addEventListener("message", (evt) => {
      const text = typeof evt.data === "string" ? evt.data : String(evt.data);
      if (text === "\n" || text === "\r\n") return;
      const frame = parseStompFrame(text);
      if (frame.command === "CONNECTED" && !connected) {
        connected = true;
        clearTimeout(timer);
        resolve({
          ws,
          messages,
          errors,
          isClosed: () => closed,
          subscribe(id, destination) {
            ws.send(encodeStompFrame("SUBSCRIBE", { id, destination }));
          },
          close() {
            try {
              ws.send(encodeStompFrame("DISCONNECT"));
            } catch { /* ignore */ }
            try { ws.close(); } catch { /* ignore */ }
          },
        });
      } else if (frame.command === "MESSAGE") {
        let parsedBody = frame.body;
        try { parsedBody = JSON.parse(frame.body); } catch { /* keep raw */ }
        messages.push({ headers: frame.headers, body: parsedBody });
      } else if (frame.command === "ERROR") {
        errors.push(frame);
      }
    });

    ws.addEventListener("close", () => {
      closed = true;
      if (!connected) {
        clearTimeout(timer);
        reject(new Error("WebSocket closed before STOMP CONNECTED"));
      }
    });

    ws.addEventListener("error", (err) => {
      if (!connected) {
        clearTimeout(timer);
        reject(new Error(`WebSocket connection error: ${err?.message ?? "unknown"}`));
      }
    });
  });
}

async function pollUntil(fn, timeoutMs = POLL_TIMEOUT_MS, intervalMs = 500, label = "condition") {
  const deadline = Date.now() + timeoutMs;
  let lastObservation = null;
  while (Date.now() < deadline) {
    const res = await fn();
    if (res && res.done) return res.value;
    if (res && "observed" in res) lastObservation = res.observed;
    await new Promise((r) => setTimeout(r, intervalMs));
  }
  const detail = lastObservation !== null ? ` (last observed: ${lastObservation})` : "";
  throw new Error(`Polling timed out after ${timeoutMs}ms waiting for ${label}${detail}`);
}

async function registerAndLogin(email, password) {
  const regRes = await fetch(`${GATEWAY_URL}/api/v1/users/register`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email, password }),
  });
  assert.ok(regRes.status === 200 || regRes.status === 201, `Registration expected 200/201, got ${regRes.status}`);

  const loginRes = await fetch(`${GATEWAY_URL}/api/v1/users/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email, password }),
  });
  assert.equal(loginRes.status, 200, `Login expected 200, got ${loginRes.status}`);
  const loginBody = await loginRes.json();
  assert.equal(typeof loginBody.data, "string", "Login response missing JWT token");
  return loginBody.data;
}

describe("OrynX Phase 2 Cross-Service E2E Suite (Proposed Step 67)", () => {
  const runId = `${Date.now()}-${crypto.randomBytes(4).toString("hex")}`;
  const emailA = `e2e-step67-a-${runId}@orynx.local`;
  const emailB = `e2e-step67-b-${runId}@orynx.local`;
  const passA = `E2e!${crypto.randomBytes(12).toString("base64url")}9A`;
  const passB = `E2e!${crypto.randomBytes(12).toString("base64url")}9B`;

  let tokenA = null;
  let tokenB = null;
  let headersA = null;
  let headersB = null;

  before(async () => {
    validateConfig();
    const readinessRes = await fetch(`${GATEWAY_URL}/actuator/health/readiness`);
    assert.equal(
      readinessRes.status,
      200,
      `Gateway readiness probe failed (${readinessRes.status}). Ensure docker compose stack is running.`
    );

    tokenA = await registerAndLogin(emailA, passA);
    tokenB = await registerAndLogin(emailB, passB);
    headersA = { Authorization: `Bearer ${tokenA}`, "Content-Type": "application/json" };
    headersB = { Authorization: `Bearer ${tokenB}`, "Content-Type": "application/json" };
  });

  after(async () => {
    for (const token of [tokenA, tokenB]) {
      if (!token) continue;
      try {
        await fetch(`${GATEWAY_URL}/api/v1/users/logout`, {
          method: "POST",
          headers: { Authorization: `Bearer ${token}` },
        });
      } catch { /* ignore */ }
    }
  });

  it("1. Agent Registry CRUD & cross-tenant 404 isolation", async () => {
    const createRes = await fetch(`${GATEWAY_URL}/api/v1/agents`, {
      method: "POST",
      headers: headersA,
      body: JSON.stringify({
        agentKey: `disposable-${runId.slice(0, 8)}`,
        displayName: "Disposable Agent",
        role: "ANALYST",
      }),
    });
    assert.equal(createRes.status, 201);
    const created = await createRes.json();
    assert.ok(created.id);

    // Cross-tenant GET/DELETE must return 404
    const foreignGet = await fetch(`${GATEWAY_URL}/api/v1/agents/${created.id}`, { headers: headersB });
    assert.equal(foreignGet.status, 404);

    // Owner PATCH + DELETE
    const patchRes = await fetch(`${GATEWAY_URL}/api/v1/agents/${created.id}`, {
      method: "PATCH",
      headers: headersA,
      body: JSON.stringify({ displayName: "Updated Disposable Agent" }),
    });
    assert.equal(patchRes.status, 200);
    const delRes = await fetch(`${GATEWAY_URL}/api/v1/agents/${created.id}`, {
      method: "DELETE",
      headers: headersA,
    });
    assert.equal(delRes.status, 204);
  });

  it("2. Organizational Memory upsert, CAS version conflict, secret rejection & cross-tenant isolation", async () => {
    const createRes = await fetch(`${GATEWAY_URL}/api/v1/memory`, {
      method: "PUT",
      headers: headersA,
      body: JSON.stringify({
        scope: "ORG",
        memoryKey: "env",
        value: { region: "us-east-1", tier: 1 },
        tags: ["e2e", "phase2"],
      }),
    });
    assert.equal(createRes.status, 201);
    const mem = await createRes.json();
    assert.equal(mem.version, 0);

    // Stale expectedVersion returns 409 Conflict
    const conflictRes = await fetch(`${GATEWAY_URL}/api/v1/memory`, {
      method: "PUT",
      headers: headersA,
      body: JSON.stringify({
        scope: "ORG",
        memoryKey: "env",
        value: { region: "stale" },
        expectedVersion: 99,
      }),
    });
    assert.equal(conflictRes.status, 409);

    // Sensitive key rejected with 400
    const secretRes = await fetch(`${GATEWAY_URL}/api/v1/memory`, {
      method: "PUT",
      headers: headersA,
      body: JSON.stringify({
        scope: "ORG",
        memoryKey: "bad_secret",
        value: { "x-api-key": "raw-secret-e2e" },
      }),
    });
    assert.equal(secretRes.status, 400);
    assert.ok(!(await secretRes.text()).includes("raw-secret-e2e"));

    // Cross-tenant GET returns 404
    const foreignGet = await fetch(`${GATEWAY_URL}/api/v1/memory/${mem.id}`, { headers: headersB });
    assert.equal(foreignGet.status, 404);
  });

  it("3. Live DAG execution with assigned agents, {{memory.<path>}}, durable handoff & authenticated STOMP stream", async () => {
    // Register two active agents for User A
    for (const [agentKey, displayName, role] of [
      ["e2e-researcher", "E2E Researcher", "RESEARCHER"],
      ["e2e-reviewer", "E2E Reviewer", "REVIEWER"],
    ]) {
      const res = await fetch(`${GATEWAY_URL}/api/v1/agents`, {
        method: "POST",
        headers: headersA,
        body: JSON.stringify({ agentKey, displayName, role }),
      });
      assert.equal(res.status, 201);
    }

    // Create 2-task workflow referencing {{memory.env.region}} and chaining two agents
    const wfRes = await fetch(`${GATEWAY_URL}/api/v1/workflows`, {
      method: "POST",
      headers: headersA,
      body: JSON.stringify({
        name: `Step67 Phase2 E2E ${runId}`,
        goal: "Verify live memory resolution, durable handoff persistence, and STOMP streaming",
        tasks: [
          {
            taskKey: "step1",
            name: "Research Step",
            taskType: "ECHO",
            agentKey: "e2e-researcher",
            config: { message: "region={{memory.env.region}}" },
          },
          {
            taskKey: "step2",
            name: "Review Step",
            taskType: "ECHO",
            dependsOn: ["step1"],
            agentKey: "e2e-reviewer",
            config: { message: "reviewed={{tasks.step1.output.input.message}}" },
          },
        ],
      }),
    });
    assert.ok(wfRes.status === 200 || wfRes.status === 201, `Workflow create got ${wfRes.status}`);
    const wfBody = await wfRes.json();
    const workflowId = wfBody.id ?? wfBody.data?.id;
    assert.ok(workflowId, "Missing workflowId");

    // Workflow-scoped memory override (must take precedence over ORG env.region = us-east-1)
    const wfMemRes = await fetch(`${GATEWAY_URL}/api/v1/memory`, {
      method: "PUT",
      headers: headersA,
      body: JSON.stringify({
        scope: "WORKFLOW",
        scopeKey: String(workflowId),
        memoryKey: "env",
        value: { region: "eu-central-1" },
      }),
    });
    assert.equal(wfMemRes.status, 201);

    // Open authenticated STOMP sessions for User A (owner) and User B (cross-tenant)
    const wsUrl = buildWsUrl(GATEWAY_URL);
    const topic = `/topic/workflows/${workflowId}/agent-messages`;
    const sessionA = await openStompSession(wsUrl, tokenA);
    const sessionB = await openStompSession(wsUrl, tokenB);

    try {
      sessionA.subscribe("sub-a-handoff", topic);
      sessionB.subscribe("sub-b-handoff", topic);

      // Give STOMP broker a moment to process subscriptions & reject User B
      await new Promise((r) => setTimeout(r, 500));
      assert.ok(
        sessionB.errors.length > 0 || sessionB.isClosed(),
        "Expected cross-tenant STOMP subscription to be rejected"
      );

      // Start execution
      const startRes = await fetch(`${GATEWAY_URL}/api/v1/workflows/${workflowId}/executions`, {
        method: "POST",
        headers: headersA,
        body: JSON.stringify({}),
      });
      assert.ok(startRes.status === 200 || startRes.status === 201 || startRes.status === 202,
        `Start execution got ${startRes.status}`);
      const execBody = await startRes.json();
      const executionId = execBody.id ?? execBody.data?.id;
      assert.ok(executionId, "Missing executionId");

      // Poll until execution completes
      await pollUntil(async () => {
        const res = await fetch(`${GATEWAY_URL}/api/v1/workflows/${workflowId}/executions/${executionId}`, {
          headers: headersA,
        });
        if (res.status !== 200) return { done: false, observed: `HTTP ${res.status}` };
        const body = await res.json();
        const statusVal = body.status ?? body.data?.status;
        if (statusVal === "COMPLETED") return { done: true, value: body };
        if (statusVal === "FAILED" || statusVal === "CANCELLED") {
          throw new Error(`Execution entered terminal failure state: ${statusVal}`);
        }
        return { done: false, observed: statusVal };
      }, POLL_TIMEOUT_MS, 500, "execution COMPLETED");

      // Verify durable handoff via REST (and verify memory override propagated through step1 output)
      const restMsgsRes = await fetch(
        `${GATEWAY_URL}/api/v1/workflows/${workflowId}/executions/${executionId}/agent-messages`,
        { headers: headersA }
      );
      assert.equal(restMsgsRes.status, 200);
      const restMsgs = await restMsgsRes.json();
      assert.equal(restMsgs.length, 1, `Expected 1 durable handoff, got ${restMsgs.length}`);
      assert.equal(restMsgs[0].fromAgentKey, "e2e-researcher");
      assert.equal(restMsgs[0].toAgentKey, "e2e-reviewer");
      assert.equal(restMsgs[0].sourceTaskKey, "step1");
      assert.equal(restMsgs[0].targetTaskKey, "step2");
      assert.ok(
        String(restMsgs[0].payloadJson ?? "").includes("region=eu-central-1"),
        `Expected WORKFLOW memory override eu-central-1 in handoff payload, got: ${restMsgs[0].payloadJson}`
      );

      // Cross-tenant REST handoff query returns 404
      const foreignMsgsRes = await fetch(
        `${GATEWAY_URL}/api/v1/workflows/${workflowId}/executions/${executionId}/agent-messages`,
        { headers: headersB }
      );
      assert.equal(foreignMsgsRes.status, 404);

      // Verify User A received live STOMP AgentMessageResponse frame (and User B received 0)
      await pollUntil(async () => {
        if (sessionA.messages.length >= 1) return { done: true, value: sessionA.messages };
        return { done: false, observed: `${sessionA.messages.length} frames` };
      }, 10_000, 200, "STOMP agent-messages frame");

      assert.equal(sessionA.messages.length, 1, "Expected exactly 1 STOMP handoff frame (no duplicates)");
      assert.equal(sessionB.messages.length, 0, "Cross-tenant session must receive 0 handoff frames");
      const frameBody = sessionA.messages[0].body;
      assert.equal(frameBody.fromAgentKey, "e2e-researcher");
      assert.equal(frameBody.toAgentKey, "e2e-reviewer");
      assert.equal(frameBody.executionId, executionId);
      assert.equal(frameBody.userId, undefined, "STOMP AgentMessageResponse must not expose internal userId");
    } finally {
      sessionA.close();
      sessionB.close();
    }
  });
});
