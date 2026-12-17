import type { Capability, RegisterCapabilityPayload } from "@/types/capability";

const KEY_REGEX = /^[a-z0-9][a-z0-9._-]{2,63}$/;
const SEMVER_REGEX = /^\d+\.\d+\.\d+$/;
const TOKEN_REGEX = /^[A-Z0-9_]{2,40}$/;

export const MAX_CAPABILITY_DESCRIPTION_LENGTH = 1000;
export const MAX_DEPRECATION_REASON_LENGTH = 500;
export const MAX_SCHEMA_BYTES = 32_768;
export const MAX_METADATA_BYTES = 16_384;
export const MAX_JSON_DEPTH = 8;

export const CAPABILITY_EXECUTION_TYPES = [
  "HTTP_CALL",
  "GOOGLE_CONNECTOR",
  "HUMAN_WAIT",
  "TRANSFORM",
  "ECHO",
  "SIMULATED",
  "NOOP",
] as const;

export function isAdminRole(role: string | null | undefined): boolean {
  if (!role) return false;
  const normalized = role.trim().toUpperCase();
  return normalized === "ADMIN" || normalized === "ROLE_ADMIN";
}

export function formatCapabilityJson(raw?: string | null): string {
  if (!raw || raw.trim() === "") {
    return "—";
  }
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch {
    return raw;
  }
}

export function normalizeCategoryFilter(raw: string): {
  value?: string;
  error: string | null;
} {
  const normalized = raw.trim().toUpperCase();
  if (!normalized) {
    return { value: undefined, error: null };
  }
  if (!TOKEN_REGEX.test(normalized)) {
    return {
      value: undefined,
      error: "Category filter must be 2-40 uppercase letters, digits, or underscores.",
    };
  }
  return { value: normalized, error: null };
}

export function validateDeprecateCapabilityReason(reason: string): string | null {
  const trimmed = reason.trim();
  if (!trimmed) {
    return "Deprecation reason is required.";
  }
  if (trimmed.length > MAX_DEPRECATION_REASON_LENGTH) {
    return `Deprecation reason must not exceed ${MAX_DEPRECATION_REASON_LENGTH} characters.`;
  }
  return null;
}

function getUtf8ByteLength(value: string): number {
  return new TextEncoder().encode(value).length;
}

function exceedsMaxDepth(node: unknown, depth: number, maxDepth: number): boolean {
  if (depth > maxDepth) {
    return true;
  }
  if (Array.isArray(node)) {
    return node.some((item) => exceedsMaxDepth(item, depth + 1, maxDepth));
  }
  if (node && typeof node === "object") {
    return Object.values(node as Record<string, unknown>).some((value) =>
      exceedsMaxDepth(value, depth + 1, maxDepth),
    );
  }
  return false;
}

export function validateRegisterCapabilityForm(
  payload: RegisterCapabilityPayload,
): string | null {
  const key = payload.capabilityKey.trim().toLowerCase();
  if (!KEY_REGEX.test(key)) {
    return "Capability key must be 3-64 chars (lowercase letters, digits, ., _, -).";
  }
  if (!SEMVER_REGEX.test(payload.version.trim())) {
    return "Version must follow semantic versioning (MAJOR.MINOR.PATCH).";
  }
  if (!payload.displayName.trim() || payload.displayName.trim().length > 120) {
    return "Display name is required (max 120 characters).";
  }
  if (
    payload.description &&
    payload.description.trim().length > MAX_CAPABILITY_DESCRIPTION_LENGTH
  ) {
    return `Description must not exceed ${MAX_CAPABILITY_DESCRIPTION_LENGTH} characters.`;
  }
  if (!TOKEN_REGEX.test(payload.category.trim().toUpperCase())) {
    return "Category must be 2-40 uppercase letters, digits, or underscores.";
  }
  if (!TOKEN_REGEX.test(payload.executionType.trim().toUpperCase())) {
    return "Execution type must be 2-40 uppercase letters, digits, or underscores.";
  }
  for (const [label, raw, maxBytes] of [
    ["Input schema", payload.inputSchemaJson, MAX_SCHEMA_BYTES],
    ["Output schema", payload.outputSchemaJson, MAX_SCHEMA_BYTES],
    ["Metadata", payload.metadataJson, MAX_METADATA_BYTES],
  ] as const) {
    if (raw && raw.trim() !== "") {
      if (getUtf8ByteLength(raw) > maxBytes) {
        return `${label} exceeds maximum size of ${maxBytes} bytes.`;
      }
      let parsed: unknown;
      try {
        parsed = JSON.parse(raw);
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
          return `${label} must be a valid JSON object.`;
        }
      } catch {
        return `${label} must be valid JSON.`;
      }
      if (exceedsMaxDepth(parsed, 1, MAX_JSON_DEPTH)) {
        return `${label} exceeds maximum nesting depth of ${MAX_JSON_DEPTH}.`;
      }
      if (/\{\{\s*secret\s*:/i.test(raw)) {
        return `${label} must not contain {{secret:...}} syntax.`;
      }
    }
  }
  return null;
}

export function pickLatestActiveCapability(
  capabilities: Capability[],
  capabilityKey: string,
): Capability | null {
  const normalized = capabilityKey.trim().toLowerCase();
  const active = capabilities.filter(
    (c) =>
      c.capabilityKey.toLowerCase() === normalized && c.status === "ACTIVE",
  );
  if (active.length === 0) return null;
  return active.sort((a, b) => compareSemverDesc(a.version, b.version))[0] ?? null;
}

function compareSemverDesc(a: string, b: string): number {
  const pa = a.split(".").map((n) => Number.parseInt(n, 10) || 0);
  const pb = b.split(".").map((n) => Number.parseInt(n, 10) || 0);
  for (let i = 0; i < 3; i++) {
    if (pb[i] !== pa[i]) return (pb[i] ?? 0) - (pa[i] ?? 0);
  }
  return 0;
}
