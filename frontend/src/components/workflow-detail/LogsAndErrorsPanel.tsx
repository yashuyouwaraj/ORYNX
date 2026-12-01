"use client";

import Button from "@mui/material/Button";
import Link from "next/link";
import { AlertCircle, ExternalLink, Info, RefreshCw } from "lucide-react";

import { SectionHeader } from "@/components/ui/SectionHeader";
import { EmptyState } from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import type { WorkflowTaskNode } from "@/types/graph";
import type { TimelineEvent } from "@/types/timeline";
import {
  formatEventTitle,
  formatTimelineTimestamp,
} from "@/utils/timelineHelpers";
import {
  formatEpochTimestamp,
  sanitizeDisplayText,
} from "@/utils/workflowDetailHelpers";

export interface LogsAndErrorsPanelProps {
  tasks: WorkflowTaskNode[];
  timelineEvents: TimelineEvent[];
  onRefresh: () => void;
  onSelectTask: (taskId: number) => void;
}

export default function LogsAndErrorsPanel({
  tasks,
  timelineEvents,
  onRefresh,
  onSelectTask,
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
        className="flex items-start gap-2.5 rounded-lg border border-white/[0.08] bg-[#0F1116] px-3.5 py-2.5 text-xs text-zinc-400"
      >
        <Info className="mt-0.5 h-3.5 w-3.5 shrink-0 text-cyan-400" />
        <p className="leading-5">
          Raw container stdout/Loki log streaming is not exposed by a backend
          REST endpoint. Use task error diagnostics below or open any correlated
          W3C trace in{" "}
          <Link
            href="/observability"
            className="text-cyan-400 hover:text-cyan-300"
          >
            Observability &amp; Traces
          </Link>{" "}
          (which links to Grafana Tempo &amp; Loki).
        </p>
      </div>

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
            {failedTasks.map((task) => (
              <div
                key={task.id}
                className="rounded-md border border-rose-500/25 bg-rose-500/[0.05] p-3 text-xs"
              >
                <div className="flex items-center justify-between gap-2">
                  <button
                    type="button"
                    onClick={() => onSelectTask(task.id)}
                    className="truncate font-medium text-[#EDEDEF] hover:text-cyan-300"
                  >
                    {task.name}{" "}
                    <span className="font-mono text-[11px] text-zinc-400">
                      ({task.taskKey ?? `#${task.id}`})
                    </span>
                  </button>
                  <StatusBadge status={task.status ?? "FAILED"} />
                </div>

                {task.errorMessage && (
                  <p className="mt-2 break-words rounded border border-white/[0.06] bg-[#090A0D] p-2 font-mono text-[11px] text-rose-200">
                    {sanitizeDisplayText(task.errorMessage)}
                  </p>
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
            ))}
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
                className="rounded-md border border-white/[0.08] bg-[#0F1116] p-3 text-xs"
              >
                <div className="flex items-start justify-between gap-2">
                  <div className="flex min-w-0 items-start gap-2">
                    <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-amber-400" />
                    <div className="min-w-0">
                      <p className="truncate font-medium text-[#EDEDEF]">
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
