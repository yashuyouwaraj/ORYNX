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
  decodeJwtClaims,
  extractHttpStatus,
  filterAndSortSecrets,
  isTokenExpired,
  sanitizeDisplayText,
  validateRoleUpdateInput,
  validateSecretInput,
} from "../src/utils/organizationHelpers.ts";

function buildMockJwt(payload: Record<string, unknown>): string {
  const header = Buffer.from(JSON.stringify({ alg: "RS256", typ: "JWT" })).toString(
    "base64url",
  );
  const body = Buffer.from(JSON.stringify(payload)).toString("base64url");
  return `${header}.${body}.sig`;
}

test("decodeJwtClaims and isTokenExpired decode claims safely and handle malformed tokens", () => {
  const futureExp = Math.floor(Date.now() / 1000) + 3600;
  const token = buildMockJwt({
    sub: "alice@orynx.dev",
    userId: 42,
    role: "ADMIN",
    iss: "orynx-auth",
    aud: "orynx-platform",
    iat: futureExp - 3600,
    exp: futureExp,
    jti: "jti-123",
  });

  const claims = decodeJwtClaims(token);
  assert.ok(claims);
  assert.equal(claims.subject, "alice@orynx.dev");
  assert.equal(claims.userId, 42);
  assert.equal(claims.role, "ADMIN");
  assert.equal(claims.issuer, "orynx-auth");
  assert.equal(claims.audience, "orynx-platform");
  assert.equal(claims.jti, "jti-123");
  assert.equal(isTokenExpired(claims), false);

  const expiredToken = buildMockJwt({
    sub: "expired@orynx.dev",
    userId: "7",
    exp: Math.floor(Date.now() / 1000) - 60,
  });
  const expiredClaims = decodeJwtClaims(expiredToken);
  assert.ok(expiredClaims);
  assert.equal(expiredClaims.userId, 7);
  assert.equal(isTokenExpired(expiredClaims), true);

  assert.equal(decodeJwtClaims("not-a-jwt"), null);
  assert.equal(decodeJwtClaims(undefined), null);
});

test("sanitizeDisplayText scrubs control characters and inline secrets", () => {
  const dirty = "Error:\nBearer abc.def.ghi secret=topsecret123 password=hunter2";
  const cleaned = sanitizeDisplayText(dirty);
  assert.equal(cleaned.includes("abc.def.ghi"), false);
  assert.equal(cleaned.includes("topsecret123"), false);
  assert.equal(cleaned.includes("hunter2"), false);
  assert.ok(cleaned.includes("Bearer [REDACTED]"));
  assert.ok(cleaned.includes("secret=[REDACTED]"));
  assert.equal(sanitizeDisplayText(null), "");
});

test("filterAndSortSecrets filters and sorts deterministically", () => {
  const secrets = [
    {
      id: 1,
      secretKey: "Z_KEY",
      keyVersion: 1,
      createdAt: "2026-01-01T00:00:00Z",
      updatedAt: "2026-01-02T00:00:00Z",
    },
    {
      id: 2,
      secretKey: "A_KEY",
      keyVersion: 2,
      createdAt: "2026-01-01T00:00:00Z",
      updatedAt: "2026-01-05T00:00:00Z",
    },
  ];

  assert.deepEqual(
    filterAndSortSecrets(secrets, "", "key_asc").map((s) => s.secretKey),
    ["A_KEY", "Z_KEY"],
  );
  assert.deepEqual(
    filterAndSortSecrets(secrets, "", "key_desc").map((s) => s.secretKey),
    ["Z_KEY", "A_KEY"],
  );
  assert.deepEqual(
    filterAndSortSecrets(secrets, "", "updated_desc").map((s) => s.secretKey),
    ["A_KEY", "Z_KEY"],
  );
  assert.equal(filterAndSortSecrets(secrets, "a_key", "key_asc").length, 1);
  assert.equal(filterAndSortSecrets(secrets, "1", "key_asc")[0]?.id, 1);
});

