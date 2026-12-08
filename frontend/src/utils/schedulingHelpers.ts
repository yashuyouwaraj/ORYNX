import type { Workflow } from "@/types/workflow";

export type ScheduleTimingFilter = "ALL" | "UPCOMING" | "DUE" | "EXECUTED";

export type ScheduleSortKey =
  | "scheduled-asc"
  | "scheduled-desc"
  | "id-desc"
  | "name-asc"
  | "status-asc";

export const SCHEDULE_SORT_OPTIONS: ReadonlyArray<{
  value: ScheduleSortKey;
  label: string;
}> = [
  { value: "scheduled-asc", label: "Scheduled time (Earliest first)" },
  { value: "scheduled-desc", label: "Scheduled time (Latest first)" },
  { value: "id-desc", label: "ID (Newest first)" },
  { value: "name-asc", label: "Name (A → Z)" },
  { value: "status-asc", label: "Status" },
];

export interface ScheduleTimingInfo {
  kind:
    | "UPCOMING"
    | "DUE"
    | "RUNNING"
    | "PAUSED"
    | "COMPLETED"
    | "FAILED"
    | "CANCELLED";
  label: string;
  relativeText: string;
  tone: "accent" | "warning" | "info" | "success" | "error" | "neutral";
}

export interface ScheduleOverviewMetrics {
  totalScheduled: number;
  upcomingCount: number;
  dueOrRunningCount: number;
  pausedCount: number;
  completedCount: number;
  failedCount: number;
}

export function extractScheduledWorkflows(workflows: Workflow[]): Workflow[] {
  return workflows.filter(
    (wf) => wf.scheduled === true || Boolean(wf.scheduledAt && wf.scheduledAt.trim() !== ""),
  );
}

export function parseScheduledAtMs(scheduledAt?: string | null): number | null {
  if (!scheduledAt || scheduledAt.trim() === "") return null;
  // Normalize Java LocalDateTime nanosecond fractions (>3 digits) for deterministic Date.parse
  let normalized = scheduledAt
    .trim()
    .replace(/(\.\d{3})\d+/, "$1");
  // Backend stores one-shot LocalDateTime in UTC without zone suffix; interpret bare ISO timestamps as UTC.
  if (
    /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d{1,3})?)?$/.test(
      normalized,
    )
  ) {
    normalized = `${normalized}Z`;
  }
  const parsed = Date.parse(normalized);
  return Number.isFinite(parsed) ? parsed : null;
}

function formatRelativeDelta(diffMs: number): string {
  const absSec = Math.round(Math.abs(diffMs) / 1000);
  if (absSec < 60) {
    return diffMs >= 0 ? `in ${absSec}s` : `${absSec}s ago`;
  }
  const absMin = Math.round(absSec / 60);
  if (absMin < 60) {
    return diffMs >= 0 ? `in ${absMin}m` : `${absMin}m ago`;
  }
  const absHrs = Math.round(absMin / 60);
  if (absHrs < 48) {
    return diffMs >= 0 ? `in ${absHrs}h` : `${absHrs}h ago`;
  }
  const absDays = Math.round(absHrs / 24);
  return diffMs >= 0 ? `in ${absDays}d` : `${absDays}d ago`;
}

export function getScheduleTimingState(
  wf: Workflow,
  nowMs = Date.now(),
): ScheduleTimingInfo {
  const status = (wf.status ?? "CREATED").toUpperCase();
  const scheduledMs = parseScheduledAtMs(wf.scheduledAt);

  if (status === "COMPLETED") {
    return {
      kind: "COMPLETED",
      label: "Executed",
      relativeText: scheduledMs !== null ? formatRelativeDelta(scheduledMs - nowMs) : "-",
      tone: "success",
    };
  }
  if (status === "FAILED") {
    return {
      kind: "FAILED",
      label: "Failed",
      relativeText: scheduledMs !== null ? formatRelativeDelta(scheduledMs - nowMs) : "-",
      tone: "error",
    };
  }
  if (status === "CANCELLED") {
    return {
      kind: "CANCELLED",
      label: "Cancelled",
      relativeText: "-",
      tone: "neutral",
    };
  }
  if (status === "PAUSED") {
    return {
      kind: "PAUSED",
      label: "Paused",
      relativeText: scheduledMs !== null ? formatRelativeDelta(scheduledMs - nowMs) : "-",
      tone: "warning",
    };
  }
  if (status === "RUNNING") {
    return {
      kind: "RUNNING",
      label: "Running",
      relativeText: "active",
      tone: "info",
    };
  }

  // CREATED
  if (scheduledMs !== null && scheduledMs <= nowMs) {
    return {
      kind: "DUE",
      label: "Due / Claiming",
      relativeText: formatRelativeDelta(scheduledMs - nowMs),
      tone: "warning",
    };
  }
  return {
    kind: "UPCOMING",
    label: "Upcoming",
    relativeText: scheduledMs !== null ? formatRelativeDelta(scheduledMs - nowMs) : "unscheduled",
    tone: "accent",
  };
}

export function computeScheduleOverviewMetrics(
  schedules: Workflow[],
  nowMs = Date.now(),
): ScheduleOverviewMetrics {
  let upcomingCount = 0;
  let dueOrRunningCount = 0;
  let pausedCount = 0;
  let completedCount = 0;
  let failedCount = 0;

  for (const wf of schedules) {
    const info = getScheduleTimingState(wf, nowMs);
    if (info.kind === "UPCOMING") upcomingCount += 1;
    else if (info.kind === "DUE" || info.kind === "RUNNING") {
      dueOrRunningCount += 1;
    } else if (info.kind === "PAUSED") pausedCount += 1;
    else if (info.kind === "COMPLETED") completedCount += 1;
    else if (info.kind === "FAILED") failedCount += 1;
  }

  return {
    totalScheduled: schedules.length,
    upcomingCount,
    dueOrRunningCount,
    pausedCount,
    completedCount,
    failedCount,
  };
}

