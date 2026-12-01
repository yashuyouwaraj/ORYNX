import test from "node:test";
import assert from "node:assert/strict";
import * as nodeModule from "node:module";
import path from "node:path";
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
  PRIMARY_NAV_ITEMS,
  resolveRouteContext,
} from "../src/components/shell/navigation.ts";
import { WORKFLOW_TEMPLATES } from "../src/data/workflowTemplates.ts";
import { validateDesignerDraft } from "../src/lib/designer/validation.ts";

test("all WORKFLOW_TEMPLATES pass DagValidator rules and embed no hardcoded credentials", () => {
  assert.ok(WORKFLOW_TEMPLATES.length >= 6);
  const seenIds = new Set<string>();

  for (const tpl of WORKFLOW_TEMPLATES) {
    assert.equal(seenIds.has(tpl.id), false, `Duplicate template id: ${tpl.id}`);
    seenIds.add(tpl.id);

    const report = validateDesignerDraft(tpl.draft);
    assert.equal(
      report.valid,
      true,
      `Template ${tpl.id} failed validation: ${JSON.stringify(report.issues)}`,
    );
    assert.equal(tpl.taskSummaries.length, tpl.draft.nodes.length);

    // Ensure no template URL embeds credentials
    for (const node of tpl.draft.nodes) {
      if (node.taskType === "HTTP_CALL" && node.config.url) {
        assert.equal(node.config.url.includes("@"), false);
      }
    }
  }
});

test("filterAndSortTemplates filters by search/category and sorts deterministically", async () => {
  const { filterAndSortTemplates } = await import(
    "../src/utils/templateHelpers.ts"
  );
  const byCategory = filterAndSortTemplates(
    WORKFLOW_TEMPLATES,
    "",
    "Monitoring",
    "name_asc",
  );
  assert.equal(byCategory.length, 1);
  assert.equal(byCategory[0]?.id, "monitoring-alert-workflow");

  const byTag = filterAndSortTemplates(
    WORKFLOW_TEMPLATES,
    "retry-policy",
    "ALL",
    "name_asc",
  );
  assert.equal(byTag.length, 1);
  assert.equal(byTag[0]?.id, "resilient-multi-step-processing");

  const empty = filterAndSortTemplates(
    WORKFLOW_TEMPLATES,
    "nonexistent-xyz-999",
    "ALL",
    "name_asc",
  );
  assert.equal(empty.length, 0);

  const asc = filterAndSortTemplates(WORKFLOW_TEMPLATES, "", "ALL", "tasks_asc");
  const desc = filterAndSortTemplates(
    WORKFLOW_TEMPLATES,
    "",
    "ALL",
    "tasks_desc",
  );
  assert.ok(asc[0]!.draft.nodes.length <= asc[asc.length - 1]!.draft.nodes.length);
  assert.ok(
    desc[0]!.draft.nodes.length >= desc[desc.length - 1]!.draft.nodes.length,
  );
});

test("buildDraftFromTemplate validates inputs, overrides URL/timeout, and rejects invalid DAGs", async () => {
  const { buildDraftFromTemplate, serializeDraftToWorkflowPayload } =
    await import("../src/utils/templateHelpers.ts");
  const apiTpl = WORKFLOW_TEMPLATES.find((t) => t.id === "api-data-pipeline")!;

  assert.ok(
    buildDraftFromTemplate(apiTpl, { name: " ", goal: "Valid goal" }).error,
  );
  assert.ok(
    buildDraftFromTemplate(apiTpl, { name: "Valid", goal: " " }).error,
  );
  assert.ok(
    buildDraftFromTemplate(apiTpl, {
      name: "Valid",
      goal: "Valid",
      timeoutOverrideMs: "50",
    }).error,
  );
  assert.ok(
    buildDraftFromTemplate(apiTpl, {
      name: "Valid",
      goal: "Valid",
      primaryUrlOverride: "https://user:pass@evil.example.com/api",
    }).error,
  );

  const ok = buildDraftFromTemplate(apiTpl, {
    name: "Custom Sync",
    goal: "Sync production records",
    primaryUrlOverride: "https://api.prod.example.com/records",
    timeoutOverrideMs: "45000",
  });
  assert.equal(ok.error, undefined);
  assert.equal(ok.draft.name, "Custom Sync");
  assert.equal(
    ok.draft.nodes[0]?.config.url,
    "https://api.prod.example.com/records",
  );
  assert.equal(ok.draft.nodes[0]?.timeoutMs, 45_000);

  const payload = serializeDraftToWorkflowPayload(
    ok.draft,
    "2026-12-31T10:00:00",
  );
  assert.equal(payload.name, "Custom Sync");
  assert.equal(payload.scheduledAt, "2026-12-31T10:00:00");
  assert.equal(payload.tasks.length, 4);
  assert.deepEqual(payload.tasks[1]?.dependsOn, ["fetch_records"]);
});

test("navigation exposes /templates and createWorkflow submits template payload with correlation headers", async () => {
  assert.ok(PRIMARY_NAV_ITEMS.some((item) => item.href === "/templates"));
  assert.deepEqual(resolveRouteContext("/templates"), {
    title: "Workflow Templates",
    section: "Authoring",
  });

  const { createWorkflow } = await import("../src/services/api.ts");
  const { buildDraftFromTemplate, serializeDraftToWorkflowPayload } =
    await import("../src/utils/templateHelpers.ts");
  const originalFetch = globalThis.fetch;
  const tpl = WORKFLOW_TEMPLATES[0]!;
  const built = buildDraftFromTemplate(tpl, {
    name: "My Template Run",
    goal: "Run from template",
  });
  const payload = serializeDraftToWorkflowPayload(built.draft);

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const headers = (init?.headers ?? {}) as Record<string, string>;
    assert.ok(url.endsWith("/api/v1/workflows"));
    assert.equal(init?.method, "POST");
    assert.equal(headers["Authorization"], "Bearer tpl-jwt");
    assert.ok(headers["traceparent"]);
    assert.ok(headers["X-Correlation-ID"]);
    return new Response(
      JSON.stringify({ id: 501, name: payload.name, status: "CREATED" }),
      { status: 201 },
    );
  }) as typeof fetch;

  try {
    const created = await createWorkflow(payload, "tpl-jwt");
    assert.equal(created.id, 501);
  } finally {
    globalThis.fetch = originalFetch;
  }
});