test("validateSecretInput and validateRoleUpdateInput enforce backend constraints", () => {
  assert.ok(validateSecretInput("", "val"));
  assert.ok(validateSecretInput("bad key!", "val"));
  assert.ok(validateSecretInput("GOOD_KEY", "  "));
  assert.equal(validateSecretInput("SLACK_TOKEN.prod", "s3cr3t"), null);

  assert.ok("error" in validateRoleUpdateInput("abc", "ADMIN", "promote"));
  assert.ok("error" in validateRoleUpdateInput("0", "ADMIN", "promote"));
  assert.ok("error" in validateRoleUpdateInput("5", "OWNER", "promote"));
  assert.ok("error" in validateRoleUpdateInput("5", "ADMIN", "  "));
  assert.deepEqual(validateRoleUpdateInput("5", "admin", "Ops promotion"), {
    userId: 5,
    role: "ADMIN",
    reason: "Ops promotion",
  });
});

test("extractHttpStatus extracts status from error objects and messages", () => {
  const errWithProp = Object.assign(new Error("fail"), { status: 403 });
  assert.equal(extractHttpStatus(errWithProp), 403);
  assert.equal(
    extractHttpStatus(new Error("Request failed (status=401, traceId=1)")),
    401,
  );
  assert.equal(extractHttpStatus(new Error("network down")), null);
});

test("navigation exposes /organization and resolves Governance route context", () => {
  assert.ok(PRIMARY_NAV_ITEMS.some((item) => item.href === "/organization"));
  assert.deepEqual(resolveRouteContext("/organization"), {
    title: "Tenant & Organization",
    section: "Governance",
  });
});

