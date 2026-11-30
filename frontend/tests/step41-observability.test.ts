import assert from "node:assert/strict";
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

const { getObservabilityOverview, getTraceCorrelation } = await import(
  "../src/services/api.ts"
);

test("getObservabilityOverview and getTraceCorrelation propagate traceparent and Bearer auth", async () => {
  const originalFetch = globalThis.fetch;
  const captured: Array<{ url: string; auth: string; traceparent: string; corr: string }> = [];

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const headers = new Headers(init?.headers);
    captured.push({
      url,
      auth: headers.get("Authorization") ?? "",
      traceparent: headers.get("traceparent") ?? "",
      corr: headers.get("X-Correlation-ID") ?? "",
    });
    if (url.includes("/observability/overview")) {
      return new Response(
        JSON.stringify({
          environment: "local",
          tracingAgentEnabled: false,
          otlpProtocol: "grpc",
          samplingStrategy: "parentbased_traceidratio",
          totalWorkflows: 2,
          runningWorkflows: 1,
          completedWorkflows: 1,
          failedWorkflows: 0,
          totalEvents: 5,
          tracedEvents: 5,
          failureEvents: 0,
          services: [],
        }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    }
    return new Response(
      JSON.stringify({
        traceId: "4bf92f3577b34da6a3ce929d0e0e4736",
        workflowIds: [7],
        executionIds: [11],
        taskIds: [21],
        servicesInvolved: ["orchestrator-service"],
        eventCount: 1,
        errorCount: 0,
        startTimestamp: 1000,
        endTimestamp: 1200,
        durationMs: 200,
        correlatedEvents: [],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } },
    );
  }) as typeof fetch;

  try {
    const overview = await getObservabilityOverview("jwt-obs-token");
    assert.equal(overview.totalWorkflows, 2);

    const trace = await getTraceCorrelation(
      "4bf92f3577b34da6a3ce929d0e0e4736",
      "jwt-obs-token",
    );
    assert.equal(trace.durationMs, 200);
    assert.equal(captured.length, 2);
    assert.match(captured[0].url, /\/api\/v1\/observability\/overview$/);
    assert.match(
      captured[1].url,
      /\/api\/v1\/observability\/traces\/4bf92f3577b34da6a3ce929d0e0e4736$/,
    );
    for (const req of captured) {
      assert.equal(req.auth, "Bearer jwt-obs-token");
      assert.match(req.traceparent, /^00-[0-9a-f]{32}-[0-9a-f]{16}-01$/);
      assert.ok(req.corr.length > 0);
    }
  } finally {
    globalThis.fetch = originalFetch;
  }
});
