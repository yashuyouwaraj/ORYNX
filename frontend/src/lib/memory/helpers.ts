import type { MemoryScope, UpsertMemoryPayload } from "../../types/memory";

const KEY_PATTERN = /^[A-Za-z0-9._-]{1,128}$/;
const TAG_PATTERN = /^[A-Za-z0-9._-]{1,64}$/;
const AGENT_KEY_PATTERN = /^[A-Za-z0-9._-]{2,64}$/;
const SECRET_REF_PATTERN = /\{\{secret:[^}]*\}\}/i;
const PEM_KEY_PATTERN = /-----BEGIN [A-Z ]*PRIVATE KEY-----/;
const JWT_PATTERN = /eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/;
const STANDALONE_AUTH_PATTERN =
  /\b(Bearer|Basic)\s+[A-Za-z0-9\-._~+/]{6,}={0,2}(\s|$|[,;"'&\]})])/i;
const URL_CREDENTIAL_PATTERN = /:\/\/[^\s:/@]+:[^\s@]+@/;

const MAX_VALUE_BYTES = 16_384;
const MAX_NESTING_DEPTH = 6;
const MAX_TAGS = 16;
const MAX_TTL_SECONDS = 31_536_000;

const FORBIDDEN_KEY_TOKENS = [
  "password",
  "passwd",
  "pwd",
  "secret",
  "token",
  "jwt",
  "authorization",
  "apikey",
  "accesskey",
  "credential",
  "privatekey",
  "bearer",
  "clientsecret",
];

export interface UpsertMemoryFormInput {
  scope: MemoryScope;
  scopeKey: string;
  memoryKey: string;
  valueText: string;
  tagsText?: string;
  sourceAgentKey?: string;
  sourceExecutionId?: string;
  ttlSeconds?: string;
  expectedVersion?: string;
}

export type UpsertMemoryValidationResult =
  | { ok: true; payload: UpsertMemoryPayload }
  | { ok: false; error: string };

function validateValueTree(value: unknown, depth: number): string | null {
  if (value === null || value === undefined) return null;
  if (depth > MAX_NESTING_DEPTH) {
    return `Value nesting depth exceeds maximum of ${MAX_NESTING_DEPTH}.`;
  }
  if (Array.isArray(value)) {
    for (const item of value) {
      const err = validateValueTree(item, depth + 1);
      if (err) return err;
    }
    return null;
  }
  if (typeof value === "object") {
    for (const [k, v] of Object.entries(value as Record<string, unknown>)) {
      const trimmedKey = k.trim();
      if (!trimmedKey) {
        return "Value object keys must not be blank.";
      }
      const normalized = trimmedKey.toLowerCase().replace(/[-_]/g, "");
      if (FORBIDDEN_KEY_TOKENS.some((tok) => normalized.includes(tok))) {
        return `Value must not contain sensitive key '${trimmedKey}'.`;
      }
      const err = validateValueTree(v, depth + 1);
      if (err) return err;
    }
    return null;
  }
  if (typeof value === "string") {
    if (SECRET_REF_PATTERN.test(value)) {
      return "Value must not contain {{secret:...}} placeholders.";
    }
    if (
      PEM_KEY_PATTERN.test(value) ||
      JWT_PATTERN.test(value) ||
      STANDALONE_AUTH_PATTERN.test(value) ||
      URL_CREDENTIAL_PATTERN.test(value)
    ) {
      return "Value must not contain credential or secret material.";
    }
  }
  return null;
}

export function validateUpsertMemoryForm(
  input: UpsertMemoryFormInput,
): UpsertMemoryValidationResult {
  const scope = input.scope;
  const rawScopeKey = input.scopeKey.trim();
  let scopeKey: string | undefined;

  if (scope === "ORG") {
    scopeKey = rawScopeKey || "default";
    if (!KEY_PATTERN.test(scopeKey)) {
      return {
        ok: false,
        error: "Scope key must match ^[A-Za-z0-9._-]{1,128}$.",
      };
    }
  } else if (scope === "WORKFLOW" || scope === "EXECUTION") {
    if (!rawScopeKey || !/^\d+$/.test(rawScopeKey)) {
      return {
        ok: false,
        error: `Scope key must be a numeric ${scope === "WORKFLOW" ? "workflow" : "execution"} ID.`,
      };
    }
    scopeKey = rawScopeKey;
  } else if (scope === "AGENT") {
    if (!AGENT_KEY_PATTERN.test(rawScopeKey)) {
      return {
        ok: false,
        error: "Scope key must be a valid agentKey (^[A-Za-z0-9._-]{2,64}$).",
      };
    }
    scopeKey = rawScopeKey;
  }

  const memoryKey = input.memoryKey.trim();
  if (!KEY_PATTERN.test(memoryKey)) {
    return {
      ok: false,
      error: "Memory key must match ^[A-Za-z0-9._-]{1,128}$.",
    };
  }

  const rawValue = input.valueText.trim();
  if (!rawValue) {
    return { ok: false, error: "JSON value is required." };
  }
  let parsedValue: unknown;
  try {
    parsedValue = JSON.parse(rawValue);
  } catch {
    return { ok: false, error: "Value must be valid JSON (object, array, string, number, or boolean)." };
  }
  if (parsedValue === null) {
    return { ok: false, error: "Value must not be null." };
  }

  const treeErr = validateValueTree(parsedValue, 0);
  if (treeErr) {
    return { ok: false, error: treeErr };
  }
  const serialized = JSON.stringify(parsedValue);
  if (new TextEncoder().encode(serialized).length > MAX_VALUE_BYTES) {
    return {
      ok: false,
      error: `Value exceeds maximum size of ${MAX_VALUE_BYTES} bytes.`,
    };
  }
  if (SECRET_REF_PATTERN.test(serialized)) {
    return {
      ok: false,
      error: "Value must not contain {{secret:...}} placeholders.",
    };
  }

  let tags: string[] | undefined;
  const rawTags = input.tagsText?.trim() ?? "";
  if (rawTags) {
    const uniqueTags = Array.from(
      new Set(
        rawTags
          .split(/[\n,]+/)
          .map((t) => t.trim())
          .filter((t) => t.length > 0),
      ),
    );
    if (uniqueTags.length > MAX_TAGS) {
      return { ok: false, error: `Tags exceeds maximum of ${MAX_TAGS}.` };
    }
    for (const tag of uniqueTags) {
      if (!TAG_PATTERN.test(tag)) {
        return {
          ok: false,
          error: `Tag '${tag}' must match ^[A-Za-z0-9._-]{1,64}$.`,
        };
      }
    }
    tags = uniqueTags;
  }

  let sourceAgentKey: string | undefined;
  const rawAgent = input.sourceAgentKey?.trim() ?? "";
  if (rawAgent) {
    if (!AGENT_KEY_PATTERN.test(rawAgent)) {
      return {
        ok: false,
        error: "Source agent key must match ^[A-Za-z0-9._-]{2,64}$.",
      };
    }
    sourceAgentKey = rawAgent;
  }

  let sourceExecutionId: number | undefined;
  const rawExec = input.sourceExecutionId?.trim() ?? "";
  if (rawExec) {
    const parsedExec = Number(rawExec);
    if (!Number.isInteger(parsedExec) || parsedExec <= 0) {
      return {
        ok: false,
        error: "Source execution ID must be a positive integer.",
      };
    }
    sourceExecutionId = parsedExec;
  }

  let ttlSeconds: number | undefined;
  const rawTtl = input.ttlSeconds?.trim() ?? "";
  if (rawTtl) {
    const parsedTtl = Number(rawTtl);
    if (
      !Number.isInteger(parsedTtl) ||
      parsedTtl < 1 ||
      parsedTtl > MAX_TTL_SECONDS
    ) {
      return {
        ok: false,
        error: `TTL seconds must be an integer between 1 and ${MAX_TTL_SECONDS}.`,
      };
    }
    ttlSeconds = parsedTtl;
  }

  let expectedVersion: number | undefined;
  const rawVer = input.expectedVersion?.trim() ?? "";
  if (rawVer) {
    const parsedVer = Number(rawVer);
    if (!Number.isInteger(parsedVer) || parsedVer < 0) {
      return {
        ok: false,
        error: "Expected version must be a non-negative integer.",
      };
    }
    expectedVersion = parsedVer;
  }

  return {
    ok: true,
    payload: {
      scope,
      scopeKey,
      memoryKey,
      value: parsedValue,
      ...(tags && tags.length > 0 ? { tags } : {}),
      ...(sourceAgentKey ? { sourceAgentKey } : {}),
      ...(sourceExecutionId !== undefined ? { sourceExecutionId } : {}),
      ...(ttlSeconds !== undefined ? { ttlSeconds } : {}),
      ...(expectedVersion !== undefined ? { expectedVersion } : {}),
    },
  };
}

export function formatMemoryValuePreview(value: unknown): string {
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return String(value);
  }
}

export function isDottedMemoryKey(memoryKey: string): boolean {
  return memoryKey.includes(".");
}
