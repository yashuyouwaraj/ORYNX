import type {
  CreateWorkflowPayload,
  CreateWorkflowTaskPayload,
  DesignerTaskType,
  JoinPolicy,
  RetryPolicySpec,
} from "@/lib/designer/types";
import type { WorkflowTaskNode } from "@/types/graph";
import type { Workflow, WorkflowLifecycleAction } from "@/types/workflow";
import { sanitizeJsonPayload } from "@/utils/workflowDetailHelpers";

export const WORKFLOW_STATUS_OPTIONS = [
  "ALL",
  "CREATED",
  "RUNNING",
  "PAUSED",
  "COMPLETED",
  "FAILED",
  "CANCELLED",
] as const;

export type WorkflowStatusFilter = (typeof WORKFLOW_STATUS_OPTIONS)[number];

export type WorkflowSortKey =
  | "id-desc"
  | "id-asc"
  | "name-asc"
  | "name-desc"
  | "status-asc"
  | "started-desc";

export const WORKFLOW_SORT_OPTIONS: ReadonlyArray<{
  value: WorkflowSortKey;
  label: string;
}> = [
  { value: "id-desc", label: "ID (Newest first)" },
  { value: "id-asc", label: "ID (Oldest first)" },
  { value: "name-asc", label: "Name (A → Z)" },
  { value: "name-desc", label: "Name (Z → A)" },
  { value: "status-asc", label: "Status" },
  { value: "started-desc", label: "Started (Most recent)" },
];

export function filterAndSortWorkflows(
  workflows: Workflow[],
  searchQuery: string,
  statusFilter: WorkflowStatusFilter,
  sortKey: WorkflowSortKey,
): Workflow[] {
  const q = searchQuery.trim().toLowerCase();

  const filtered = workflows.filter((wf) => {
    if (
      statusFilter !== "ALL" &&
      wf.status.toUpperCase() !== statusFilter.toUpperCase()
    ) {
      return false;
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
      case "id-asc":
        return a.id - b.id;
      case "id-desc":
        return b.id - a.id;
      case "name-asc":
        return a.name.localeCompare(b.name, undefined, { sensitivity: "base" });
      case "name-desc":
        return b.name.localeCompare(a.name, undefined, { sensitivity: "base" });
      case "status-asc":
        return a.status.localeCompare(b.status) || b.id - a.id;
      case "started-desc": {
        const aStarted = a.startedAt ?? -1;
        const bStarted = b.startedAt ?? -1;
        if (bStarted !== aStarted) return bStarted - aStarted;
        return b.id - a.id;
      }
    }
  });

  return sorted;
}

export interface AvailableLifecycleActions {
  immediate: WorkflowLifecycleAction[];
  confirmRequired: WorkflowLifecycleAction[];
}

/**
 * Matches WorkflowService.java state transition rules:
 * - CREATED -> start, cancel (confirm)
 * - RUNNING -> pause, cancel (confirm)
 * - PAUSED  -> resume, cancel (confirm)
 * - FAILED  -> retry
 * - COMPLETED / CANCELLED -> terminal (no lifecycle actions)
 */
export function getAvailableLifecycleActions(
  status?: string,
): AvailableLifecycleActions {
  switch ((status ?? "").toUpperCase()) {
    case "CREATED":
      return { immediate: ["start"], confirmRequired: ["cancel"] };
    case "RUNNING":
      return { immediate: ["pause"], confirmRequired: ["cancel"] };
    case "PAUSED":
      return { immediate: ["resume"], confirmRequired: ["cancel"] };
    case "FAILED":
      return { immediate: ["retry"], confirmRequired: [] };
    default:
      return { immediate: [], confirmRequired: [] };
  }
}

export function validateWorkflowCreateInput(
  name: string,
  goal: string,
): { valid: boolean; error: string | null } {
  if (name.trim().length === 0) {
    return { valid: false, error: "Workflow name is required." };
  }
  if (name.trim().length > 160) {
    return {
      valid: false,
      error: "Workflow name must be 160 characters or fewer.",
    };
  }
  if (goal.trim().length === 0) {
    return { valid: false, error: "Workflow goal / description is required." };
  }
  return { valid: true, error: null };
}