test("Step 49 API functions send correlation/auth headers and preserve HTTP errors", async () => {
  const {
    createOrUpdateTenantSecret,
    deleteTenantSecret,
    getSigningKeyMetadata,
    getTenantSecrets,
    getUserRoleAudit,
    revokeUserTokens,
    updateUserRole,
    verifyAdminAccess,
    verifyUserProfile,
  } = await import("../src/services/api.ts");
  const originalFetch = globalThis.fetch;
  const calls: Array<{ url: string; method: string; auth?: string }> = [];

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = init?.method ?? "GET";
    const headers = (init?.headers ?? {}) as Record<string, string>;
    calls.push({ url, method, auth: headers["Authorization"] });
    assert.ok(headers["traceparent"]);
    assert.ok(headers["X-Correlation-ID"]);

    if (url.endsWith("/api/v1/users/admin")) {
      return new Response(JSON.stringify({ message: "Forbidden" }), {
        status: 403,
      });
    }
    if (method === "DELETE") {
      return new Response(null, { status: 204 });
    }
    if (url.includes("/api/v1/secrets")) {
      return new Response(
        JSON.stringify(
          method === "POST"
            ? {
                id: 9,
                secretKey: "API_KEY",
                keyVersion: 1,
                createdAt: "2026-01-01T00:00:00Z",
                updatedAt: "2026-01-01T00:00:00Z",
              }
            : [],
        ),
        { status: method === "POST" ? 201 : 200 },
      );
    }
    if (url.includes("/api/v1/admin/auth/users/2/role-audit")) {
      return new Response(
        JSON.stringify({ success: true, message: "ok", data: [] }),
        { status: 200 },
      );
    }
    if (url.includes("/api/v1/admin/auth/users/2/role")) {
      return new Response(
        JSON.stringify({
          success: true,
          message: "ok",
          data: {
            id: 1,
            targetUserId: 2,
            targetEmail: "u2@orynx.dev",
            previousRole: "USER",
            newRole: "ADMIN",
            initiatedBy: "admin:1",
            action: "ROLE_UPDATED",
            reason: "Ops",
            createdAt: "2026-01-01T00:00:00Z",
          },
        }),
        { status: 200 },
      );
    }
    if (url.includes("/api/v1/admin/auth/users/2/revoke")) {
      return new Response(
        JSON.stringify({
          success: true,
          message: "ok",
          data: { userId: 2, tokensValidAfter: "2026-01-01T00:00:00Z" },
        }),
        { status: 200 },
      );
    }
    if (url.includes("/api/v1/admin/auth/keys")) {
      return new Response(
        JSON.stringify({
          success: true,
          message: "ok",
          data: { activeKid: "kid-1", verificationKids: ["kid-1"] },
        }),
        { status: 200 },
      );
    }
    return new Response(
      JSON.stringify({ success: true, message: "ok", data: "Welcome" }),
      { status: 200 },
    );
  }) as typeof fetch;

  try {
    const profile = await verifyUserProfile("tok-1");
    assert.equal(profile.success, true);

    await assert.rejects(() => verifyAdminAccess("tok-1"), (err: unknown) => {
      return extractHttpStatus(err) === 403;
    });

    assert.deepEqual(await getTenantSecrets("tok-1"), []);
    const created = await createOrUpdateTenantSecret(
      { secretKey: "API_KEY", value: "abc" },
      "tok-1",
    );
    assert.equal(created.secretKey, "API_KEY");
    await deleteTenantSecret(9, "tok-1");

    assert.deepEqual(await getUserRoleAudit(2, "tok-1"), []);
    const updated = await updateUserRole(
      2,
      { role: "ADMIN", reason: "Ops" },
      "tok-1",
    );
    assert.equal(updated.newRole, "ADMIN");
    const revoked = await revokeUserTokens(2, "Audit", "tok-1");
    assert.equal(revoked.userId, 2);
    const keys = await getSigningKeyMetadata("tok-1");
    assert.equal(keys.activeKid, "kid-1");

    assert.ok(calls.every((c) => c.auth === "Bearer tok-1"));
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("Audit remediation: secret length/byte bounds, JWT/PEM redaction, and 401 status preservation", async () => {
  // SecretService.java enforces max 64-char key and 8192 UTF-8 byte value
  assert.ok(validateSecretInput("A".repeat(65), "valid"));
  assert.equal(validateSecretInput("A".repeat(64), "valid"), null);
  assert.ok(validateSecretInput("VALID_KEY", "x".repeat(8193)));
  assert.equal(validateSecretInput("VALID_KEY", "x".repeat(8192)), null);

  // sanitizeDisplayText scrubs raw JWTs and PEM private key blocks
  const jwt = buildMockJwt({ sub: "u@orynx.dev", userId: 1 });
  const scrubbedJwt = sanitizeDisplayText(`Auth failed for ${jwt}`);
  assert.equal(scrubbedJwt.includes(jwt), false);
  assert.ok(scrubbedJwt.includes("[REDACTED_JWT]"));

  const pem = "-----BEGIN PRIVATE KEY-----MIIEvQIBADANBg-----END PRIVATE KEY-----";
  const scrubbedPem = sanitizeDisplayText(`Key error: ${pem}`);
  assert.equal(scrubbedPem.includes("MIIEvQIBADANBg"), false);
  assert.ok(scrubbedPem.includes("[REDACTED_KEY]"));

  // decodeJwtClaims handles non-finite numbers and unicode safely
  const unicodeJwt = buildMockJwt({ sub: "ünîcødé@orynx.dev", userId: "not-num" });
  const decoded = decodeJwtClaims(unicodeJwt);
  assert.ok(decoded);
  assert.equal(decoded.subject, "ünîcødé@orynx.dev");
  assert.equal(decoded.userId, null);

  // fetchWithCorrelation preserves .status on 401 responses
  const { verifyUserProfile } = await import("../src/services/api.ts");
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async () =>
    new Response(JSON.stringify({ message: "Unauthorized" }), {
      status: 401,
    })) as typeof fetch;
  try {
    await assert.rejects(
      () => verifyUserProfile("expired-tok"),
      (err: unknown) =>
        err instanceof Error &&
        (err as Error & { status?: number }).status === 401 &&
        extractHttpStatus(err) === 401,
    );
  } finally {
    globalThis.fetch = originalFetch;
  }
});
