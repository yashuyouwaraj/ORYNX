"use client";

import Button from "@mui/material/Button";
import { AlertTriangle, CheckCircle2, RotateCcw, ShieldAlert } from "lucide-react";

import { StatusBadge } from "@/components/ui/StatusBadge";
import type { WorkflowLifecycleAction } from "@/types/workflow";
import type {
  ExecutionOperationalSummary,
  FailedTaskDiagnostic,
} from "@/utils/operationalControlHelpers";

export interface OperationalControlBarProps {
  summary: ExecutionOperationalSummary;
  failedDiagnostics: FailedTaskDiagnostic[];
  actionInFlight: WorkflowLifecycleAction | null;
  onRequestRetry: () => void;
  onInspectFailures: () => void;
  onSelectTask: (taskId: number) => void;
}

export default function OperationalControlBar({
  summary,
  failedDiagnostics,
  actionInFlight,
  onRequestRetry,
  onInspectFailures,
  onSelectTask,
}: OperationalControlBarProps) {
  const {
    workflowStatus,
    activeExecution,
    isSelectedHistorical,
    totalTasks,
    runningTasks,
    pendingTasks,
    retryingTasks,
    failedTasks,
    completedTasks,
    totalTaskRetries,
    canRetryExecution,
    isTerminal,
  } = summary;

  return (
    <section
      aria-label="Execution operational overview"
      className="space-y-2.5 rounded-lg border border-[#30363D] bg-[#161A1F] p-3.5"
    >
      <div className="flex flex-col gap-2.5 lg:flex-row lg:items-center lg:justify-between">
        <div className="flex flex-wrap items-center gap-2 text-xs">
          <span className="text-[11px] font-semibold uppercase tracking-[0.05em] text-[#9AA3AD]">
            Operational State
          </span>
          <span className="text-[#414850]">·</span>
          {activeExecution ? (
            <span className="inline-flex items-center gap-1.5 font-mono text-xs text-[#E6E8EB]">
              <span>
                {isSelectedHistorical ? "Selected " : ""}Exec #{activeExecution.id}
              </span>
              <StatusBadge status={activeExecution.status} />
            </span>
          ) : (
            <span className="font-mono text-xs text-[#9AA3AD]">
              No execution attempt recorded
            </span>
          )}
          <span className="text-[#414850]">·</span>
          <span className="font-mono text-[11px] text-[#9AA3AD]">
            {totalTaskRetries} task {totalTaskRetries === 1 ? "retry" : "retries"}
          </span>
        </div>

        <div className="flex flex-wrap items-center gap-1.5 font-mono text-[11px]">
          <span className="rounded border border-[#30363D] bg-[#111418] px-2 py-0.5 text-[#9AA3AD]">
            Total {totalTasks}
          </span>
          <span className="rounded border border-[#5C85A6]/35 bg-[#5C85A6]/10 px-2 py-0.5 text-[#7BA6C9]">
            Running {runningTasks}
          </span>
          <span className="rounded border border-[#30363D] bg-[#111418] px-2 py-0.5 text-[#9AA3AD]">
            Pending {pendingTasks}
          </span>
          {retryingTasks > 0 && (
            <span className="rounded border border-[#D6A35D]/40 bg-[#D6A35D]/12 px-2 py-0.5 text-[#E4B87A]">
              Retrying {retryingTasks}
            </span>
          )}
          <span
            className={`rounded border px-2 py-0.5 ${
              failedTasks > 0
                ? "border-[#D96C6C]/45 bg-[#D96C6C]/12 text-[#E88B8B]"
                : "border-[#30363D] bg-[#111418] text-[#9AA3AD]"
            }`}
          >
            Failed {failedTasks}
          </span>
          <span className="rounded border border-[#3D9970]/35 bg-[#3D9970]/10 px-2 py-0.5 text-[#5CC293]">
            Done {completedTasks}
          </span>
        </div>
      </div>

      {canRetryExecution && (
        <div
          role="region"
          aria-label="Execution recovery controls"
          className="flex flex-col justify-between gap-3 rounded-md border border-[#D96C6C]/35 bg-[#D96C6C]/[0.07] px-3.5 py-2.5 sm:flex-row sm:items-center"
        >
          <div className="min-w-0 space-y-1">
            <div className="flex items-center gap-2 text-xs font-medium text-[#E88B8B]">
              <ShieldAlert className="h-4 w-4 shrink-0" aria-hidden="true" />
              <span>
                Execution failed
                {failedDiagnostics.length > 0
                  ? ` (${failedDiagnostics.length} failed task${failedDiagnostics.length === 1 ? "" : "s"})`
                  : ""}
              </span>
            </div>
            {failedDiagnostics[0] ? (
              <p className="truncate text-[11px] text-[#E6E8EB]/90">
                <button
                  type="button"
                  onClick={() => onSelectTask(failedDiagnostics[0].taskId)}
                  className="font-mono text-[#4FB8A9] underline-offset-2 hover:underline"
                >
                  {failedDiagnostics[0].taskKey}
                </button>
                {": "}
                {failedDiagnostics[0].sanitizedError}
              </p>
            ) : (
              <p className="text-[11px] text-[#9AA3AD]">
                Recovery operates at the workflow execution level via orchestrator-service (PATCH /retry).
              </p>
            )}
          </div>

          <div className="flex shrink-0 flex-wrap items-center gap-2">
            <Button
              variant="outlined"
              size="small"
              onClick={onInspectFailures}
            >
              Inspect Failures
            </Button>
            <Button
              variant="contained"
              size="small"
              disabled={actionInFlight !== null}
              onClick={onRequestRetry}
              startIcon={<RotateCcw className="h-3.5 w-3.5" />}
            >
              {actionInFlight === "retry"
                ? "Retrying..."
                : "Retry Failed Execution"}
            </Button>
          </div>
        </div>
      )}

      {!canRetryExecution && isTerminal && (
        <div className="flex items-center gap-2 rounded-md border border-[#30363D] bg-[#111418] px-3 py-2 text-[11px] text-[#9AA3AD]">
          {workflowStatus === "COMPLETED" ? (
            <CheckCircle2
              className="h-3.5 w-3.5 shrink-0 text-[#5CC293]"
              aria-hidden="true"
            />
          ) : (
            <AlertTriangle
              className="h-3.5 w-3.5 shrink-0 text-[#9AA3AD]"
              aria-hidden="true"
            />
          )}
          <span>
            Workflow is in terminal state{" "}
            <code className="font-mono text-[#E6E8EB]">{workflowStatus}</code>. No
            further lifecycle transitions are permitted.
          </span>
        </div>
      )}
    </section>
  );
}
