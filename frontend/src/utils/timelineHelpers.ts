import type { TimelineEvent, TimelineOutcome } from "../types/timeline";

export interface OutcomeBadgeStyle {
  label: string;
  className: string;
}

export function resolveOutcomeBadge(event: TimelineEvent): OutcomeBadgeStyle {
  const raw = (event.outcome || event.status || "INFO").toUpperCase();
  if (raw === "SUCCESS" || raw === "COMPLETED") {
    return {
      label: raw === "COMPLETED" ? "SUCCESS" : raw,
      className: "border-emerald-500/40 bg-emerald-500/10 text-emerald-300",
    };
  }
  if (raw === "FAILURE" || raw === "FAILED") {
    return {
      label: raw === "FAILED" ? "FAILURE" : raw,
      className: "border-rose-500/40 bg-rose-500/10 text-rose-300",
    };
  }
  if (raw === "RETRY" || raw === "RETRYING") {
    return {
      label: "RETRY",
      className: "border-amber-500/40 bg-amber-500/10 text-amber-300",
    };
  }
  if (raw === "CANCELLED") {
    return {
      label: "CANCELLED",
      className: "border-zinc-500/40 bg-zinc-500/10 text-zinc-300",
    };
  }
  if (raw === "WARNING" || raw === "PAUSED") {
    return {
      label: raw as TimelineOutcome | string,
      className: "border-orange-500/40 bg-orange-500/10 text-orange-300",
    };
  }
  return {
    label: "INFO",
    className: "border-cyan-500/40 bg-cyan-500/10 text-cyan-300",
  };
}

export interface AgentHandoffTimelineSummary {
  fromAgentKey: string;
  toAgentKey: string;
  sourceTaskKey: string | null;
  targetTaskKey: string | null;
  messageType: string;
}

const SENSITIVE_METADATA_KEY_PATTERN =
  /(?:password|passwd|pwd|secret|token|jwt|authorization|api[_-]?key|access[_-]?key|private[_-]?key|credential|cookie|session|dsn|jdbc|connectionstring)/i;

function readSafeString(
  obj: Record<string, unknown> | null,
  key: string,
): string | null {
  if (!obj) return null;
  const val = obj[key];
  if (typeof val !== "string") return null;
  const trimmed = val.trim();
  return trimmed.length > 0 ? trimmed : null;
}

export function extractAgentHandoffSummary(
  event: TimelineEvent,
  metadata?: Record<string, unknown> | null,
): AgentHandoffTimelineSummary | null {
  if ((event.eventType ?? "").toUpperCase() !== "AGENT_HANDOFF") {
    return null;
  }
  const safeMeta =
    metadata !== undefined ? metadata : parseSafeMetadata(event.metadataJson);
  const fromAgentKey =
    readSafeString(safeMeta, "fromAgentKey") ??
    (event.previousState?.trim() || null);
  const toAgentKey =
    readSafeString(safeMeta, "toAgentKey") ?? (event.newState?.trim() || null);
  if (!fromAgentKey || !toAgentKey) {
    return null;
  }
  return {
    fromAgentKey,
    toAgentKey,
    sourceTaskKey: readSafeString(safeMeta, "sourceTaskKey"),
    targetTaskKey: readSafeString(safeMeta, "targetTaskKey"),
    messageType:
      readSafeString(safeMeta, "messageType") ??
      (event.status?.trim() || "HANDOFF"),
  };
}

export function formatEventTitle(event: TimelineEvent): string {
  const handoff = extractAgentHandoffSummary(event);
  if (handoff) {
    return `AGENT_HANDOFF · ${handoff.fromAgentKey} -> ${handoff.toAgentKey}`;
  }
  if (event.eventType && event.taskName) {
    return `${event.eventType} · ${event.taskName}`;
  }
  if (event.eventType) {
    return event.eventType;
  }
  if (event.taskName) {
    return `${event.taskName} (${event.status})`;
  }
  return event.status || "WORKFLOW_EVENT";
}

export function formatStateTransition(event: TimelineEvent): string | null {
  if (event.previousState && event.newState) {
    return `${event.previousState} -> ${event.newState}`;
  }
  if (event.newState) {
    return event.newState;
  }
  return null;
}

function stripSensitiveValue(val: unknown, depth: number): unknown {
  if (depth > 4) return undefined;
  if (Array.isArray(val)) {
    return val.map((item) => stripSensitiveValue(item, depth + 1));
  }
  if (val && typeof val === "object") {
    return stripSensitiveKeys(val as Record<string, unknown>, depth + 1);
  }
  return val;
}

function stripSensitiveKeys(
  input: Record<string, unknown>,
  depth = 0,
): Record<string, unknown> {
  if (depth > 4) return {};
  const out: Record<string, unknown> = {};
  for (const [key, val] of Object.entries(input)) {
    if (SENSITIVE_METADATA_KEY_PATTERN.test(key)) {
      continue;
    }
    out[key] = stripSensitiveValue(val, depth);
  }
  return out;
}

export function parseSafeMetadata(metadataJson?: string | null): Record<string, unknown> | null {
  if (!metadataJson || !metadataJson.trim()) {
    return null;
  }
  try {
    const parsed = JSON.parse(metadataJson);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      const sanitized = stripSensitiveKeys(parsed as Record<string, unknown>);
      return Object.keys(sanitized).length > 0 ? sanitized : null;
    }
    return null;
  } catch {
    return null;
  }
}

export function formatTimelineTimestamp(ts?: number | null): string {
  if (!ts) {
    return "Unknown time";
  }
  try {
    return new Date(ts).toLocaleString();
  } catch {
    return String(ts);
  }
}
