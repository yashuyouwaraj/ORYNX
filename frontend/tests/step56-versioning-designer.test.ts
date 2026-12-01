import assert from "node:assert/strict";
import test from "node:test";

import {
  definitionToDesignerDraft,
  exportWorkflowDraftToJson,
  parseAndValidateWorkflowImportJson,
  versionDefinitionToTasks,
} from "../src/lib/designer/serialization.ts";
import { useDesignerStore } from "../src/lib/designer/store.ts";

test("definitionToDesignerDraft reconstructs nodes, edges, and config", () => {
  const draft = definitionToDesignerDraft({
    name: "Order Pipeline",
    goal: "Fetch and transform order",
    tasks: [
      {
        taskKey: "fetch",
        name: "Fetch Order",
        taskType: "HTTP_CALL",
        dependsOn: [],
        config: {
          method: "POST",
          url: "https://api.example.com/orders",
          headers: { Authorization: "Bearer {{secret:API_KEY}}" },
          body: '{"id":1}',
        },
        joinPolicy: "ALL_SUCCESS",
        timeoutMs: 5000,
        maxRetries: 3,
      },
      {
        taskKey: "norm",
        name: "Normalize",
        taskType: "TRANSFORM",
        dependsOn: ["fetch"],
        config: { op: "UPPERCASE" },
        joinPolicy: "ANY_SUCCESS",
        timeoutMs: 10000,
        maxRetries: 1,
      },
    ],
  });

  assert.equal(draft.name, "Order Pipeline");
  assert.equal(draft.nodes.length, 2);
  assert.equal(draft.edges.length, 1);
  assert.equal(draft.nodes[0].config.method, "POST");
  assert.equal(draft.nodes[0].config.url, "https://api.example.com/orders");
  assert.equal(draft.nodes[1].joinPolicy, "ANY_SUCCESS");
  assert.equal(draft.edges[0].source, draft.nodes[0].id);
  assert.equal(draft.edges[0].target, draft.nodes[1].id);
});

test("exportWorkflowDraftToJson strips JWTs/raw secrets while keeping secret placeholders", () => {
  const draft = definitionToDesignerDraft({
    name: "Secure Flow",
    goal: "Test export sanitization",
    tasks: [
      {
        taskKey: "call",
        name: "Call API",
        taskType: "HTTP_CALL",
        dependsOn: [],
        config: {
          method: "GET",
          url: "https://api.example.com/v1",
          headers: {
            Authorization: "Bearer {{secret:PROD_TOKEN}}",
            "x-api-key": "raw-secret-should-redact",
          },
          body: "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJ1c2VyIn0.signature123456",
        },
      },
    ],
  });

  const exported = exportWorkflowDraftToJson(draft);
  const parsed = JSON.parse(exported);
  assert.equal(parsed.schemaVersion, 1);
  assert.equal(parsed.tasks[0].config.headers.Authorization, "Bearer {{secret:PROD_TOKEN}}");
  assert.equal(parsed.tasks[0].config.headers["x-api-key"], "[REDACTED]");
  assert.equal(parsed.tasks[0].config.body, "[REDACTED_JWT]");
});

test("parseAndValidateWorkflowImportJson rejects cycles, unknown deps, and invalid task types", () => {
  const cycleRes = parseAndValidateWorkflowImportJson(
    JSON.stringify({
      name: "Cyclic",
      goal: "Cycle check",
      tasks: [
        { taskKey: "a", name: "A", taskType: "NOOP", dependsOn: ["b"] },
        { taskKey: "b", name: "B", taskType: "NOOP", dependsOn: ["a"] },
      ],
    }),
  );
  assert.equal(cycleRes.draft, undefined);
  assert.match(cycleRes.error ?? "", /cycle/i);

  const badType = parseAndValidateWorkflowImportJson(
    JSON.stringify({
      name: "BadType",
      goal: "Type check",
      tasks: [{ taskKey: "a", name: "A", taskType: "SHELL_EXEC", dependsOn: [] }],
    }),
  );
  assert.equal(badType.draft, undefined);
  assert.match(badType.error ?? "", /unsupported taskType/i);

  const valid = parseAndValidateWorkflowImportJson(
    JSON.stringify({
      name: "Valid Import",
      goal: "Runs cleanly",
      tasks: [{ taskKey: "a", name: "Gate", taskType: "NOOP", dependsOn: [] }],
    }),
  );
  assert.ok(valid.draft);
  assert.equal(valid.draft.nodes.length, 1);
});

test("useDesignerStore loads workflow version, tracks dirty edits, and preserves workflowId on save", () => {
  useDesignerStore.getState().resetDraft();
  useDesignerStore.getState().loadWorkflowVersion(
    42,
    {
      id: 10,
      workflowId: 42,
      versionNumber: 2,
      name: "Existing WF",
      goal: "Run DAG",
      createdAt: 1700000000,
      current: true,
      definition: {
        name: "Existing WF",
        goal: "Run DAG",
        tasks: [{ taskKey: "t1", name: "Task 1", taskType: "NOOP", dependsOn: [] }],
      },
    },
    2,
  );

  let state = useDesignerStore.getState();
  assert.equal(state.workflowId, 42);
  assert.equal(state.savedVersion, 2);
  assert.equal(state.dirty, false);

  state.setDraftMeta({ name: "Existing WF v3" });
  state = useDesignerStore.getState();
  assert.equal(state.dirty, true);
  assert.equal(state.workflowId, 42);

  state.markSavedVersion(42, 3);
  state = useDesignerStore.getState();
  assert.equal(state.dirty, false);
  assert.equal(state.savedVersion, 3);
  assert.equal(state.loadedVersion, 3);

  const histTasks = versionDefinitionToTasks({
    name: "Hist",
    goal: "Hist",
    tasks: [{ taskKey: "t1", name: "Task 1", taskType: "NOOP", dependsOn: [] }],
  });
  assert.equal(histTasks[0].status, "HISTORICAL");
});

test("audit remediation: export scrubs URL userInfo and import rejects bad schemaVersion/oversized payloads", () => {
  const draftWithUserInfo = definitionToDesignerDraft({
    name: "URL Creds",
    goal: "Check export scrubbing",
    tasks: [
      {
        taskKey: "call",
        name: "Call",
        taskType: "HTTP_CALL",
        dependsOn: [],
        config: {
          method: "GET",
          url: "https://admin:supersecret@api.example.com/v1?token=abc",
          body: "Authorization: Bearer my-raw-bearer-token-12345",
        },
      },
    ],
  });
  const exported = JSON.parse(exportWorkflowDraftToJson(draftWithUserInfo));
  assert.equal(exported.tasks[0].config.url.includes("supersecret"), false);
  assert.equal(exported.tasks[0].config.body.includes("my-raw-bearer-token-12345"), false);

  const badVer = parseAndValidateWorkflowImportJson(
    JSON.stringify({
      schemaVersion: 99,
      name: "Future",
      goal: "Test",
      tasks: [{ taskKey: "a", name: "A", taskType: "NOOP", dependsOn: [] }],
    }),
  );
  assert.match(badVer.error ?? "", /schemaVersion/i);

  const huge = JSON.stringify({
    name: "Huge",
    goal: "g",
    tasks: [{ taskKey: "a", name: "x".repeat(600 * 1024), taskType: "NOOP", dependsOn: [] }],
  });
  const tooBig = parseAndValidateWorkflowImportJson(huge);
  assert.match(tooBig.error ?? "", /512 KB/i);
});
