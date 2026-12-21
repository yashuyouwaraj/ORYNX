import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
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
  AUTH_CHANGED_EVENT,
  AUTH_TOKEN_KEY,
  buildLoginRedirectUrl,
  clearStoredAuthToken,
  decodeJwtProfile,
  getActiveAuthToken,
  getStoredAuthToken,
  isStructurallyValidJwt,
  isTokenExpired,
  LEGACY_TOKEN_KEY,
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
  assert.equal(sanitizeRedirectPath("/workflows\u0000evil"), "/");
  assert.equal(sanitizeRedirectPath("/workflows\u007Fevil"), "/");
  assert.equal(sanitizeRedirectPath("/workflows\revil"), "/");
  assert.equal(sanitizeRedirectPath("/workflows\tevil"), "/");
  assert.equal(sanitizeRedirectPath(null), "/");
  assert.equal(sanitizeRedirectPath("/workflows\u0000evil", ""), "");
  assert.equal(sanitizeRedirectPath("//evil.example", "/workspace"), "/workspace");

  const expiredPayload = Buffer.from(JSON.stringify({ exp: 1000 })).toString("base64url");
  const validPayload = Buffer.from(JSON.stringify({ exp: 9999999999 })).toString("base64url");
  const expiredJwt = `h.${expiredPayload}.s`;
  const validJwt = `h.${validPayload}.s`;
  assert.equal(isTokenExpired(expiredJwt, 2000), true);
  assert.equal(isTokenExpired(validJwt, 2000), false);
  assert.equal(isTokenExpired(null, 2000), true);

  assert.equal(getActiveAuthToken(null, 2000), null);
  assert.equal(getActiveAuthToken(undefined, 2000), null);
  assert.equal(getActiveAuthToken("", 2000), null);
  assert.equal(getActiveAuthToken("   ", 2000), null);
  assert.equal(getActiveAuthToken("invalid-token", 2000), null);
  assert.equal(getActiveAuthToken("a.b", 2000), null);
  assert.equal(getActiveAuthToken("a.not-json.c", 2000), null);
  assert.equal(getActiveAuthToken(expiredJwt, 2000), null);
  assert.equal(getActiveAuthToken(validJwt, 2000), validJwt);

  assert.equal(isStructurallyValidJwt("invalid-token"), false);
  assert.equal(isStructurallyValidJwt("a.not-json.c"), false);
  assert.equal(isStructurallyValidJwt(validJwt), true);
  assert.equal(isTokenExpired("invalid-token", 2000), true);

  assert.equal(buildLoginRedirectUrl("/"), "/login");
  assert.equal(buildLoginRedirectUrl("/login"), "/login");
  assert.equal(buildLoginRedirectUrl("/register"), "/login");
  assert.equal(
    buildLoginRedirectUrl("/workspace"),
    "/login?next=%2Fworkspace",
  );
  assert.equal(
    buildLoginRedirectUrl("/workflows"),
    "/login?next=%2Fworkflows",
  );
  assert.equal(
    buildLoginRedirectUrl("/designer", "?workflowId=4"),
    "/login?next=%2Fdesigner%3FworkflowId%3D4",
  );
  assert.equal(buildLoginRedirectUrl("//evil.example"), "/login");
});

