import type { Capability, RegisterCapabilityPayload } from "@/types/capability";

const KEY_REGEX = /^[a-z0-9][a-z0-9._-]{2,63}$/;
const SEMVER_REGEX = /^\d+\.\d+\.\d+$/;
const TOKEN_REGEX = /^[A-Z0-9_]{2,40}$/;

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
  if (!TOKEN_REGEX.test(payload.category.trim().toUpperCase())) {
    return "Category must be 2-40 uppercase letters, digits, or underscores.";
  }
  if (!TOKEN_REGEX.test(payload.executionType.trim().toUpperCase())) {
    return "Execution type must be 2-40 uppercase letters, digits, or underscores.";
  }
  for (const [label, raw] of [
    ["Input schema", payload.inputSchemaJson],
    ["Output schema", payload.outputSchemaJson],
    ["Metadata", payload.metadataJson],
  ] as const) {
    if (raw && raw.trim() !== "") {
      try {
        const parsed: unknown = JSON.parse(raw);
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
          return `${label} must be a valid JSON object.`;
        }
      } catch {
        return `${label} must be valid JSON.`;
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
