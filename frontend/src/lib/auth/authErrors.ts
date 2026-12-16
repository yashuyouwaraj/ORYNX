export type AuthErrorCategory =
  | "invalid_credentials"
  | "forbidden"
  | "rate_limited"
  | "network"
  | "server"
  | "validation"
  | "conflict"
  | "unknown";

export interface AuthErrorDiagnostics {
  status?: number;
  correlationId?: string;
  traceId?: string;
}

export interface AuthErrorDisplay {
  category: AuthErrorCategory;
  heading: string;
  message: string;
  secondary?: string;
  diagnostics?: AuthErrorDiagnostics;
}

interface StructuredAuthError {
  status?: number;
  correlationId?: string;
  traceId?: string;
  message?: string;
  name?: string;
}

function extractDiagnostics(err: unknown): AuthErrorDiagnostics | undefined {
  if (!err || typeof err !== "object") return undefined;
  const record = err as StructuredAuthError;
  const msg = typeof record.message === "string" ? record.message : "";

  let status = typeof record.status === "number" ? record.status : undefined;
  if (status === undefined) {
    const m = msg.match(/\bstatus=(\d{3})\b/);
    if (m) status = Number(m[1]);
  }

  let correlationId =
    typeof record.correlationId === "string" && record.correlationId.trim()
      ? record.correlationId.trim()
      : undefined;
  if (!correlationId) {
    const m = msg.match(/\bcorrelationId=([a-zA-Z0-9._:-]+)/);
    if (m) correlationId = m[1];
  }

  let traceId =
    typeof record.traceId === "string" && record.traceId.trim()
      ? record.traceId.trim()
      : undefined;
  if (!traceId) {
    const m = msg.match(/\btraceId=([a-zA-Z0-9._:-]+)/);
    if (m) traceId = m[1];
  }

  if (status === undefined && !correlationId && !traceId) {
    return undefined;
  }
  return { status, correlationId, traceId };
}

function isNetworkFailure(err: unknown, status?: number): boolean {
  if (status !== undefined) return false;
  if (err instanceof TypeError) return true;
  if (err && typeof err === "object") {
    const rec = err as StructuredAuthError;
    const msg = (rec.message ?? "").toLowerCase();
    const name = (rec.name ?? "").toLowerCase();
    if (
      name === "typeerror" ||
      msg.includes("failed to fetch") ||
      msg.includes("networkerror") ||
      msg.includes("network request failed") ||
      msg.includes("load failed") ||
      msg.includes("econnrefused")
    ) {
      return true;
    }
  }
  return false;
}

export function classifyAuthError(
  err: unknown,
  mode: "login" | "register",
): AuthErrorDisplay {
  const diagnostics = extractDiagnostics(err);
  const status = diagnostics?.status;

  if (isNetworkFailure(err, status)) {
    return {
      category: "network",
      heading: "Connection issue",
      message: "We couldn't reach ORYNX. Check your connection and try again.",
      secondary: "If the problem persists, verify that ORYNX services are reachable.",
      diagnostics,
    };
  }

  if (status === 401) {
    return {
      category: "invalid_credentials",
      heading: "We couldn't sign you in",
      message:
        "The email or password you entered doesn't match our records. Please check your details and try again.",
      secondary: "If you continue having trouble, contact your administrator.",
      diagnostics,
    };
  }

  if (status === 403) {
    return {
      category: "forbidden",
      heading: "Access restricted",
      message: "Your account does not have permission to complete this request.",
      secondary: "Contact your administrator if you believe this is a mistake.",
      diagnostics,
    };
  }

  if (status === 429) {
    return {
      category: "rate_limited",
      heading: "Too many attempts",
      message:
        "Too many attempts occurred. Please wait a moment before trying again.",
      secondary: "If you continue having trouble, contact your administrator.",
      diagnostics,
    };
  }

  if (status !== undefined && status >= 500) {
    return {
      category: "server",
      heading: "Service temporarily unavailable",
      message: "Something went wrong on our side. Please try again shortly.",
      secondary:
        "Share the technical details below with your administrator if this continues.",
      diagnostics,
    };
  }

  if (status === 409 && mode === "register") {
    return {
      category: "conflict",
      heading: "Account already exists",
      message:
        "An account with this email address is already registered. Try signing in instead.",
      diagnostics,
    };
  }

  if (status === 400) {
    return {
      category: "validation",
      heading:
        mode === "register"
          ? "Check your registration details"
          : "Check your sign-in details",
      message:
        mode === "register"
          ? "Please enter a valid email address and a password that meets complexity requirements."
          : "Please enter a valid email address and password and try again.",
      diagnostics,
    };
  }

  return {
    category: "unknown",
    heading:
      mode === "register"
        ? "We couldn't create your account"
        : "We couldn't sign you in",
    message:
      mode === "register"
        ? "Your registration could not be completed right now. Please try again."
        : "Your sign-in request could not be completed right now. Please try again.",
    secondary: "If you continue having trouble, contact your administrator.",
    diagnostics,
  };
}

export function formatDiagnosticsForCopy(
  diagnostics: AuthErrorDiagnostics,
): string {
  const lines: string[] = [];
  if (diagnostics.status !== undefined) {
    lines.push(`HTTP Status: ${diagnostics.status}`);
  }
  if (diagnostics.correlationId) {
    lines.push(`Correlation ID: ${diagnostics.correlationId}`);
  }
  if (diagnostics.traceId) {
    lines.push(`Trace ID: ${diagnostics.traceId}`);
  }
  return lines.join("\n");
}
