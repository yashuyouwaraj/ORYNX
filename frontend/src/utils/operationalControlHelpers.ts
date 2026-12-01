import type { WorkflowTaskNode } from "@/types/graph";
import type {
  Workflow,
  WorkflowExecution,
  WorkflowLifecycleAction,
} from "@/types/workflow";
import { sanitizeDisplayText } from "@/utils/workflowDetailHelpers";
import { getAvailableLifecycleActions } from "@/utils/workflowManagementHelpers";

export interface ExecutionOperationalSummary {
  workflowStatus: string;
  activeExecution: WorkflowExecution | null;
  latestExecution: WorkflowExecution | null;
  isSelectedHistorical: boolean;
  totalTasks: number;
  runningTasks: number;
  pendingTasks: number;
  retryingTasks: number;
  failedTasks: number;
  completedTasks: number;
  totalTaskRetries: number;
  canRetryExecution: boolean;
  canCancelExecution: boolean;
  isTerminal: boolean;
}

export interface ActionConfirmationSpec {
  requiresConfirm: boolean;
  title: string;
  description: string;
  confirmLabel: string;
  tone: "error" | "warning";
}

export interface FailedTaskDiagnostic {
  taskId: number;
  taskKey: string;
  name: string;
  status: string;
  retryCount: number;
  maxRetries: number;
  sanitizedError: string;
}

export function getOperationalLifecycleActions(status?: string) {
  return getAvailableLifecycleActions(status);
}

export function getActionConfirmationSpec(
  action: WorkflowLifecycleAction,
  workflowName?: string,
  workflowId?: number | null,
): ActionConfirmationSpec {
  const label = workflowName ? `${workflowName} (#${workflowId ?? "?"})` : `Workflow #${workflowId ?? "?"}`;
  if (action === "cancel") {
    return {
      requiresConfirm: true,
      title: `Cancel ${label}?`,
      description:
        "Cancelling transitions the workflow to CANCELLED, halts active execution, and cannot be undone.",
      confirmLabel: "Confirm Cancel",
      tone: "error",
    };
  }
  if (action === "retry") {
    return {
      requiresConfirm: true,
      title: `Retry Execution for ${label}?`,
      description:
        "Triggers execution-level recovery via orchestrator-service (PATCH /retry), transitioning the FAILED workflow back to RUNNING.",
      confirmLabel: "Confirm Retry",
      tone: "warning",
    };
  }
  return {
    requiresConfirm: false,
    title: "",
    description: "",
    confirmLabel: "",
    tone: "warning",
  };
}

export function computeExecutionOperationalSummary(
  workflow: Workflow | null,
  tasks: WorkflowTaskNode[],
  executions: WorkflowExecution[],
  selectedExecutionId: number | null,
): ExecutionOperationalSummary {
  const workflowStatus = (workflow?.status ?? "UNKNOWN").toUpperCase();
  const latestExecution =
    executions.length > 0
      ? executions.reduce((latest, cur) => {
          const curStart = cur.startedAt ?? -1;
          const latestStart = latest.startedAt ?? -1;
          if (curStart !== latestStart) {
            return curStart > latestStart ? cur : latest;
          }
          return cur.id > latest.id ? cur : latest;
        })
      : null;
  const selectedExecution =
    selectedExecutionId !== null
      ? executions.find((e) => e.id === selectedExecutionId)
      : undefined;
  const activeExecution = selectedExecution ?? latestExecution;
  const isSelectedHistorical = Boolean(
    selectedExecution &&
      latestExecution &&
      selectedExecution.id !== latestExecution.id,
  );

  let runningTasks = 0;
  let pendingTasks = 0;
  let retryingTasks = 0;
  let failedTasks = 0;
  let completedTasks = 0;
  let totalTaskRetries = 0;

  for (const task of tasks) {
    const st = (task.status ?? "PENDING").toUpperCase();
    if (st === "RUNNING") runningTasks += 1;
    else if (st === "RETRYING") retryingTasks += 1;
    else if (st === "FAILED") failedTasks += 1;
    else if (st === "COMPLETED") completedTasks += 1;
    else if (st === "PENDING" || st === "WAITING" || st === "CREATED") {
      pendingTasks += 1;
    }
    if (typeof task.retryCount === "number" && task.retryCount > 0) {
      totalTaskRetries += task.retryCount;
    }
  }

  const actions = getAvailableLifecycleActions(workflowStatus);
  const canRetryExecution =
    actions.immediate.includes("retry") ||
    actions.confirmRequired.includes("retry");
  const canCancelExecution = actions.confirmRequired.includes("cancel");
  const isTerminal =
    workflowStatus === "COMPLETED" || workflowStatus === "CANCELLED";

  return {
    workflowStatus,
    activeExecution,
    latestExecution,
    isSelectedHistorical,
    totalTasks: tasks.length,
    runningTasks,
    pendingTasks,
    retryingTasks,
    failedTasks,
    completedTasks,
    totalTaskRetries,
    canRetryExecution,
    canCancelExecution,
    isTerminal,
  };
}

export function buildFailedTaskDiagnostics(
  tasks: WorkflowTaskNode[],
): FailedTaskDiagnostic[] {
  return tasks
    .filter(
      (t) =>
        (t.status ?? "").toUpperCase() === "FAILED" ||
        Boolean(t.errorMessage && t.errorMessage.trim() !== ""),
    )
    .map((t) => ({
      taskId: t.id,
      taskKey: t.taskKey ?? `task-${t.id}`,
      name: t.name ?? t.taskKey ?? `Task #${t.id}`,
      status: (t.status ?? "FAILED").toUpperCase(),
      retryCount: t.retryCount ?? 0,
      maxRetries: t.maxRetries ?? 0,
      sanitizedError: t.errorMessage
        ? sanitizeDisplayText(t.errorMessage)
        : "No backend error message recorded.",
    }));
}
