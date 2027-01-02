import assert from "node:assert/strict";
import test from "node:test";
import {
  formatBytes,
  isPreviewableContentType,
  runtimeStatusLabel,
  validateArtifactFileName,
} from "../src/lib/artifacts/helpers.ts";

test("validateArtifactFileName accepts safe names and rejects traversal", () => {
  assert.equal(validateArtifactFileName("report-2027.json"), null);
  assert.equal(validateArtifactFileName("summary v1.txt"), null);
  assert.ok(validateArtifactFileName("") !== null);
  assert.ok(validateArtifactFileName("../secret.env") !== null);
  assert.ok(validateArtifactFileName("dir/file.txt") !== null);
  assert.ok(validateArtifactFileName("dir\\file.txt") !== null);
});

test("formatBytes formats byte scales cleanly", () => {
  assert.equal(formatBytes(0), "0 B");
  assert.equal(formatBytes(512), "512 B");
  assert.equal(formatBytes(2048), "2.0 KB");
  assert.equal(formatBytes(5 * 1024 * 1024), "5.00 MB");
});

test("isPreviewableContentType restricts inline preview safely", () => {
  assert.equal(isPreviewableContentType("application/json"), true);
  assert.equal(isPreviewableContentType("text/plain; charset=utf-8"), true);
  assert.equal(isPreviewableContentType("application/zip"), false);
  assert.equal(isPreviewableContentType("application/pdf"), false);
});

test("runtimeStatusLabel clearly distinguishes verified vs contract/disabled", () => {
  assert.equal(runtimeStatusLabel("AVAILABLE", true), "Available (Verified)");
  assert.equal(runtimeStatusLabel("AVAILABLE", false), "Available (Unverified)");
  assert.equal(runtimeStatusLabel("CONTRACT_ONLY", false), "Contract Only");
  assert.equal(runtimeStatusLabel("DISABLED", false), "Disabled");
});
