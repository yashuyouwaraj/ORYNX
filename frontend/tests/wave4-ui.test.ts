import assert from "node:assert/strict";
import test from "node:test";
import { resolveRouteContext } from "../src/components/shell/navigation.ts";

test("intelligence route resolves cleanly in navigation context", () => {
  assert.deepEqual(resolveRouteContext("/intelligence"), {
    title: "World Intelligence",
    section: "Telemetry",
  });
});
