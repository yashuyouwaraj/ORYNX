import assert from "node:assert/strict";
import test from "node:test";

import {
  canCancelWait,
  canRespondToWait,
  canRetryResumeWait,
  isWaitExpired,
  sanitizeDecisionPayloadForDisplay,
  validateRespondForm,
} from "../src/lib/hitl/helpers.ts";
import {
  buildWebhookIngressPath,
  validateCreateWebhookTriggerForm,
} from "../src/lib/webhooks/helpers.ts";
import { validateDesignerDraft } from "../src/lib/designer/validation.ts";
import {
  exportWorkflowDraftToJson,
  parseAndValidateWorkflowImportJson,
} from "../src/lib/designer/serialization.ts";
import { resolveRouteContext } from "../src/components/shell/navigation.ts";
import type { HumanWait } from "../src/types/hitl.ts";
import type { DesignerDraft } from "../src/lib/designer/types.ts";

function makeWait(overrides: Partial<HumanWait> = {}): HumanWait {
  return {
    id: 10,
    userId: 1,
    workflowId: 5,
    executionId: 42,
    taskKey: "approve_deploy",
    waitType: "APPROVAL",
    prompt: "Approve production deploy",
    status: "PENDING",
    resumeDispatchStatus: "NOT_REQUIRED",
    createdAt: 1_700_000_000_000,
    updatedAt: 1_700_000_000_000,
    ...overrides,
  };
}

test("HITL lifecycle action guards enforce exact backend state rules", () => {
  const pending = makeWait({ status: "PENDING" });
  assert.equal(canRespondToWait(pending), true);
  assert.equal(canCancelWait(pending), true);
  assert.equal(canRetryResumeWait(pending), false);

  const approvedDispatched = makeWait({
    status: "APPROVED",
    resumeDispatchStatus: "DISPATCHED",
  });
  assert.equal(canRespondToWait(approvedDispatched), false);
  assert.equal(canCancelWait(approvedDispatched), false);
  assert.equal(canRetryResumeWait(approvedDispatched), false);

  const approvedFailed = makeWait({
    status: "APPROVED",
    resumeDispatchStatus: "FAILED",
  });
  assert.equal(canRetryResumeWait(approvedFailed), true);

  const signalledFailed = makeWait({
    waitType: "SIGNAL",
    status: "SIGNALLED",
    resumeDispatchStatus: "FAILED",
  });
  assert.equal(canRetryResumeWait(signalledFailed), true);

  const rejectedFailed = makeWait({
    status: "REJECTED",
    resumeDispatchStatus: "FAILED",
  });
  assert.equal(canRetryResumeWait(rejectedFailed), false);

  assert.equal(
    isWaitExpired(makeWait({ expiresAt: 1000 }), 2000),
    true,
  );
  assert.equal(
    isWaitExpired(makeWait({ expiresAt: 3000 }), 2000),
    false,
  );
});

test("validateRespondForm enforces APPROVAL, SIGNAL, payload bounds, and secret ban", () => {
  const approvalWait = makeWait({ waitType: "APPROVAL" });
  const okApprove = validateRespondForm(approvalWait, {
    decision: "APPROVE",
    comment: "Ship it",
    payloadJson: '{"ticket":"CHG-101","env":"prod"}',
  });
  assert.equal(okApprove.ok, true);
  if (okApprove.ok) {
    assert.equal(okApprove.body.executionId, 42);
    assert.equal(okApprove.body.decision, "APPROVE");
    assert.equal(okApprove.body.signalName, undefined);
    assert.deepEqual(okApprove.body.payload, { ticket: "CHG-101", env: "prod" });
  }

  const secretPayload = validateRespondForm(approvalWait, {
    decision: "APPROVE",
    payloadJson: '{"token":"{{secret:API_KEY}}"}',
  });
  assert.equal(secretPayload.ok, false);
  if (!secretPayload.ok) {
    assert.match(secretPayload.error, /secret/i);
  }

  const arrayPayload = validateRespondForm(approvalWait, {
    decision: "APPROVE",
    payloadJson: "[1, 2, 3]",
  });
  assert.equal(arrayPayload.ok, false);

  const signalWait = makeWait({
    waitType: "SIGNAL",
    expectedSignalName: "qa_passed",
  });
  const wrongSignal = validateRespondForm(signalWait, {
    signalName: "other_signal",
  });
  assert.equal(wrongSignal.ok, false);

  const okSignal = validateRespondForm(signalWait, {
    signalName: "QA_PASSED",
    payloadJson: '{"build":99}',
  });
  assert.equal(okSignal.ok, true);
  if (okSignal.ok) {
    assert.equal(okSignal.body.signalName, "qa_passed");
    assert.equal(okSignal.body.decision, undefined);
    assert.deepEqual(okSignal.body.payload, { build: 99 });
  }

  const terminalWait = makeWait({ status: "TIMED_OUT" });
  assert.equal(
    validateRespondForm(terminalWait, { decision: "APPROVE" }).ok,
    false,
  );
});

