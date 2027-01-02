import assert from "node:assert/strict";
import test from "node:test";
import {
  formatResolutionChain,
  trustTierLabel,
} from "../src/lib/marketplace/helpers.ts";

test("trustTierLabel formats plugin trust tiers clearly", () => {
  assert.equal(trustTierLabel("VERIFIED"), "Verified");
  assert.equal(trustTierLabel("ORG_PRIVATE"), "Org Private");
  assert.equal(trustTierLabel("UNTRUSTED"), "Untrusted");
});

test("formatResolutionChain joins Capability -> Skill -> Tool -> Runtime", () => {
  assert.equal(
    formatResolutionChain(["code.exec", "python.script", "python3", "python-sandbox-3.12"]),
    "code.exec -> python.script -> python3 -> python-sandbox-3.12",
  );
  assert.equal(formatResolutionChain([]), "No resolution chain available");
});