const ALLOWED_TASK_TYPES = new Set<DesignerTaskType>([
  "HTTP_CALL",
  "GOOGLE_CONNECTOR",
  "TRANSFORM",
  "ECHO",
  "SIMULATED",
  "NOOP",
]);

function normalizeTaskType(raw?: string): DesignerTaskType {
  const upper = (raw ?? "NOOP").toUpperCase() as DesignerTaskType;
  return ALLOWED_TASK_TYPES.has(upper) ? upper : "NOOP";
}

function normalizeJoinPolicy(raw?: string): JoinPolicy {
  return raw?.toUpperCase() === "ANY_SUCCESS" ? "ANY_SUCCESS" : "ALL_SUCCESS";
}

function parseSanitizedObject(
  raw: string | null | undefined,
  contextLabel: string,
): Record<string, unknown> | undefined {
  if (!raw || raw.trim() === "") return undefined;
  const sanitized = sanitizeJsonPayload(raw, Number.MAX_SAFE_INTEGER);
  if (!sanitized) return undefined;
  try {
    const parsed: unknown = JSON.parse(sanitized.formatted);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>;
    }
    throw new Error(`${contextLabel} must be a JSON object.`);
  } catch (err) {
    throw new Error(
      err instanceof Error && err.message.includes("must be a JSON object")
        ? err.message
        : `Cannot safely duplicate workflow: malformed ${contextLabel}.`,
    );
  }
}

/**
 * Builds a clean CreateWorkflowPayload from an existing workflow and its tasks.
 * Explicitly omits execution history, runtime state (status, output, errorMessage,
 * startedAt, completedAt, retryCount), and sanitizes any raw credentials while
 * preserving {{secret:...}} references.
 */
export function buildDuplicateWorkflowPayload(
  source: Workflow,
  tasks: WorkflowTaskNode[],
  overrideName?: string,
  overrideGoal?: string,
): CreateWorkflowPayload {
  const name = (overrideName ?? `${source.name} (Copy)`).trim();
  const goal = (overrideGoal ?? source.goal ?? "").trim();

  const sortedTasks = [...tasks].sort(
    (a, b) => (a.executionOrder ?? 0) - (b.executionOrder ?? 0) || a.id - b.id,
  );

  const taskPayloads: CreateWorkflowTaskPayload[] = sortedTasks.map(
    (task, index) => {
      const taskKey =
        task.taskKey && task.taskKey.trim() !== ""
          ? task.taskKey.trim()
          : `task-${index + 1}`;
      const dependsOn = Array.isArray(task.dependsOn)
        ? task.dependsOn.filter((d) => typeof d === "string" && d.trim() !== "")
        : [];
      const config = parseSanitizedObject(
        task.configJson,
        `task '${taskKey}' configJson`,
      );
      const when = parseSanitizedObject(
        task.whenJson,
        `task '${taskKey}' whenJson`,
      );
      const retryPolicy = parseSanitizedObject(
        task.retryPolicyJson,
        `task '${taskKey}' retryPolicyJson`,
      ) as RetryPolicySpec | undefined;

      return {
        taskKey,
        name: task.name?.trim() || taskKey,
        taskType: normalizeTaskType(task.taskType),
        dependsOn,
        joinPolicy: normalizeJoinPolicy(task.joinPolicy ?? undefined),
        timeoutMs:
          typeof task.timeoutMs === "number" && task.timeoutMs > 0
            ? task.timeoutMs
            : 30_000,
        maxRetries:
          typeof task.maxRetries === "number" && task.maxRetries >= 0
            ? task.maxRetries
            : 3,
        ...(config ? { config } : {}),
        ...(when ? { when } : {}),
        ...(retryPolicy ? { retryPolicy } : {}),
      };
    },
  );

  return {
    name,
    goal,
    tasks: taskPayloads,
  };
}

export function formatEpochTimestamp(epochMs?: number | null): string {
  if (typeof epochMs !== "number" || !Number.isFinite(epochMs) || epochMs <= 0) {
    return "Not started";
  }
  return new Date(epochMs).toLocaleString(undefined, {
    month: "short",
    day: "numeric",
    hour: "2-digit",
    minute: "2-digit",
  });
}
