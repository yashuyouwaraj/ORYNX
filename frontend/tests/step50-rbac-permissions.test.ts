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
import {
  extractHttpStatus,
  parsePositiveUserId,
  sanitizeDisplayText,
  validateRoleUpdateInput,
} from "../src/utils/organizationHelpers.ts";
import {
  BACKEND_CAPABILITY_MATRIX,
  BACKEND_ROLES,
  inferLatestRoleFromAudit,
} from "../src/utils/rbacHelpers.ts";

test("BACKEND_ROLES and BACKEND_CAPABILITY_MATRIX reflect actual two-role backend enforcement", () => {
  assert.deepEqual(
    BACKEND_ROLES.map((r) => r.role),
    ["USER", "ADMIN"],
  );
  assert.deepEqual(
    BACKEND_ROLES.map((r) => r.authority),
    ["ROLE_USER", "ROLE_ADMIN"],
  );

  const adminRows = BACKEND_CAPABILITY_MATRIX.filter(
    (row) => row.adminAccess === "Allowed (ADMIN)",
  );
  assert.equal(adminRows.length, 3);
  assert.ok(adminRows.every((row) => row.userAccess === "Denied (403)"));

  const tenantRows = BACKEND_CAPABILITY_MATRIX.filter(
    (row) => row.userAccess === "Own resources (userId)",
  );
  assert.equal(tenantRows.length, 4);
});

test("inferLatestRoleFromAudit handles empty and populated audit histories without fabricating data", () => {
  assert.equal(inferLatestRoleFromAudit([]), null);

  const inferred = inferLatestRoleFromAudit([
    {
      id: 1,
      targetUserId: 7,
      targetEmail: "u7@orynx.dev",
      previousRole: "USER",
      newRole: "ADMIN",
      initiatedBy: "admin:1",
      action: "ROLE_UPDATED",
      reason: "Promotion",
      createdAt: "2026-11-01T10:00:00Z",
    },
    {
      id: 2,
      targetUserId: 7,
      targetEmail: "u7@orynx.dev",
      previousRole: "ADMIN",
      newRole: "USER",
      initiatedBy: "admin:1",
      action: "ROLE_UPDATED",
      reason: "Rotation",
      createdAt: "2026-12-01T10:00:00Z",
    },
  ]);

  assert.deepEqual(inferred, {
    role: "USER",
    email: "u7@orynx.dev",
    updatedAt: "2026-12-01T10:00:00Z",
  });
});

test("navigation exposes /permissions and resolves Governance route context", () => {
  assert.ok(PRIMARY_NAV_ITEMS.some((item) => item.href === "/permissions"));
  assert.deepEqual(resolveRouteContext("/permissions"), {
    title: "RBAC & Permissions",
    section: "Governance",
  });
});

test("RBAC validation, sanitization, and 401/403 API contract enforcement", async () => {
  assert.ok("error" in validateRoleUpdateInput("-1", "ADMIN", "test"));
  assert.ok("error" in validateRoleUpdateInput("3", "SUPERUSER", "test"));
  assert.ok("error" in validateRoleUpdateInput("3", "USER", ""));
  assert.deepEqual(validateRoleUpdateInput("3", "USER", "Demote"), {
    userId: 3,
    role: "USER",
    reason: "Demote",
  });

  const scrubbed = sanitizeDisplayText(
    "403 for Bearer tok.123.abc on /api/v1/admin/auth",
  );
  assert.equal(scrubbed.includes("tok.123.abc"), false);
  assert.ok(scrubbed.includes("Bearer [REDACTED]"));

  const {
    verifyAdminAccess,
    getUserRoleAudit,
    updateUserRole,
    revokeUserTokens,
  } = await import("../src/services/api.ts");
  const originalFetch = globalThis.fetch;

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const headers = (init?.headers ?? {}) as Record<string, string>;
    assert.ok(headers["traceparent"]);
    assert.ok(headers["X-Correlation-ID"]);
    assert.equal(headers["Authorization"], "Bearer admin-jwt");

    if (url.endsWith("/api/v1/users/admin")) {
      return new Response(JSON.stringify({ message: "Forbidden" }), {
        status: 403,
      });
    }
    if (url.includes("/role-audit")) {
      return new Response(JSON.stringify({ message: "Unauthorized" }), {
        status: 401,
      });
    }
    if (url.includes("/role")) {
      return new Response(
        JSON.stringify({
          success: true,
          message: "ok",
          data: {
            id: 10,
            targetUserId: 3,
            targetEmail: "u3@orynx.dev",
            previousRole: "USER",
            newRole: "ADMIN",
            initiatedBy: "admin:1",
            action: "ROLE_UPDATED",
            reason: "Ops",
            createdAt: "2026-12-01T12:00:00Z",
          },
        }),
        { status: 200 },
      );
    }
    return new Response(
      JSON.stringify({
        success: true,
        message: "ok",
        data: { userId: 3, tokensValidAfter: "2026-12-01T12:01:00Z" },
      }),
      { status: 200 },
    );
  }) as typeof fetch;

  try {
    await assert.rejects(
      () => verifyAdminAccess("admin-jwt"),
      (err: unknown) => extractHttpStatus(err) === 403,
    );
    await assert.rejects(
      () => getUserRoleAudit(3, "admin-jwt"),
      (err: unknown) => extractHttpStatus(err) === 401,
    );
    const roleAudit = await updateUserRole(
      3,
      { role: "ADMIN", reason: "Ops" },
      "admin-jwt",
    );
    assert.equal(roleAudit.newRole, "ADMIN");
    const revoked = await revokeUserTokens(3, "Compromised", "admin-jwt");
    assert.equal(revoked.userId, 3);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("Audit remediation: out-of-order audit timestamps, safe user ID bounds, and URL credential redaction", () => {
  // Out-of-order audit rows must still select the newest timestamp
  const inferred = inferLatestRoleFromAudit([
    {
      id: 99,
      targetUserId: 5,
      targetEmail: "u5@orynx.dev",
      previousRole: "USER",
      newRole: "ADMIN",
      initiatedBy: "admin:1",
      action: "ROLE_UPDATED",
      reason: "Newer",
      createdAt: "2026-12-01T12:00:00Z",
    },
    {
      id: 100,
      targetUserId: 5,
      targetEmail: "u5@orynx.dev",
      previousRole: "ADMIN",
      newRole: "USER",
      initiatedBy: "admin:1",
      action: "ROLE_UPDATED",
      reason: "Older",
      createdAt: "2026-11-01T12:00:00Z",
    },
  ]);
  assert.equal(inferred?.role, "ADMIN");

  // parsePositiveUserId rejects unsafe integers and malformed values
  assert.equal(parsePositiveUserId("0"), null);
  assert.equal(parsePositiveUserId("-4"), null);
  assert.equal(parsePositiveUserId("999999999999999999999"), null);
  assert.equal(parsePositiveUserId(" 42 "), 42);

  // sanitizeDisplayText scrubs embedded URL credentials
  const scrubbedUrl = sanitizeDisplayText(
    "Failed connecting to https://opsuser:s3cr3tPass@internal.orynx.local:8081/api",
  );
  assert.equal(scrubbedUrl.includes("s3cr3tPass"), false);
  assert.ok(scrubbedUrl.includes("https://[REDACTED]@internal.orynx.local:8081/api"));
});
