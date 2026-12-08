"use client";

import Button from "@mui/material/Button";
import Link from "next/link";
import { AlertCircle, ExternalLink, Info, RefreshCw, RotateCcw } from "lucide-react";

import { SectionHeader } from "@/components/ui/SectionHeader";
import { EmptyState } from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import type { WorkflowTaskNode } from "@/types/graph";
import type { TimelineEvent } from "@/types/timeline";
import type { WorkflowLifecycleAction } from "@/types/workflow";
import {
  formatEventTitle,
  formatTimelineTimestamp,
} from "@/utils/timelineHelpers";
import {
  formatEpochTimestamp,
  sanitizeDisplayText,
} from "@/utils/workflowDetailHelpers";
import { classifyTaskFailure } from "@/utils/developerExperienceHelpers";

export interface LogsAndErrorsPanelProps {
  workflowStatus?: string;
  tasks: WorkflowTaskNode[];
  timelineEvents: TimelineEvent[];
  actionInFlight?: WorkflowLifecycleAction | null;
  onRefresh: () => void;
  onSelectTask: (taskId: number) => void;
  onRequestRetry?: () => void;
}

export default function LogsAndErrorsPanel({
  workflowStatus,
  tasks,
  timelineEvents,
  actionInFlight = null,
  onRefresh,
  onSelectTask,
  onRequestRetry,
}: LogsAndErrorsPanelProps) {
  const failedTasks = tasks.filter(
    (t) =>
      (t.errorMessage && t.errorMessage.trim() !== "") ||
      t.status === "FAILED",
  );

  const errorEvents = timelineEvents.filter(
    (ev) =>
      ev.outcome === "FAILURE" ||
      ev.outcome === "WARNING" ||
      ev.outcome === "RETRY" ||
      Boolean(ev.errorCode),
  );

  return (
    <div className="space-y-4">
      <SectionHeader
        title="Errors & Diagnostic Context"
        count={failedTasks.length + errorEvents.length}
        subtitle="Task-level error messages and failure/retry audit events"
        actions={
          <Button
            variant="outlined"
            size="small"
            onClick={onRefresh}
            startIcon={<RefreshCw className="h-3.5 w-3.5" />}
          >
            Refresh
          </Button>
        }
      />

      <div
        role="note"
        className="flex items-start gap-2.5 rounded-lg border border-[#243656] bg-[#0C1628] px-3.5 py-2.5 text-xs text-[#9FB1CA]"
      >
        <Info className="mt-0.5 h-3.5 w-3.5 shrink-0 text-[#F7B267]" />
        <p className="leading-5">
          Raw container stdout/Loki log streaming is not exposed by a backend
          REST endpoint. Use task error diagnostics below or open any correlated
          W3C trace in{" "}
          <Link
            href="/observability"
            className="text-[#F7B267] hover:text-[#66CBB8]"
          >
            Observability &amp; Traces
          </Link>{" "}
          (which links to Grafana Tempo &amp; Loki).
        </p>
      </div>

      {workflowStatus?.toUpperCase() === "FAILED" && onRequestRetry && (
        <div className="flex flex-col justify-between gap-2.5 rounded-lg border border-[#D96C6C]/35 bg-[#D96C6C]/[0.07] px-3.5 py-2.5 sm:flex-row sm:items-center">
          <div className="text-xs text-[#F1F5FA]">
            <p className="font-medium text-[#E88B8B]">
              Execution-level recovery available
            </p>
            <p className="mt-0.5 text-[11px] text-[#9FB1CA]">
              orchestrator-service retries at the workflow execution level (PATCH /retry); single-task retry endpoints are not exposed.
            </p>
          </div>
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
      )}

      {/* Task Error Messages */}
      <div className="space-y-2">
        <h3 className="text-xs font-semibold uppercase tracking-wider text-zinc-400">
          Task Failures ({failedTasks.length})
        </h3>
        {failedTasks.length === 0 ? (
          <EmptyState
            compact
            title="No task errors recorded"
            description="Failed tasks and their backend error messages will appear here."
          />
        ) : (
          <div className="space-y-2">
            {failedTasks.map((task) => {
              const diagnosis = classifyTaskFailure(task.errorMessage);
              return (
              <div
                key={task.id}
                className="rounded-md border border-rose-500/25 bg-rose-500/[0.05] p-3 text-xs"
              >
                <div className="flex items-center justify-between gap-2">
                  <button
                    type="button"
                    onClick={() => onSelectTask(task.id)}
                    className="truncate font-medium text-[#F1F5FA] hover:text-cyan-300"
                  >
                    {task.name}{" "}
                    <span className="font-mono text-[11px] text-zinc-400">
                      ({task.taskKey ?? `#${task.id}`})
                    </span>
                  </button>
                  <div className="flex items-center gap-1.5">
                    {diagnosis && (
                      <span className="rounded border border-rose-500/30 bg-rose-500/10 px-1.5 py-0.5 font-mono text-[10px] text-rose-200">
                        {diagnosis.label}
                      </span>
                    )}
                    <StatusBadge status={task.status ?? "FAILED"} />
                  </div>
                </div>

                {task.errorMessage && (
                  <p className="mt-2 break-words rounded border border-[#1B2B48] bg-[#070E1B] p-2 font-mono text-[11px] text-rose-200">
                    {sanitizeDisplayText(task.errorMessage)}
                  </p>
                )}

                {diagnosis && (
                  <div className="mt-2 flex flex-wrap items-center justify-between gap-2 text-[11px] text-[#9FB1CA]">
                    <span>{diagnosis.guidance}</span>
                    {diagnosis.actionHref && diagnosis.actionLabel && (
                      <Link
                        href={diagnosis.actionHref}
                        className="inline-flex items-center gap-1 font-medium text-[#F7B267] hover:text-[#66CBB8]"
                      >
                        {diagnosis.actionLabel}
                        <ExternalLink className="h-3 w-3" />
                      </Link>
                    )}
                  </div>
                )}

                <div className="mt-2 flex flex-wrap items-center gap-3 font-mono text-[10px] text-zinc-500">
                  <span>
                    Retries: {task.retryCount ?? 0}/{task.maxRetries ?? 0}
                  </span>
                  <span>
                    Completed: {formatEpochTimestamp(task.completedAt)}
                  </span>
                </div>
              </div>
              );
            })}
          </div>
        )}
      </div>

      {/* Diagnostic Failure / Retry Timeline Events */}
      <div className="space-y-2">
        <h3 className="text-xs font-semibold uppercase tracking-wider text-zinc-400">
          Failure &amp; Retry Audit Events ({errorEvents.length})
        </h3>
        {errorEvents.length === 0 ? (
          <EmptyState
            compact
            title="No failure or retry events"
            description="No FAILURE, WARNING, or RETRY audit events in the current timeline window."
          />
        ) : (
          <div className="space-y-2">
            {errorEvents.map((ev, idx) => (
              <div
                key={String(ev.eventId ?? ev.id ?? idx)}
                className="rounded-md border border-[#243656] bg-[#0C1628] p-3 text-xs"
              >
                <div className="flex items-start justify-between gap-2">
                  <div className="flex min-w-0 items-start gap-2">
                    <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-amber-400" />
                    <div className="min-w-0">
                      <p className="truncate font-medium text-[#F1F5FA]">
                        {formatEventTitle(ev)}
                      </p>
                      {ev.message && (
                        <p className="mt-0.5 break-words text-[11px] text-zinc-400">
                          {sanitizeDisplayText(ev.message)}
                        </p>
                      )}
                    </div>
                  </div>
                  <StatusBadge status={ev.outcome ?? "WARNING"} />
                </div>

                <div className="mt-2 flex flex-wrap items-center justify-between gap-2 font-mono text-[10px] text-zinc-500">
                  <div className="flex flex-wrap items-center gap-2.5">
                    <span>{formatTimelineTimestamp(ev.timestamp)}</span>
                    {ev.sourceService && <span>{ev.sourceService}</span>}
                    {ev.errorCode && (
                      <span className="text-rose-300">{ev.errorCode}</span>
                    )}
                  </div>

                  {ev.traceId && (
                    <Link
                      href={`/observability?traceId=${encodeURIComponent(ev.traceId)}`}
                      className="inline-flex items-center gap-1 font-sans text-[11px] font-medium text-cyan-400 hover:text-cyan-300"
                    >
                      Inspect trace
                      <ExternalLink className="h-3 w-3" />
                    </Link>
                  )}
                </div>
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
}
