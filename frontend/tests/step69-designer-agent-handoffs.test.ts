import assert from "node:assert/strict";
import test from "node:test";
import type { Client, IMessage } from "@stomp/stompjs";

import {
  filterSelectableAgents,
  formatHandoffPayloadPreview,
  mergeHandoffMessages,
  sanitizeAgentMessage,
} from "../src/lib/agents/helpers.ts";
import {
  definitionToDesignerDraft,
  exportWorkflowDraftToJson,
  parseAndValidateWorkflowImportJson,
} from "../src/lib/designer/serialization.ts";
import { useDesignerStore } from "../src/lib/designer/store.ts";
import { connectWebSocket } from "../src/services/websocket.ts";
import type { Agent, AgentMessage } from "../src/types/agent.ts";

function makeAgent(overrides: Partial<Agent> = {}): Agent {
  return {
    id: 1,
    agentKey: "researcher-1",
    displayName: "Researcher",
    role: "RESEARCHER",
    status: "ACTIVE",
    allowedCapabilities: [],
    createdAt: 1_700_000_000_000,
    updatedAt: 1_700_000_000_000,
    ...overrides,
  };
}

function makeHandoff(overrides: Partial<AgentMessage> = {}): AgentMessage {
  return {
    id: 10,
    workflowId: 42,
    executionId: 100,
    generation: 1,
    fromAgentKey: "researcher-1",
    toAgentKey: "reviewer-1",
    sourceTaskKey: "step1",
    targetTaskKey: "step2",
    messageType: "HANDOFF",
    payloadJson: '{"summary":"ok"}',
    correlationId: "corr-1",
    idempotencyKey: "exec:100:gen:1:from:step1:to:step2",
    createdAt: 1_700_000_001_000,
    ...overrides,
  };
}

test("filterSelectableAgents allows only ACTIVE agents for new picks while preserving currently assigned DISABLED agent", () => {
  const active = makeAgent({ id: 1, agentKey: "active-a", status: "ACTIVE" });
  const disabledAssigned = makeAgent({
    id: 2,
    agentKey: "disabled-b",
    status: "DISABLED",
  });
  const disabledOther = makeAgent({
    id: 3,
    agentKey: "disabled-c",
    status: "DISABLED",
  });

  const forUnassigned = filterSelectableAgents([
    active,
    disabledAssigned,
    disabledOther,
  ]);
  assert.deepEqual(
    forUnassigned.map((a) => a.agentKey),
    ["active-a"],
  );

  const forAssignedDisabled = filterSelectableAgents(
    [active, disabledAssigned, disabledOther],
    "disabled-b",
  );
  assert.deepEqual(
    forAssignedDisabled.map((a) => a.agentKey),
    ["active-a", "disabled-b"],
  );
});

test("Designer store and serialization preserve optional agentKey and stay backward compatible when unassigned", () => {
  const store = useDesignerStore.getState();
  const draft = definitionToDesignerDraft({
    name: "Step 69 Agent DAG",
    goal: "Verify agentKey round-trip and payload compatibility",
    tasks: [
      {
        taskKey: "step1",
        name: "Research",
        taskType: "NOOP",
        agentKey: "researcher-1",
      },
      {
        taskKey: "step2",
        name: "Unassigned",
        taskType: "NOOP",
        dependsOn: ["step1"],
      },
    ],
  });

  store.importDraft(draft);
  const payload = useDesignerStore.getState().toCreateWorkflowPayload();
  assert.equal(payload.tasks.length, 2);
  assert.equal(payload.tasks[0].agentKey, "researcher-1");
  assert.equal(
    Object.prototype.hasOwnProperty.call(payload.tasks[1], "agentKey"),
    false,
  );

  // Export & re-import round-trips agentKey
  const exported = exportWorkflowDraftToJson(draft);
  const reimported = parseAndValidateWorkflowImportJson(exported);
  assert.equal(reimported.error, undefined);
  assert.equal(reimported.draft?.nodes[0].agentKey, "researcher-1");
  assert.equal(reimported.draft?.nodes[1].agentKey, undefined);
});

test("mergeHandoffMessages enforces workflow/execution scoping, deduplicates, sorts, and strips internal fields", () => {
  const rawWithInternal = {
    ...makeHandoff({ id: 2, createdAt: 2000 }),
    userId: 999,
    internalToken: "must-not-leak",
  } as unknown as AgentMessage;

  const sanitized = sanitizeAgentMessage(rawWithInternal);
  assert.equal(
    Object.prototype.hasOwnProperty.call(sanitized, "userId"),
    false,
  );
  assert.equal(
    Object.prototype.hasOwnProperty.call(sanitized, "internalToken"),
    false,
  );

  const merged = mergeHandoffMessages(
    [makeHandoff({ id: 2, createdAt: 2000, idempotencyKey: "k2" })],
    [
      makeHandoff({ id: 1, createdAt: 1000, idempotencyKey: "k1" }),
      makeHandoff({ id: 2, createdAt: 2000, idempotencyKey: "k2" }), // duplicate
      makeHandoff({ id: 3, workflowId: 99, idempotencyKey: "other-wf" }), // foreign workflow
      makeHandoff({ id: 4, executionId: 101, idempotencyKey: "other-exec" }), // other execution
    ],
    42,
    100,
  );

  assert.deepEqual(
    merged.map((m) => m.idempotencyKey),
    ["k1", "k2"],
  );
  assert.ok(formatHandoffPayloadPreview('{"a":1}')?.includes('"a": 1'));
  assert.equal(formatHandoffPayloadPreview(null), null);
});

test("connectWebSocket subscribes to authenticated agent-messages topics, deduplicates, and rejects missing token", () => {
  const states: string[] = [];
  connectWebSocket(
    () => {},
    () => {},
    {
      token: undefined,
      workflowId: 42,
      onAgentMessage: () => {},
      onConnectionStateChange: (s) => states.push(s),
    },
  );
  assert.deepEqual(states, ["disconnected"]);

  const subscribedDestinations: string[] = [];
  const handlers = new Map<string, (msg: IMessage) => void>();
  const received: AgentMessage[] = [];

  const disconnect = connectWebSocket(
    () => {},
    () => {},
    {
      token: "jwt-test-token",
      workflowId: 42,
      onAgentMessage: (msg) => received.push(msg),
      clientFactory: (config) => {
        const fakeClient = {
          activate: () => {
            config?.onConnect?.({} as never);
          },
          deactivate: () => Promise.resolve(),
          subscribe: (dest: string, cb: (msg: IMessage) => void) => {
            subscribedDestinations.push(dest);
            handlers.set(dest, cb);
            return { unsubscribe: () => {} };
          },
        } as unknown as Client;
        return fakeClient;
      },
    },
  );

  assert.ok(subscribedDestinations.includes("/user/queue/agent-messages"));
  assert.ok(
    subscribedDestinations.includes("/topic/workflows/42/agent-messages"),
  );

  const handler = handlers.get("/topic/workflows/42/agent-messages");
  assert.ok(handler);
  const framePayload = JSON.stringify({
    ...makeHandoff(),
    userId: 777,
  });
  handler({ body: framePayload } as IMessage);
  handler({ body: framePayload } as IMessage); // duplicate idempotencyKey

  assert.equal(received.length, 1);
  assert.equal(received[0].fromAgentKey, "researcher-1");
  assert.equal(
    Object.prototype.hasOwnProperty.call(received[0], "userId"),
    false,
  );
  disconnect();
});
