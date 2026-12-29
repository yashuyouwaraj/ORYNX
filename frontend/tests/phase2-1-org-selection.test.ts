import assert from "node:assert/strict";
import { describe, it } from "node:test";

import type { MyEnterpriseOrg } from "../src/types/enterprise.ts";
import {
  formatOrgErrorMessage,
  resolveOrgSelectionState,
  validateOrgSelectionForCreate,
} from "../src/utils/orgSelectionHelpers.ts";

const ORG_A: MyEnterpriseOrg = {
  orgRefId: 10,
  orgKey: "org-a",
  displayName: "Org Alpha",
  status: "ACTIVE",
  role: "ORGANIZATION_OWNER",
  updatedAt: 1000,
};

const ORG_B: MyEnterpriseOrg = {
  orgRefId: 20,
  orgKey: "org-b",
  displayName: "Org Beta",
  status: "ACTIVE",
  role: "ORGANIZATION_ADMIN",
  updatedAt: 2000,
};

const ORG_SUSP: MyEnterpriseOrg = {
  orgRefId: 30,
  orgKey: "org-susp",
  displayName: "Suspended Org",
  status: "SUSPENDED",
  role: "ORGANIZATION_OWNER",
  updatedAt: 3000,
};

describe("Phase 2.1 multi-org selection helpers", () => {
  it("auto-selects when exactly one ACTIVE org exists", () => {
    const state = resolveOrgSelectionState([ORG_A, ORG_SUSP], "");
    assert.equal(state.activeOrgs.length, 1);
    assert.equal(state.selectedOrgKey, "org-a");
    assert.equal(state.requiresSelection, false);
    assert.equal(validateOrgSelectionForCreate([ORG_A, ORG_SUSP], "org-a"), null);
  });

  it("requires explicit selection when multiple ACTIVE orgs exist", () => {
    const state = resolveOrgSelectionState([ORG_A, ORG_B], "");
    assert.equal(state.activeOrgs.length, 2);
    assert.equal(state.selectedOrgKey, "");
    assert.equal(state.requiresSelection, true);
    const err = validateOrgSelectionForCreate([ORG_A, ORG_B], "");
    assert.ok(err && err.includes("Select an active organization"));
  });

  it("allows legacy no-org creation and rejects spoofed foreign orgKey", () => {
    const state = resolveOrgSelectionState([], "");
    assert.equal(state.selectedOrgKey, "");
    assert.equal(state.requiresSelection, false);
    assert.equal(validateOrgSelectionForCreate([], ""), null);
    assert.ok(validateOrgSelectionForCreate([], "foreign-org"));
  });

  it("rejects suspended org selection and switching", () => {
    const state = resolveOrgSelectionState([ORG_A, ORG_SUSP], "org-susp");
    assert.equal(state.selectedOrgKey, "org-a");
    const err = validateOrgSelectionForCreate([ORG_A, ORG_SUSP], "org-susp");
    assert.ok(err && err.toLowerCase().includes("suspended"));
  });

  it("preserves explicit switching between valid active orgs", () => {
    const switched = resolveOrgSelectionState([ORG_A, ORG_B], "org-b");
    assert.equal(switched.selectedOrgKey, "org-b");
    assert.equal(validateOrgSelectionForCreate([ORG_A, ORG_B], "org-b"), null);
    const invalid = validateOrgSelectionForCreate([ORG_A, ORG_B], "org-c");
    assert.ok(invalid && invalid.includes("not available"));
  });

  it("formats failed org loading and membership errors clearly", () => {
    assert.match(
      formatOrgErrorMessage(Object.assign(new Error("unauth"), { status: 401 }), "fallback"),
      /401/,
    );
    assert.match(
      formatOrgErrorMessage(Object.assign(new Error("Not an active member"), { status: 403 }), "fallback"),
      /active member/i,
    );
    assert.match(
      formatOrgErrorMessage(new Error("orgKey is required when user belongs to multiple active organizations"), "fallback"),
      /Select an active organization/,
    );
    assert.match(
      formatOrgErrorMessage(new Error("Organization is suspended: org-susp"), "fallback"),
      /suspended/i,
    );
  });
});
