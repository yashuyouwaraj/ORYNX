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

const {
  createSchedule,
  getSchedulesPage,
  getScheduleById,
  updateSchedule,
  deleteSchedule,
  triggerScheduleLifecycle,
  getScheduleExecutionsPage,
  getScheduleNextFire,
  previewCronSchedule,
} = await import("../src/services/api.ts");

test("Step 57 schedule API client calls expected endpoints and unwraps responses", async () => {
  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; method: string; body?: string }> = [];

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = init?.method ?? "GET";
    const body = typeof init?.body === "string" ? init.body : undefined;
    calls.push({ url, method, body });

    if (url.endsWith("/api/v1/schedules") && method === "POST") {
      return new Response(
        JSON.stringify({ id: 10, name: "Nightly", cronExpression: "0 0 2 * * *", timezone: "UTC" }),
        { status: 201, headers: { "Content-Type": "application/json" } },
      );
    }
    if (url.includes("/api/v1/schedules?page=0&size=20")) {
      return new Response(
        JSON.stringify({ content: [{ id: 10, name: "Nightly" }], totalElements: 1, totalPages: 1 }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    }
    if (url.includes("/api/v1/schedules/preview")) {
      return new Response(
        JSON.stringify({ cronExpression: "0 0 9 * * *", timezone: "Asia/Kolkata", upcomingFireTimes: [1767225600000] }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    }
    if (url.endsWith("/api/v1/schedules/10") && method === "DELETE") {
      return new Response(null, { status: 204 });
    }
    return new Response(
      JSON.stringify({ id: 10, paused: true, content: [], upcomingFireTimes: [] }),
      { status: 200, headers: { "Content-Type": "application/json" } },
    );
  }) as typeof fetch;

  try {
    const created = await createSchedule(
      {
        workflowId: 5,
        name: "Nightly",
        cronExpression: "0 2 * * *",
        timezone: "UTC",
      },
      "jwt-token",
    );
    assert.equal(created.id, 10);

    const page = await getSchedulesPage("jwt-token", 0, 20);
    assert.equal(page.content.length, 1);

    const preview = await previewCronSchedule("0 0 9 * * *", "Asia/Kolkata", 5, "jwt-token");
    assert.equal(preview.upcomingFireTimes.length, 1);

    await getScheduleById(10, "jwt-token");
    await updateSchedule(
      10,
      {
        name: "Nightly Updated",
        cronExpression: "0 0 3 * * *",
        timezone: "UTC",
        versionPolicy: "PINNED_VERSION",
        pinnedVersionNumber: 1,
        missedFirePolicy: "SKIP",
        concurrencyPolicy: "FORBID_OVERLAPPING",
        expectedVersion: 0,
      },
      "jwt-token",
    );
    await triggerScheduleLifecycle(10, "pause", "jwt-token");
    await getScheduleExecutionsPage(10, "jwt-token", 0, 20);
    await getScheduleNextFire(10, 5, "jwt-token");
    await deleteSchedule(10, "jwt-token");

    assert.equal(calls.length, 9);
    assert.equal(calls[0].method, "POST");
    assert.equal(calls[5].url.endsWith("/api/v1/schedules/10/pause"), true);
    assert.equal(calls[8].method, "DELETE");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("Step 57 API client propagates 409/400 status and safe server error details", async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async () =>
    new Response(
      JSON.stringify({ status: 409, error: "Schedule 10 version conflict" }),
      { status: 409, headers: { "Content-Type": "application/json" } },
    )) as typeof fetch;

  try {
    await assert.rejects(
      () =>
        updateSchedule(
          10,
          {
            name: "Conflict Test",
            cronExpression: "0 * * * * *",
            timezone: "UTC",
            versionPolicy: "CURRENT_VERSION_AT_FIRE_TIME",
            missedFirePolicy: "SKIP",
            concurrencyPolicy: "FORBID_OVERLAPPING",
            expectedVersion: 0,
          },
          "jwt-token",
        ),
      (err: Error & { status?: number }) =>
        err.status === 409 && err.message.includes("Schedule 10 version conflict"),
    );
  } finally {
    globalThis.fetch = originalFetch;
  }
});
