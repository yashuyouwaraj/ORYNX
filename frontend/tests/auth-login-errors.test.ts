import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join } from "node:path";

import {
  classifyAuthError,
  formatDiagnosticsForCopy,
} from "../src/lib/auth/authErrors.ts";

test("401 invalid credentials returns friendly heading/message and preserves diagnostics", () => {
  const err = Object.assign(
    new Error("Sign in failed (status=401, correlationId=corr-401, traceId=trace-401): Invalid email or password"),
    { status: 401, correlationId: "corr-401", traceId: "trace-401" },
  );
  const res = classifyAuthError(err, "login");
  assert.equal(res.category, "invalid_credentials");
  assert.equal(res.heading, "We couldn't sign you in");
  assert.equal(
    res.message,
    "The email or password you entered doesn't match our records. Please check your details and try again.",
  );
  assert.equal(res.secondary, "If you continue having trouble, contact your administrator.");
  assert.deepEqual(res.diagnostics, {
    status: 401,
    correlationId: "corr-401",
    traceId: "trace-401",
  });
});

test("403 forbidden returns permission message distinct from invalid credentials", () => {
  const err = Object.assign(new Error("Forbidden"), { status: 403, correlationId: "c-403" });
  const res = classifyAuthError(err, "login");
  assert.equal(res.category, "forbidden");
  assert.equal(res.heading, "Access restricted");
  assert.ok(!res.message.toLowerCase().includes("password"), "403 must not say invalid credentials");
});

test("429 rate limited explains too many attempts", () => {
  const err = Object.assign(new Error("Too Many Requests"), { status: 429, correlationId: "c-429" });
  const res = classifyAuthError(err, "login");
  assert.equal(res.category, "rate_limited");
  assert.equal(res.heading, "Too many attempts");
  assert.ok(res.message.toLowerCase().includes("wait"));
});

test("network failure returns exact offline message", () => {
  const err = new TypeError("Failed to fetch");
  const res = classifyAuthError(err, "login");
  assert.equal(res.category, "network");
  assert.equal(res.message, "We couldn't reach ORYNX. Check your connection and try again.");
});

test("5xx server failure returns exact server error message and preserves diagnostics", () => {
  const err = Object.assign(
    new Error("Sign in failed (status=503, correlationId=c-503, traceId=t-503)"),
    { status: 503, correlationId: "c-503", traceId: "t-503" },
  );
  const res = classifyAuthError(err, "login");
  assert.equal(res.category, "server");
  assert.equal(res.message, "Something went wrong on our side. Please try again shortly.");
  assert.equal(res.diagnostics?.status, 503);
});

test("formatDiagnosticsForCopy formats only safe diagnostic fields", () => {
  const formatted = formatDiagnosticsForCopy({
    status: 401,
    correlationId: "corr-123",
    traceId: "trace-456",
  });
  assert.ok(formatted.includes("HTTP Status: 401"));
  assert.ok(formatted.includes("Correlation ID: corr-123"));
  assert.ok(formatted.includes("Trace ID: trace-456"));
});

test("AuthFormView clears errors on edit, supports Technical details disclosure, and keeps password toggle", () => {
  const src = readFileSync(join(process.cwd(), "src/components/auth/AuthFormView.tsx"), "utf8");
  assert.ok(src.includes("classifyAuthError"), "AuthFormView must use classifyAuthError");
  assert.ok(src.includes("Technical details"), "AuthFormView must include Technical details disclosure");
  assert.ok(src.includes("clearErrors()"), "AuthFormView must clear stale errors on credential edits");
  assert.ok(src.includes("showPassword"), "AuthFormView must include accessible password visibility toggle");
  assert.ok(!src.includes("setEmail(\"\")"), "AuthFormView must not clear email on failed login");
  assert.ok(src.includes("Welcome back") && src.includes("Sign in to ORYNX"), "Login copy must match specification");
  assert.ok(src.includes("Build something powerful") && src.includes("Your workflows. Orchestrated."), "Register and identity copy must match specification");
  assert.ok(src.includes("Orynx%20Automation%20Platform%20Logo.png") && src.includes("Neon%20Oryx%20Orbital%20App%20Icon.png"), "Official brand assets must be referenced");
});

test("AuthFormView mounts interactive AuthParticlesBackground with glass card and reduced-motion fallback", () => {
  const formSrc = readFileSync(join(process.cwd(), "src/components/auth/AuthFormView.tsx"), "utf8");
  const bgSrc = readFileSync(join(process.cwd(), "src/components/auth/AuthParticlesBackground.tsx"), "utf8");

  assert.ok(formSrc.includes("AuthParticlesBackground"), "AuthFormView must render AuthParticlesBackground");
  assert.ok(formSrc.includes("backdrop-blur-xl"), "AuthFormView must use translucent glass card styling");
  assert.ok(bgSrc.includes("@/components/Particles"), "AuthParticlesBackground must import official React Bits Particles");
  assert.ok(bgSrc.includes('"#D9B36C"') && bgSrc.includes('"#7896C4"') && bgSrc.includes('"#C6CEDB"'), "AuthParticlesBackground must use ORYNX particle palette");
  assert.ok(bgSrc.includes("moveParticlesOnHover") && bgSrc.includes("clickBurst={true}"), "AuthParticlesBackground must enable hover attraction and click burst");
  assert.ok(bgSrc.includes("prefers-reduced-motion: reduce"), "AuthParticlesBackground must support reduced-motion fallback");
});
