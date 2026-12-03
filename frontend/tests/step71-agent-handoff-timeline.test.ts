import assert from "node:assert/strict";
import test from "node:test";

import type { TimelineEvent } from "../src/types/timeline.ts";
import {
  extractAgentHandoffSummary,
  formatEventTitle,
  parseSafeMetadata,
} from "../src/utils/timelineHelpers.ts";

test("extractAgentHandoffSummary and formatEventTitle format AGENT_HANDOFF events cleanly", () => {
  const handoffEvent: TimelineEvent = {
    id: 1,
    eventId: "agent-handoff:exec:100:gen:1:from:step1:to:step2",
    workflowId: 42,
    executionId: 100,
    eventType: "AGENT_HANDOFF",
    eventCategory: "EXECUTION",
    status: "HANDOFF",
    outcome: "INFO",
    actorType: "AGENT",
    actorId: "agent:researcher-1",
    previousState: "researcher-1",
    newState: "reviewer-1",
    taskName: "step1 -> step2",
    timestamp: 1_700_000_000_000,
    metadataJson: JSON.stringify({
      fromAgentKey: "researcher-1",
      toAgentKey: "reviewer-1",
      sourceTaskKey: "step1",
      targetTaskKey: "step2",
      messageType: "HANDOFF",
      hasPayload: true,
    }),
  };

  const summary = extractAgentHandoffSummary(handoffEvent);
  assert.deepEqual(summary, {
    fromAgentKey: "researcher-1",
    toAgentKey: "reviewer-1",
    sourceTaskKey: "step1",
    targetTaskKey: "step2",
    messageType: "HANDOFF",
  });
  assert.equal(
    formatEventTitle(handoffEvent),
    "AGENT_HANDOFF · researcher-1 -> reviewer-1",
  );

  // Fallback to previousState/newState when metadataJson is absent
  const withoutMeta: TimelineEvent = {
    ...handoffEvent,
    metadataJson: null,
  };
  assert.deepEqual(extractAgentHandoffSummary(withoutMeta), {
    fromAgentKey: "researcher-1",
    toAgentKey: "reviewer-1",
    sourceTaskKey: null,
    targetTaskKey: null,
    messageType: "HANDOFF",
  });

  // Non-handoff events return null
  assert.equal(
    extractAgentHandoffSummary({
      eventType: "TASK_COMPLETED",
      status: "COMPLETED",
      timestamp: 1_700_000_000_000,
    }),
    null,
  );
});

test("parseSafeMetadata strips sensitive keys defensively while keeping handoff metadata", () => {
  const parsed = parseSafeMetadata(
    JSON.stringify({
      fromAgentKey: "researcher-1",
      toAgentKey: "reviewer-1",
      apiKey: "must-be-stripped",
      authorization: "Bearer leaked",
      nested: {
        ok: true,
        db_password: "secret",
      },
      items: [
        { label: "safe", access_token: "leaked" },
      ],
    }),
  );

  assert.deepEqual(parsed, {
    fromAgentKey: "researcher-1",
    toAgentKey: "reviewer-1",
    nested: { ok: true },
    items: [{ label: "safe" }],
  });
  assert.equal(
    parseSafeMetadata(JSON.stringify({ secret: "only-sensitive" })),
    null,
  );
});
