import type {
  ApprovalDecision,
  HumanWait,
  RespondHumanWaitPayload,
} from "../../types/hitl";

const SIGNAL_TOKEN_REGEX = /^[A-Za-z0-9._-]{2,64}$/;
const SECRET_SYNTAX_REGEX = /\{\{\s*secret:/i;
const SENSITIVE_KEY_PATTERN =
  /^(authorization|x-api-key|api[_-]?key|password|passwd|pwd|secret|token|jwt|private[_-]?key|credentials?)$/i;
const JWT_PATTERN =
  /^eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}$/;

const MAX_PAYLOAD_BYTES = 32 * 1024;
const MAX_PAYLOAD_DEPTH = 8;
const MAX_PAYLOAD_ELEMENTS = 256;
const MAX_COMMENT_LENGTH = 1000;

export function canRespondToWait(wait: HumanWait): boolean {
  return wait.status === "PENDING";
}

export function canCancelWait(wait: HumanWait): boolean {
  return wait.status === "PENDING";
}

export function canRetryResumeWait(wait: HumanWait): boolean {
  return (
    (wait.status === "APPROVED" || wait.status === "SIGNALLED") &&
    wait.resumeDispatchStatus === "FAILED"
  );
}

export function isWaitExpired(wait: HumanWait, nowMs = Date.now()): boolean {
  return (
    wait.status === "PENDING" &&
    typeof wait.expiresAt === "number" &&
    nowMs >= wait.expiresAt
  );
}

export interface RespondFormInput {
  decision?: ApprovalDecision;
  signalName?: string;
  comment?: string;
  payloadJson?: string;
}

export type RespondFormValidationResult =
  | { ok: true; body: RespondHumanWaitPayload }
  | { ok: false; error: string };

function inspectPayloadStructure(
  value: unknown,
  depth: number,
  counter: { count: number },
): string | null {
  if (depth > MAX_PAYLOAD_DEPTH) {
    return `Payload exceeds maximum nesting depth of ${MAX_PAYLOAD_DEPTH}.`;
  }
  counter.count += 1;
  if (counter.count > MAX_PAYLOAD_ELEMENTS) {
    return `Payload exceeds maximum element count of ${MAX_PAYLOAD_ELEMENTS}.`;
  }
  if (typeof value === "string") {
    if (SECRET_SYNTAX_REGEX.test(value)) {
      return "Payload must not contain {{secret:...}} placeholders.";
    }
    return null;
  }
  if (Array.isArray(value)) {
    for (const item of value) {
      const err = inspectPayloadStructure(item, depth + 1, counter);
      if (err) return err;
    }
    return null;
  }
  if (value && typeof value === "object") {
    for (const [k, v] of Object.entries(value as Record<string, unknown>)) {
      if (SECRET_SYNTAX_REGEX.test(k)) {
        return "Payload keys must not contain {{secret:...}} placeholders.";
      }
      const err = inspectPayloadStructure(v, depth + 1, counter);
      if (err) return err;
    }
  }
  return null;
}

export function validateRespondForm(
  wait: HumanWait,
  input: RespondFormInput,
): RespondFormValidationResult {
  if (!canRespondToWait(wait)) {
    return {
      ok: false,
      error: `Wait #${wait.id} is already in terminal state ${wait.status}.`,
    };
  }

  const comment = input.comment?.trim() || undefined;
  if (comment && comment.length > MAX_COMMENT_LENGTH) {
    return {
      ok: false,
      error: `Comment must not exceed ${MAX_COMMENT_LENGTH} characters.`,
    };
  }

  let parsedPayload: Record<string, unknown> | undefined;
  if (input.payloadJson && input.payloadJson.trim() !== "") {
    const raw = input.payloadJson.trim();
    if (new TextEncoder().encode(raw).length > MAX_PAYLOAD_BYTES) {
      return {
        ok: false,
        error: "Payload JSON exceeds maximum size of 32 KB.",
      };
    }
    let parsed: unknown;
    try {
      parsed = JSON.parse(raw);
    } catch (err) {
      return {
        ok: false,
        error: `Invalid payload JSON: ${err instanceof Error ? err.message : "parse error"}`,
      };
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return {
        ok: false,
        error: 'Payload must be a JSON object (e.g. {"ticket": "CHG-101"}).',
      };
    }
    const structErr = inspectPayloadStructure(parsed, 1, { count: 0 });
    if (structErr) {
      return { ok: false, error: structErr };
    }
    parsedPayload = parsed as Record<string, unknown>;
  }

  if (wait.waitType === "APPROVAL") {
    if (input.decision !== "APPROVE" && input.decision !== "REJECT") {
      return {
        ok: false,
        error: "Select APPROVE or REJECT for an approval wait.",
      };
    }
    return {
      ok: true,
      body: {
        executionId: wait.executionId,
        decision: input.decision,
        ...(comment ? { comment } : {}),
        ...(parsedPayload ? { payload: parsedPayload } : {}),
      },
    };
  }

  // SIGNAL wait
  const sig = input.signalName?.trim() ?? "";
  if (!sig) {
    return { ok: false, error: "Signal name is required for a SIGNAL wait." };
  }
  if (!SIGNAL_TOKEN_REGEX.test(sig)) {
    return {
      ok: false,
      error: "Signal name must match ^[A-Za-z0-9._-]{2,64}$.",
    };
  }
  if (
    wait.expectedSignalName &&
    sig.toLowerCase() !== wait.expectedSignalName.toLowerCase()
  ) {
    return {
      ok: false,
      error: `Signal name must match expected signal '${wait.expectedSignalName}'.`,
    };
  }

  return {
    ok: true,
    body: {
      executionId: wait.executionId,
      signalName: sig.toLowerCase(),
      ...(comment ? { comment } : {}),
      ...(parsedPayload ? { payload: parsedPayload } : {}),
    },
  };
}

function redactSensitiveValue(value: unknown): unknown {
  if (typeof value === "string") {
    if (JWT_PATTERN.test(value.trim())) {
      return "[REDACTED_JWT]";
    }
    return value;
  }
  if (Array.isArray(value)) {
    return value.map(redactSensitiveValue);
  }
  if (value && typeof value === "object") {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(value as Record<string, unknown>)) {
      if (SENSITIVE_KEY_PATTERN.test(k)) {
        out[k] = "[REDACTED]";
      } else {
        out[k] = redactSensitiveValue(v);
      }
    }
    return out;
  }
  return value;
}

export function sanitizeDecisionPayloadForDisplay(
  rawJson?: string | null,
): string | null {
  if (!rawJson || rawJson.trim() === "") {
    return null;
  }
  try {
    const parsed: unknown = JSON.parse(rawJson);
    return JSON.stringify(redactSensitiveValue(parsed), null, 2);
  } catch {
    return "[Unparseable payload]";
  }
}
