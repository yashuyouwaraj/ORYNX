import type {
  SecretMetadata,
  SecretSortKey,
  TenantJwtClaims,
} from "@/types/organization";

const SECRET_KEY_PATTERN = /^[A-Za-z0-9_.-]{1,64}$/;
const MAX_SECRET_VALUE_BYTES = 8_192;

function decodeBase64Url(segment: string): string | null {
  try {
    const normalized = segment.replace(/-/g, "+").replace(/_/g, "/");
    const padLength = (4 - (normalized.length % 4)) % 4;
    const padded = normalized + "=".repeat(padLength);
    if (typeof atob === "function") {
      const binary = atob(padded);
      const bytes = Uint8Array.from(binary, (c) => c.charCodeAt(0));
      return new TextDecoder().decode(bytes);
    }
    return Buffer.from(padded, "base64").toString("utf8");
  } catch {
    return null;
  }
}

/**
 * Decodes JWT claims strictly for UI display (subject, userId, role, expiry).
 * Never used as an authorization check — backend endpoints enforce RS256 and revocation.
 */
export function decodeJwtClaims(token?: string): TenantJwtClaims | null {
  if (!token || typeof token !== "string") return null;
  const trimmed = token.trim();
  const parts = trimmed.split(".");
  if (parts.length !== 3 || !parts[1]) return null;

  const jsonText = decodeBase64Url(parts[1]);
  if (!jsonText) return null;

  try {
    const payload = JSON.parse(jsonText) as Record<string, unknown>;
    if (!payload || typeof payload !== "object") return null;

    const rawUserId = payload.userId;
    let userId: number | null = null;
    if (typeof rawUserId === "number" && Number.isFinite(rawUserId)) {
      userId = rawUserId;
    } else if (typeof rawUserId === "string" && /^\d+$/.test(rawUserId)) {
      userId = Number(rawUserId);
    }

    const iat =
      typeof payload.iat === "number" && Number.isFinite(payload.iat)
        ? payload.iat * 1000
        : null;
    const exp =
      typeof payload.exp === "number" && Number.isFinite(payload.exp)
        ? payload.exp * 1000
        : null;

    const aud =
      typeof payload.aud === "string"
        ? payload.aud
        : Array.isArray(payload.aud)
          ? payload.aud.filter((v): v is string => typeof v === "string").join(", ")
          : null;

    return {
      subject: typeof payload.sub === "string" ? payload.sub : null,
      userId,
      role: typeof payload.role === "string" ? payload.role : null,
      issuer: typeof payload.iss === "string" ? payload.iss : null,
      audience: aud,
      issuedAtMs: iat,
      expiresAtMs: exp,
      jti: typeof payload.jti === "string" ? payload.jti : null,
    };
  } catch {
    return null;
  }
}

export function isTokenExpired(
  claims: TenantJwtClaims | null,
  nowMs = Date.now(),
): boolean {
  if (!claims || claims.expiresAtMs === null) return false;
  return claims.expiresAtMs <= nowMs;
}

/**
 * Strips control characters and redacts accidental bearer/secret tokens from server text.
 */
export function sanitizeDisplayText(value: unknown, maxLen = 240): string {
  if (typeof value !== "string") return "";
  const cleaned = value
    .replace(/[\u0000-\u001F\u007F]/g, " ")
    .replace(/-----BEGIN [A-Z0-9 ]+-----[\s\S]*?(-----END [A-Z0-9 ]+-----|$)/gi, "[REDACTED_KEY]")
    .replace(/\beyJ[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]*/g, "[REDACTED_JWT]")
    .replace(/\b(https?:\/\/)([^:@\s/]+):([^@\s/]+)@/gi, "$1[REDACTED]@")
    .replace(/\bBearer\s+[A-Za-z0-9._-]+/gi, "Bearer [REDACTED]")
    .replace(
      /\b(password|secret|token|apiKey|api_key)\s*[:=]\s*\S+/gi,
      "$1=[REDACTED]",
    )
    .replace(/\s+/g, " ")
    .trim();

  if (cleaned.length <= maxLen) return cleaned;
  return `${cleaned.slice(0, maxLen - 1)}…`;
}

export function filterAndSortSecrets(
  secrets: SecretMetadata[],
  search: string,
  sortBy: SecretSortKey,
): SecretMetadata[] {
  const q = search.trim().toLowerCase();
  const filtered = q
    ? secrets.filter(
        (s) =>
          s.secretKey.toLowerCase().includes(q) ||
          String(s.id).includes(q),
      )
    : [...secrets];

  filtered.sort((a, b) => {
    if (sortBy === "key_asc") {
      return a.secretKey.localeCompare(b.secretKey);
    }
    if (sortBy === "key_desc") {
      return b.secretKey.localeCompare(a.secretKey);
    }
    const ta = Date.parse(a.updatedAt || a.createdAt || "") || 0;
    const tb = Date.parse(b.updatedAt || b.createdAt || "") || 0;
    if (tb !== ta) return tb - ta;
    return a.secretKey.localeCompare(b.secretKey);
  });

  return filtered;
}

export function validateSecretInput(
  secretKey: string,
  value: string,
): string | null {
  const key = secretKey.trim();
  if (!key) {
    return "Secret key is required.";
  }
  if (!SECRET_KEY_PATTERN.test(key)) {
    return "Secret key may only contain letters, numbers, '.', '_', or '-' (max 64 chars).";
  }
  if (!value.trim()) {
    return "Secret value is required.";
  }
  if (new TextEncoder().encode(value).length > MAX_SECRET_VALUE_BYTES) {
    return `Secret value must not exceed ${MAX_SECRET_VALUE_BYTES} UTF-8 bytes.`;
  }
  return null;
}

export function parsePositiveUserId(raw: string): number | null {
  const trimmed = raw.trim();
  if (!/^\d+$/.test(trimmed)) return null;
  const userId = Number(trimmed);
  if (!Number.isSafeInteger(userId) || userId <= 0) return null;
  return userId;
}

export function validateRoleUpdateInput(
  userIdRaw: string,
  role: string,
  reason: string,
): { userId: number; role: "USER" | "ADMIN"; reason: string } | { error: string } {
  const userId = parsePositiveUserId(userIdRaw);
  if (userId === null) {
    return { error: "Target user ID must be a valid positive integer." };
  }
  const normalizedRole = role.trim().toUpperCase();
  if (normalizedRole !== "USER" && normalizedRole !== "ADMIN") {
    return { error: "Role must be USER or ADMIN." };
  }
  const trimmedReason = reason.trim();
  if (!trimmedReason) {
    return { error: "An audit reason is required for role changes." };
  }
  if (trimmedReason.length > 512) {
    return { error: "Audit reason must not exceed 512 characters." };
  }
  return { userId, role: normalizedRole, reason: trimmedReason };
}

export function extractHttpStatus(err: unknown): number | null {
  if (
    err &&
    typeof err === "object" &&
    "status" in err &&
    typeof (err as { status: unknown }).status === "number"
  ) {
    return (err as { status: number }).status;
  }
  if (err instanceof Error) {
    const match = /\bstatus=(\d{3})\b/.exec(err.message);
    if (match) {
      return Number(match[1]);
    }
  }
  return null;
}