test("clearStoredAuthToken removes primary and legacy tokens and dispatches AUTH_CHANGED_EVENT", () => {
  const store = new Map<string, string>([
    [AUTH_TOKEN_KEY, "bad-token"],
    [LEGACY_TOKEN_KEY, "legacy-token"],
  ]);
  let eventCount = 0;
  const prevWindow = (globalThis as { window?: unknown }).window;
  const prevLocalStorage = (globalThis as { localStorage?: unknown }).localStorage;

  const mockStorage = {
    getItem: (k: string) => store.get(k) ?? null,
    setItem: (k: string, v: string) => {
      store.set(k, v);
    },
    removeItem: (k: string) => {
      store.delete(k);
    },
  };
  (globalThis as { localStorage?: unknown }).localStorage = mockStorage;
  (globalThis as { window?: unknown }).window = {
    dispatchEvent: (ev: Event) => {
      if (ev.type === AUTH_CHANGED_EVENT) eventCount += 1;
      return true;
    },
  };

  try {
    assert.equal(getStoredAuthToken(), "bad-token");
    clearStoredAuthToken();
    assert.equal(getStoredAuthToken(), null);
    assert.equal(store.size, 0);
    assert.equal(eventCount, 1);
  } finally {
    (globalThis as { window?: unknown }).window = prevWindow;
    (globalThis as { localStorage?: unknown }).localStorage = prevLocalStorage;
  }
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

test("authenticated 401 response clears stored session tokens and fires AUTH_CHANGED_EVENT", async () => {
  const { getPerformanceSummary } = await import("../src/services/api.ts");
  const store = new Map<string, string>([
    [AUTH_TOKEN_KEY, "revoked.jwt.token"],
    [LEGACY_TOKEN_KEY, "legacy.jwt.token"],
  ]);
  let eventCount = 0;
  const originalFetch = globalThis.fetch;
  const prevWindow = (globalThis as { window?: unknown }).window;
  const prevLocalStorage = (globalThis as { localStorage?: unknown }).localStorage;

  (globalThis as { localStorage?: unknown }).localStorage = {
    getItem: (k: string) => store.get(k) ?? null,
    setItem: (k: string, v: string) => {
      store.set(k, v);
    },
    removeItem: (k: string) => {
      store.delete(k);
    },
  };
  (globalThis as { window?: unknown }).window = {
    dispatchEvent: (ev: Event) => {
      if (ev.type === AUTH_CHANGED_EVENT) eventCount += 1;
      return true;
    },
  };
  globalThis.fetch = (async () => {
    return new Response(
      JSON.stringify({ error: "Unauthorized" }),
      { status: 401, headers: { "Content-Type": "application/json" } },
    );
  }) as typeof fetch;

  try {
    await assert.rejects(
      () => getPerformanceSummary("revoked.jwt.token"),
      /status=401/,
    );
    assert.equal(getStoredAuthToken(), null);
    assert.equal(store.size, 0);
    assert.equal(eventCount, 1);
  } finally {
    globalThis.fetch = originalFetch;
    (globalThis as { window?: unknown }).window = prevWindow;
    (globalThis as { localStorage?: unknown }).localStorage = prevLocalStorage;
  }
});

test("AppShell waits for auth hydration before redirecting protected routes", () => {
  const appShellSource = fs.readFileSync(
    path.resolve(
      path.dirname(fileURLToPath(import.meta.url)),
      "..",
      "src",
      "components",
      "shell",
      "AppShell.tsx",
    ),
    "utf8",
  );

  assert.match(appShellSource, /const authHydrated = useSyncExternalStore\(/);
  assert.match(appShellSource, /\(\) => true,\s*\(\) => false,/);
  assert.match(appShellSource, /if \(!authHydrated\) \{\s*return;/);
  assert.match(appShellSource, /\[authHydrated, authToken, hasToken, pathname, router\]/);
});

test("landingContent references existing public/assets files and required CTA routes", async () => {
  const { LANDING_ASSETS, LANDING_CTAS, LANDING_FEATURES } = await import(
    "../src/data/landingContent.ts"
  );
  const publicDir = path.resolve(
    path.dirname(fileURLToPath(import.meta.url)),
    "..",
    "public",
  );

  const assetPaths = [
    LANDING_ASSETS.background,
    LANDING_ASSETS.logo,
    LANDING_ASSETS.dashboard,
    ...LANDING_FEATURES.map((f) => f.iconSrc),
  ];
  for (const rawAssetPath of assetPaths) {
    const decodedRel = decodeURIComponent(rawAssetPath).replace(/^\/+/, "");
    const absPath = path.join(publicDir, decodedRel);
    assert.equal(
      fs.existsSync(absPath),
      true,
      `Expected landing asset to exist: ${absPath}`,
    );
  }

  assert.deepEqual(
    LANDING_FEATURES.map((f) => f.title),
    [
      "Build Workflows",
      "Schedule Runs",
      "Human Approvals",
      "Monitor & Operate",
    ],
  );
  assert.equal(LANDING_CTAS.getStartedHref, "/register");
  assert.equal(LANDING_CTAS.learnMoreHref, "#features");
  assert.equal(LANDING_CTAS.loginHref, "/login");
  assert.equal(LANDING_CTAS.registerHref, "/register");
  assert.equal(LANDING_CTAS.workspaceHref, "/workspace");
});
