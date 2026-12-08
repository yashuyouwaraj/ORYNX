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
    if (
      specifier.startsWith("./") &&
      !specifier.endsWith(".ts") &&
      context &&
      typeof context === "object" &&
      "parentURL" in context
    ) {
      const parentUrl = (context as { parentURL?: string }).parentURL;
      if (parentUrl && parentUrl.startsWith("file://")) {
        const target = path.resolve(
          path.dirname(fileURLToPath(parentUrl)),
          `${specifier}.ts`,
        );
        return { shortCircuit: true, url: pathToFileURL(target).href };
      }
    }
    return nextResolve(specifier, context);
  },
});

import {
  decodeJwtProfile,
  getActiveAuthToken,
  isTokenExpired,
  sanitizeRedirectPath,
  validateAuthCredentials,
} from "../src/lib/auth/session.ts";

test("validateAuthCredentials enforces email and registration password policy", () => {
  assert.equal(
    validateAuthCredentials("", "secret123", "login"),
    "Email is required.",
  );
  assert.equal(
    validateAuthCredentials("not-an-email", "secret123", "login"),
    "Enter a valid email address.",
  );
  assert.equal(
    validateAuthCredentials("user@orynx.io", "short", "register"),
    "Password must be at least 8 characters long.",
  );
  assert.equal(
    validateAuthCredentials("user@orynx.io", "a".repeat(73), "register"),
    "Password must not exceed 72 UTF-8 bytes.",
  );
  assert.equal(
    validateAuthCredentials("user@orynx.io", "validPass123", "register"),
    null,
  );
});

test("decodeJwtProfile extracts sub and role safely", () => {
  const payload = Buffer.from(
    JSON.stringify({ sub: "admin@orynx.io", role: "ADMIN" }),
  ).toString("base64url");
  const fakeJwt = `header.${payload}.sig`;
  assert.deepEqual(decodeJwtProfile(fakeJwt), {
    email: "admin@orynx.io",
    role: "ADMIN",
  });
  assert.deepEqual(decodeJwtProfile("malformed"), {
    email: null,
    role: null,
  });
});

test("sanitizeRedirectPath prevents open redirects and isTokenExpired checks exp claim", () => {
  assert.equal(sanitizeRedirectPath("/workflows"), "/workflows");
  assert.equal(sanitizeRedirectPath("/designer?workflowId=4"), "/designer?workflowId=4");
  assert.equal(sanitizeRedirectPath("https://evil.example"), "/");
  assert.equal(sanitizeRedirectPath("//evil.example"), "/");
  assert.equal(sanitizeRedirectPath(null), "/");

  const expiredPayload = Buffer.from(JSON.stringify({ exp: 1000 })).toString("base64url");
  const validPayload = Buffer.from(JSON.stringify({ exp: 9999999999 })).toString("base64url");
  const expiredJwt = `h.${expiredPayload}.s`;
  const validJwt = `h.${validPayload}.s`;
  assert.equal(isTokenExpired(expiredJwt, 2000), true);
  assert.equal(isTokenExpired(validJwt, 2000), false);
  assert.equal(isTokenExpired(null, 2000), true);

  assert.equal(getActiveAuthToken(null, 2000), null);
  assert.equal(getActiveAuthToken(undefined, 2000), null);
  assert.equal(getActiveAuthToken(expiredJwt, 2000), null);
  assert.equal(getActiveAuthToken(validJwt, 2000), validJwt);
});

test("registerUser, loginUser, and logoutUser call backend auth endpoints with correlation headers", async () => {
  const { loginUser, logoutUser, registerUser } = await import(
    "../src/services/api.ts"
  );
  const originalFetch = globalThis.fetch;
  const calls: Array<{
    url: string;
    method?: string;
    headers?: Record<string, string>;
    body?: string;
  }> = [];

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const headers = (init?.headers ?? {}) as Record<string, string>;
    calls.push({
      url,
      method: init?.method,
      headers,
      body: typeof init?.body === "string" ? init.body : undefined,
    });

    if (url.endsWith("/api/v1/users/register")) {
      return new Response(
        JSON.stringify({
          success: true,
          message: "User registered successfully",
          data: { id: 1, email: "op@orynx.io", role: "USER" },
        }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    }
    if (url.endsWith("/api/v1/users/login")) {
      return new Response(
        JSON.stringify({
          success: true,
          message: "Login successful",
          data: "jwt-token-123",
        }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    }
    if (url.endsWith("/api/v1/users/logout")) {
      return new Response(
        JSON.stringify({
          success: true,
          message: "Logout successful",
          data: "Token revoked",
        }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    }
    return new Response("Not Found", { status: 404 });
  }) as typeof fetch;

  try {
    const user = await registerUser({
      email: "op@orynx.io",
      password: "validPass123",
    });
    assert.equal(user.email, "op@orynx.io");

    const token = await loginUser({
      email: "op@orynx.io",
      password: "validPass123",
    });
    assert.equal(token, "jwt-token-123");

    await logoutUser(token);

    assert.equal(calls.length, 3);
    assert.equal(calls[0]?.method, "POST");
    assert.ok(calls[0]?.headers?.["traceparent"]);
    assert.equal(calls[2]?.headers?.["Authorization"], "Bearer jwt-token-123");
  } finally {
    globalThis.fetch = originalFetch;
  }
});