test("sanitizeDecisionPayloadForDisplay redacts sensitive keys and JWTs", () => {
  const raw = JSON.stringify({
    ticket: "CHG-55",
    authorization: "Bearer raw-secret",
    nested: {
      apiKey: "sk-12345",
      jwtLike:
        "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyQGV4YW1wbGUuY29tIn0.signaturepart123",
    },
  });
  const sanitized = sanitizeDecisionPayloadForDisplay(raw);
  assert.ok(sanitized);
  assert.match(sanitized, /CHG-55/);
  assert.doesNotMatch(sanitized, /raw-secret/);
  assert.doesNotMatch(sanitized, /sk-12345/);
  assert.doesNotMatch(sanitized, /signaturepart123/);
  assert.match(sanitized, /\[REDACTED\]/);
  assert.match(sanitized, /\[REDACTED_JWT\]/);
});

test("validateCreateWebhookTriggerForm validates contract rules and ingress path", () => {
  const ok = validateCreateWebhookTriggerForm({
    workflowId: "7",
    triggerKey: "GitHub-Deploy",
    name: "GitHub Deploy Hook",
    eventType: "push",
    replayWindowSeconds: "300",
  });
  assert.equal(ok.ok, true);
  if (ok.ok) {
    assert.equal(ok.payload.workflowId, 7);
    assert.equal(ok.payload.triggerKey, "github-deploy");
    assert.equal(ok.payload.replayWindowSeconds, 300);
    assert.equal(ok.payload.signingSecret, undefined);
  }

  const shortSecret = validateCreateWebhookTriggerForm({
    workflowId: "7",
    triggerKey: "valid-key",
    name: "Hook",
    eventType: "push",
    signingSecret: "too-short",
  });
  assert.equal(shortSecret.ok, false);

  const badWindow = validateCreateWebhookTriggerForm({
    workflowId: "7",
    triggerKey: "valid-key",
    name: "Hook",
    eventType: "push",
    replayWindowSeconds: "5",
  });
  assert.equal(badWindow.ok, false);

  assert.equal(
    buildWebhookIngressPath("github-deploy"),
    "/api/v1/webhooks/ingest/github-deploy",
  );
});

test("DAG Designer validates and round-trips HUMAN_WAIT nodes", () => {
  const validDraft: DesignerDraft = {
    name: "HITL Deploy",
    goal: "Approve then deploy",
    nodes: [
      {
        id: "node-1",
        taskKey: "approve_deploy",
        name: "Approve Deploy",
        taskType: "HUMAN_WAIT",
        position: { x: 100, y: 100 },
        joinPolicy: "ALL_SUCCESS",
        timeoutMs: 30_000,
        maxRetries: 0,
        retryPolicy: {},
        config: {
          waitType: "APPROVAL",
          prompt: "Approve production deploy",
          timeoutSeconds: "600",
        },
        whenJson: "",
      },
      {
        id: "node-2",
        taskKey: "deploy",
        name: "Deploy",
        taskType: "ECHO",
        position: { x: 380, y: 100 },
        joinPolicy: "ALL_SUCCESS",
        timeoutMs: 30_000,
        maxRetries: 2,
        retryPolicy: {},
        config: {
          rawConfigJson: '{"ticket":"{{tasks.approve_deploy.output.ticket}}"}',
        },
        whenJson: "",
      },
    ],
    edges: [{ id: "e-1", source: "node-1", target: "node-2" }],
  };

  const report = validateDesignerDraft(validDraft);
  assert.equal(report.valid, true, JSON.stringify(report.issues));

  const exported = exportWorkflowDraftToJson(validDraft);
  const reimported = parseAndValidateWorkflowImportJson(exported);
  assert.equal(reimported.error, undefined);
  assert.equal(reimported.draft?.nodes[0]?.taskType, "HUMAN_WAIT");
  assert.equal(reimported.draft?.nodes[0]?.config.waitType, "APPROVAL");
  assert.equal(reimported.draft?.nodes[0]?.config.timeoutSeconds, "600");

  // Invalid SIGNAL missing expectedSignalName & secret in prompt
  const badDraft: DesignerDraft = {
    ...validDraft,
    nodes: [
      {
        ...validDraft.nodes[0]!,
        config: {
          waitType: "SIGNAL",
          prompt: "Use {{secret:MY_KEY}}",
          expectedSignalName: "",
          timeoutSeconds: "5",
        },
      },
    ],
    edges: [],
  };
  const badReport = validateDesignerDraft(badDraft);
  assert.equal(badReport.valid, false);
  const codes = new Set(badReport.issues.map((i) => i.code));
  assert.ok(codes.has("HUMAN_WAIT_SIGNAL_REQUIRED"));
  assert.ok(codes.has("HUMAN_WAIT_TIMEOUT_INVALID"));
  assert.ok(codes.has("SECRET_RESTRICTED_TO_HTTP_CALL"));
});

test("Route context resolves /approvals and /webhooks", () => {
  assert.equal(resolveRouteContext("/approvals").title, "Approvals & Signals");
  assert.equal(resolveRouteContext("/webhooks").title, "Webhook Triggers");
});
