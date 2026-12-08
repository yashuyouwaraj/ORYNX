export const AUTH_TOKEN_KEY = "orynx_token";
export const LEGACY_TOKEN_KEY = "token";
export const AUTH_CHANGED_EVENT = "orynx-auth-changed";

const EMAIL_PATTERN = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

export function getStoredAuthToken(): string | null {
  if (typeof window === "undefined") {
    return null;
  }
  try {
    return (
      localStorage.getItem(AUTH_TOKEN_KEY) ??
      localStorage.getItem(LEGACY_TOKEN_KEY)
    );
  } catch {
    return null;
  }
}

export function setStoredAuthToken(token: string): void {
  if (typeof window === "undefined") {
    return;
  }
  try {
    localStorage.setItem(AUTH_TOKEN_KEY, token);
    window.dispatchEvent(new Event(AUTH_CHANGED_EVENT));
  } catch {
    // Ignore storage errors
  }
}

export function clearStoredAuthToken(): void {
  if (typeof window === "undefined") {
    return;
  }
  try {
    localStorage.removeItem(AUTH_TOKEN_KEY);
    localStorage.removeItem(LEGACY_TOKEN_KEY);
    window.dispatchEvent(new Event(AUTH_CHANGED_EVENT));
  } catch {
    // Ignore storage errors
  }
}

export function decodeJwtProfile(token: string | null): {
  email: string | null;
  role: string | null;
} {
  if (!token) {
    return { email: null, role: null };
  }
  try {
    const parts = token.split(".");
    if (parts.length < 2) {
      return { email: null, role: null };
    }
    const base64 = parts[1].replace(/-/g, "+").replace(/_/g, "/");
    const padded = base64 + "=".repeat((4 - (base64.length % 4)) % 4);
    const json =
      typeof atob === "function"
        ? atob(padded)
        : Buffer.from(padded, "base64").toString("utf8");
    const payload = JSON.parse(json) as {
      sub?: unknown;
      role?: unknown;
    };
    return {
      email: typeof payload.sub === "string" ? payload.sub : null,
      role: typeof payload.role === "string" ? payload.role : null,
    };
  } catch {
    return { email: null, role: null };
  }
}

export function sanitizeRedirectPath(
  nextPath: string | null | undefined,
  fallback = "/",
): string {
  if (!nextPath) return fallback;
  const trimmed = nextPath.trim();
  if (
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.startsWith("/\\") ||
    trimmed.includes("://") ||
    /[\r\n\t]/.test(trimmed)
  ) {
    return fallback;
  }
  return trimmed;
}

export function isTokenExpired(
  token: string | null,
  nowSec = Math.floor(Date.now() / 1000),
): boolean {
  if (!token) return true;
  try {
    const parts = token.split(".");
    if (parts.length < 2) return false;
    const base64 = parts[1].replace(/-/g, "+").replace(/_/g, "/");
    const padded = base64 + "=".repeat((4 - (base64.length % 4)) % 4);
    const json =
      typeof atob === "function"
        ? atob(padded)
        : Buffer.from(padded, "base64").toString("utf8");
    const payload = JSON.parse(json) as { exp?: unknown };
    if (typeof payload.exp === "number" && Number.isFinite(payload.exp)) {
      return payload.exp <= nowSec;
    }
    return false;
  } catch {
    return false;
  }
}

export function getActiveAuthToken(
  token: string | null | undefined,
  nowSec = Math.floor(Date.now() / 1000),
): string | null {
  if (!token || isTokenExpired(token, nowSec)) {
    return null;
  }
  return token;
}

export function validateAuthCredentials(
  email: string,
  password: string,
  mode: "login" | "register",
): string | null {
  const trimmedEmail = email.trim();
  if (!trimmedEmail) {
    return "Email is required.";
  }
  if (trimmedEmail.length > 255 || !EMAIL_PATTERN.test(trimmedEmail)) {
    return "Enter a valid email address.";
  }
  if (!password || !password.trim()) {
    return "Password is required.";
  }
  if (mode === "register") {
    if (password.length < 8) {
      return "Password must be at least 8 characters long.";
    }
    const utf8Bytes = new TextEncoder().encode(password).length;
    if (utf8Bytes > 72) {
      return "Password must not exceed 72 UTF-8 bytes.";
    }
  }
  return null;
}