export function filterAndSortSchedules(
  schedules: Workflow[],
  searchQuery: string,
  statusFilter: string,
  timingFilter: ScheduleTimingFilter,
  sortKey: ScheduleSortKey,
  nowMs = Date.now(),
): Workflow[] {
  const q = searchQuery.trim().toLowerCase();

  const filtered = schedules.filter((wf) => {
    if (
      statusFilter !== "ALL" &&
      wf.status.toUpperCase() !== statusFilter.toUpperCase()
    ) {
      return false;
    }
    if (timingFilter !== "ALL") {
      const info = getScheduleTimingState(wf, nowMs);
      if (timingFilter === "UPCOMING" && info.kind !== "UPCOMING") return false;
      if (
        timingFilter === "DUE" &&
        info.kind !== "DUE" &&
        info.kind !== "RUNNING"
      ) {
        return false;
      }
      if (
        timingFilter === "EXECUTED" &&
        info.kind !== "COMPLETED" &&
        info.kind !== "FAILED" &&
        info.kind !== "CANCELLED"
      ) {
        return false;
      }
    }
    if (!q) return true;
    const idMatch = String(wf.id).includes(q) || `#${wf.id}`.includes(q);
    const nameMatch = wf.name.toLowerCase().includes(q);
    const goalMatch = (wf.goal ?? "").toLowerCase().includes(q);
    return idMatch || nameMatch || goalMatch;
  });

  const sorted = [...filtered];
  sorted.sort((a, b) => {
    switch (sortKey) {
      case "scheduled-asc": {
        const aMs = parseScheduledAtMs(a.scheduledAt) ?? Number.MAX_SAFE_INTEGER;
        const bMs = parseScheduledAtMs(b.scheduledAt) ?? Number.MAX_SAFE_INTEGER;
        if (aMs !== bMs) return aMs - bMs;
        return b.id - a.id;
      }
      case "scheduled-desc": {
        const aMs = parseScheduledAtMs(a.scheduledAt) ?? -1;
        const bMs = parseScheduledAtMs(b.scheduledAt) ?? -1;
        if (bMs !== aMs) return bMs - aMs;
        return b.id - a.id;
      }
      case "id-desc":
        return b.id - a.id;
      case "name-asc":
        return a.name.localeCompare(b.name, undefined, { sensitivity: "base" });
      case "status-asc":
        return a.status.localeCompare(b.status) || b.id - a.id;
    }
  });

  return sorted;
}

const LOCAL_DATETIME_REGEX = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2})?$/;

export function validateScheduleCreateInput(
  input: { name: string; goal: string; scheduledAtLocal: string },
  nowMs = Date.now(),
): { valid: boolean; error: string | null } {
  const name = input.name.trim();
  const goal = input.goal.trim();
  const scheduled = input.scheduledAtLocal.trim();

  if (!name) {
    return { valid: false, error: "Schedule / workflow name is required." };
  }
  if (name.length > 160) {
    return {
      valid: false,
      error: "Name must be 160 characters or fewer.",
    };
  }
  if (!goal) {
    return { valid: false, error: "Goal / description is required." };
  }
  if (!scheduled || !LOCAL_DATETIME_REGEX.test(scheduled)) {
    return {
      valid: false,
      error: "Select a valid schedule date and time.",
    };
  }
  const parsedMs = Date.parse(scheduled);
  if (!Number.isFinite(parsedMs)) {
    return { valid: false, error: "Invalid schedule date and time." };
  }
  if (parsedMs <= nowMs) {
    return {
      valid: false,
      error: "Scheduled execution time must be in the future.",
    };
  }
  return { valid: true, error: null };
}

export function formatLocalDateTimeForBackend(localDateTimeInput: string): string {
  const trimmed = localDateTimeInput.trim();
  if (/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(trimmed)) {
    return `${trimmed}:00`;
  }
  return trimmed;
}

/**
 * Converts a browser-local datetime string (YYYY-MM-DDTHH:mm or YYYY-MM-DDTHH:mm:ss)
 * to a UTC LocalDateTime string (YYYY-MM-DDTHH:mm:ss) matching WorkflowScheduler's UTC clock.
 */
export function convertLocalDateTimeToUtcIso(
  localDateTimeInput: string,
): string | null {
  const trimmed = localDateTimeInput.trim();
  if (!LOCAL_DATETIME_REGEX.test(trimmed)) {
    return null;
  }
  const parsed = new Date(trimmed);
  if (Number.isNaN(parsed.getTime())) {
    return null;
  }
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${parsed.getUTCFullYear()}-${pad(parsed.getUTCMonth() + 1)}-${pad(parsed.getUTCDate())}T${pad(parsed.getUTCHours())}:${pad(parsed.getUTCMinutes())}:${pad(parsed.getUTCSeconds())}`;
}

export function buildPresetLocalDateTime(
  offsetMinutes: number,
  nowMs = Date.now(),
): string {
  const d = new Date(nowMs + offsetMinutes * 60_000);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

export function formatScheduledAtDisplay(scheduledAt?: string | null): string {
  const ms = parseScheduledAtMs(scheduledAt);
  if (ms === null) return "Not scheduled";
  return new Date(ms).toLocaleString(undefined, {
    year: "numeric",
    month: "short",
    day: "numeric",
    hour: "2-digit",
    minute: "2-digit",
  });
}

export function getBrowserTimeZone(): string {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || "Local";
  } catch {
    return "Local";
  }
}
