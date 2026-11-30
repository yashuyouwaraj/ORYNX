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

export function formatEventTitle(event: TimelineEvent): string {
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

export function parseSafeMetadata(metadataJson?: string | null): Record<string, unknown> | null {
  if (!metadataJson || !metadataJson.trim()) {
    return null;
  }
  try {
    const parsed = JSON.parse(metadataJson);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>;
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
