import type {
  AgentStatus,
  CreateAgentPayload,
  UpdateAgentPayload,
} from "../../types/agent";

const AGENT_KEY_PATTERN = /^[A-Za-z0-9._-]{2,64}$/;
const SECRET_REF_PATTERN = /\{\{secret:[^}]*\}\}/i;
const MAX_DISPLAY_NAME_LEN = 128;
const MAX_ROLE_LEN = 64;
const MAX_ALLOWED_CAPABILITIES = 64;
const MAX_METADATA_BYTES = 8_192;
const FORBIDDEN_METADATA_KEYS = new Set([
  "password",
  "passwd",
  "pwd",
  "secret",
  "token",
  "jwt",
  "authorization",
  "apikey",
  "api_key",
  "access_key",
  "credential",
  "credentials",
  "privatekey",
  "private_key",
]);

export interface CreateAgentFormInput {
  agentKey: string;
  displayName: string;
  role: string;
  allowedCapabilitiesText?: string;
  metadataText?: string;
}

export interface UpdateAgentFormInput {
  displayName: string;
  role: string;
  status: AgentStatus;
  allowedCapabilitiesText?: string;
  metadataText?: string;
}

export type CreateAgentValidationResult =
  | { ok: true; payload: CreateAgentPayload }
  | { ok: false; error: string };

export type UpdateAgentValidationResult =
  | { ok: true; payload: UpdateAgentPayload }
  | { ok: false; error: string };

function validateMetadataTree(value: unknown, depth: number): string | null {
  if (value === null || value === undefined) return null;
  if (depth > 4) {
    return "Metadata nesting depth exceeds maximum of 4.";
  }
  if (Array.isArray(value)) {
    for (const item of value) {
      const err = validateMetadataTree(item, depth + 1);
      if (err) return err;
    }
    return null;
  }
  if (typeof value === "object") {
    for (const [k, v] of Object.entries(value as Record<string, unknown>)) {
      const trimmedKey = k.trim();
      if (!trimmedKey) {
        return "Metadata keys must not be blank.";
      }
      if (FORBIDDEN_METADATA_KEYS.has(trimmedKey.toLowerCase())) {
        return `Metadata must not contain sensitive key '${trimmedKey}'.`;
      }
      const err = validateMetadataTree(v, depth + 1);
      if (err) return err;
    }
    return null;
  }
  if (typeof value === "string" && SECRET_REF_PATTERN.test(value)) {
    return "Metadata must not contain {{secret:...}} placeholders.";
  }
  return null;
}

function parseCapabilitiesText(
  raw?: string,
): { ok: true; caps?: string[] } | { ok: false; error: string } {
  const trimmed = raw?.trim() ?? "";
  if (!trimmed) {
    return { ok: true, caps: [] };
  }
  const parts = trimmed
    .split(/[\n,]+/)
    .map((s) => s.trim())
    .filter((s) => s.length > 0);
  const unique = Array.from(new Set(parts));
  if (unique.length > MAX_ALLOWED_CAPABILITIES) {
    return {
      ok: false,
      error: `Allowed capabilities exceeds maximum of ${MAX_ALLOWED_CAPABILITIES}.`,
    };
  }
  return { ok: true, caps: unique };
}

function parseMetadataText(
  raw?: string,
):
  | { ok: true; metadata?: Record<string, unknown> }
  | { ok: false; error: string } {
  const trimmed = raw?.trim() ?? "";
  if (!trimmed) {
    return { ok: true, metadata: undefined };
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    return { ok: false, error: "Metadata must be valid JSON." };
  }
  if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
    return { ok: false, error: "Metadata must be a JSON object." };
  }
  const treeErr = validateMetadataTree(parsed, 0);
  if (treeErr) {
    return { ok: false, error: treeErr };
  }
  const serialized = JSON.stringify(parsed);
  if (new TextEncoder().encode(serialized).length > MAX_METADATA_BYTES) {
    return {
      ok: false,
      error: `Metadata exceeds maximum size of ${MAX_METADATA_BYTES} bytes.`,
    };
  }
  if (SECRET_REF_PATTERN.test(serialized)) {
    return {
      ok: false,
      error: "Metadata must not contain {{secret:...}} placeholders.",
    };
  }
  return { ok: true, metadata: parsed as Record<string, unknown> };
}

export function validateCreateAgentForm(
  input: CreateAgentFormInput,
): CreateAgentValidationResult {
  const agentKey = input.agentKey.trim();
  if (!AGENT_KEY_PATTERN.test(agentKey)) {
    return {
      ok: false,
      error: "Agent key must match ^[A-Za-z0-9._-]{2,64}$.",
    };
  }

  const displayName = input.displayName.trim();
  if (!displayName || displayName.length > MAX_DISPLAY_NAME_LEN) {
    return {
      ok: false,
      error: `Display name is required (max ${MAX_DISPLAY_NAME_LEN} characters).`,
    };
  }
  if (SECRET_REF_PATTERN.test(displayName)) {
    return {
      ok: false,
      error: "Display name must not contain secret placeholders.",
    };
  }

  const role = input.role.trim();
  if (!role || role.length > MAX_ROLE_LEN) {
    return {
      ok: false,
      error: `Role is required (max ${MAX_ROLE_LEN} characters).`,
    };
  }
  if (SECRET_REF_PATTERN.test(role)) {
    return {
      ok: false,
      error: "Role must not contain secret placeholders.",
    };
  }

  const capsResult = parseCapabilitiesText(input.allowedCapabilitiesText);
  if (!capsResult.ok) return capsResult;

  const metaResult = parseMetadataText(input.metadataText);
  if (!metaResult.ok) return metaResult;

  return {
    ok: true,
    payload: {
      agentKey,
      displayName,
      role,
      ...(capsResult.caps && capsResult.caps.length > 0
        ? { allowedCapabilities: capsResult.caps }
        : {}),
      ...(metaResult.metadata ? { metadata: metaResult.metadata } : {}),
    },
  };
}

export function validateUpdateAgentForm(
  input: UpdateAgentFormInput,
): UpdateAgentValidationResult {
  const displayName = input.displayName.trim();
  if (!displayName || displayName.length > MAX_DISPLAY_NAME_LEN) {
    return {
      ok: false,
      error: `Display name is required (max ${MAX_DISPLAY_NAME_LEN} characters).`,
    };
  }
  if (SECRET_REF_PATTERN.test(displayName)) {
    return {
      ok: false,
      error: "Display name must not contain secret placeholders.",
    };
  }

  const role = input.role.trim();
  if (!role || role.length > MAX_ROLE_LEN) {
    return {
      ok: false,
      error: `Role is required (max ${MAX_ROLE_LEN} characters).`,
    };
  }
  if (SECRET_REF_PATTERN.test(role)) {
    return {
      ok: false,
      error: "Role must not contain secret placeholders.",
    };
  }

  const capsResult = parseCapabilitiesText(input.allowedCapabilitiesText);
  if (!capsResult.ok) return capsResult;

  const metaResult = parseMetadataText(input.metadataText);
  if (!metaResult.ok) return metaResult;

  return {
    ok: true,
    payload: {
      displayName,
      role,
      status: input.status,
      allowedCapabilities: capsResult.caps ?? [],
      ...(metaResult.metadata !== undefined
        ? { metadata: metaResult.metadata }
        : {}),
    },
  };
}
