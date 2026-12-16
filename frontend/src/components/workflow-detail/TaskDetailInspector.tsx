"use client";

import Link from "next/link";
import { AlertCircle, ExternalLink } from "lucide-react";

import { EmptyState } from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import type { WorkflowTaskNode } from "@/types/graph";
import type { TimelineEvent } from "@/types/timeline";
import type { Workflow } from "@/types/workflow";
import {
  formatDurationMs,
  formatEpochTimestamp,
  sanitizeDisplayText,
  sanitizeJsonPayload,
} from "@/utils/workflowDetailHelpers";
import { classifyTaskFailure } from "@/utils/developerExperienceHelpers";

export interface TaskDetailInspectorProps {
  workflow: Workflow | null;
  task: WorkflowTaskNode | null;
  allTasks: WorkflowTaskNode[];
  timelineEvents: TimelineEvent[];
  onSelectTaskByKey: (taskKey: string) => void;
}

function JsonBlock({
  label,
  raw,
}: {
  label: string;
  raw?: string | null;
}) {
  const sanitized = sanitizeJsonPayload(raw);
  if (!sanitized) return null;

  return (
    <div className="space-y-1">
      <div className="flex items-center justify-between text-[11px] text-zinc-400">
        <span className="font-medium">{label}</span>
        {sanitized.truncated && (
          <span className="font-mono text-[10px] text-amber-300">
            truncated
          </span>
        )}
      </div>
      <pre className="max-h-48 overflow-auto rounded-md border border-[#1B2B48] bg-[#070E1B] p-2.5 font-mono text-[11px] leading-4 text-zinc-300">
        {sanitized.formatted}
      </pre>
    </div>
  );
}

function extractControlFlowSummary(outputJson?: string | null): {
  chips: string[];
  childExecId: number | null;
  targetWfId: number | null;
} | null {
  if (!outputJson) return null;
  try {
    const parsed = JSON.parse(outputJson) as Record<string, unknown>;
    const chips: string[] = [];
    if (typeof parsed.branch === "string") chips.push(`Branch: ${parsed.branch}`);
    if (typeof parsed.matchedCase === "string") chips.push(`Case: ${parsed.matchedCase}`);
    if (typeof parsed.sourceCount === "number") chips.push(`Merged sources: ${parsed.sourceCount}`);
    if (typeof parsed.itemsProcessed === "number") chips.push(`Loop items: ${parsed.itemsProcessed}`);
    if (parsed.resumedByTimer === true) chips.push("Resumed by durable timer");
    if (typeof parsed.rowCount === "number") chips.push(`CSV rows: ${parsed.rowCount}`);
    if (typeof parsed.selectorCount === "number") chips.push(`HTML selectors: ${parsed.selectorCount}`);
    const childExecId = typeof parsed.childExecutionId === "number" ? parsed.childExecutionId : null;
    const targetWfId = typeof parsed.targetWorkflowId === "number" ? parsed.targetWorkflowId : null;
    if (chips.length === 0 && childExecId === null) return null;
    return { chips, childExecId, targetWfId };
  } catch {
    return null;
  }
}

export default function TaskDetailInspector({
  workflow,
  task,
  allTasks,
  timelineEvents,
  onSelectTaskByKey,
}: TaskDetailInspectorProps) {
  if (!task) {
    return (
      <div className="flex h-full flex-col bg-[#0C1628]">
        <div className="border-b border-[#1B2B48] px-3.5 py-2.5">
          <p className="text-[11px] font-semibold uppercase tracking-[0.05em] text-zinc-400">
            Execution Inspector
          </p>
          <p className="mt-0.5 text-xs text-zinc-500">
            Workflow Definition &amp; Metadata
          </p>
        </div>

        <div className="flex-1 space-y-3.5 overflow-y-auto p-3.5 text-xs">
          {workflow ? (
            <>
              <div className="space-y-2 rounded-md border border-[#243656] bg-[#070E1B] p-3">
                <div className="flex items-center justify-between gap-2">
                  <span className="text-zinc-500">Workflow ID</span>
                  <span className="font-mono text-[#F1F5FA]">#{workflow.id}</span>
                </div>
                <div className="flex items-center justify-between gap-2">
                  <span className="text-zinc-500">Status</span>
                  <StatusBadge status={workflow.status} />
                </div>
                <div className="flex items-center justify-between gap-2">
                  <span className="text-zinc-500">Tasks</span>
                  <span className="font-mono tabular-nums text-[#F1F5FA]">
                    {allTasks.length}
                  </span>
                </div>
                <div className="flex items-center justify-between gap-2">
                  <span className="text-zinc-500">Started</span>
                  <span className="font-mono text-[11px] text-zinc-300">
                    {formatEpochTimestamp(workflow.startedAt)}
                  </span>
                </div>
                <div className="flex items-center justify-between gap-2">
                  <span className="text-zinc-500">Completed</span>
                  <span className="font-mono text-[11px] text-zinc-300">
                    {formatEpochTimestamp(workflow.completedAt)}
                  </span>
                </div>
                {workflow.userId !== undefined && workflow.userId !== null && (
                  <div className="flex items-center justify-between gap-2">
                    <span className="text-zinc-500">Owner User ID</span>
                    <span className="font-mono text-zinc-300">
                      #{workflow.userId}
                    </span>
                  </div>
                )}
              </div>

              <div className="space-y-1">
                <p className="text-[11px] font-medium text-zinc-400">Goal</p>
                <p className="rounded-md border border-[#243656] bg-[#070E1B] p-2.5 text-xs leading-5 text-zinc-300">
                  {workflow.goal}
                </p>
              </div>

              <EmptyState
                compact
                title="Select a task node"
                description="Click any node in the Execution Graph to inspect its timing, retries, sanitized config, output, and correlated traces."
              />
            </>
          ) : (
            <EmptyState
              compact
              title="No workflow loaded"
              description="Workflow metadata will appear here once loaded."
            />
          )}
        </div>
      </div>
    );
  }

  const taskTraces = Array.from(
    new Set(
      timelineEvents
        .filter((ev) => ev.taskId === task.id && ev.traceId)
        .map((ev) => ev.traceId as string),
    ),
  );

  const duration = formatDurationMs(task.startedAt, task.completedAt);
  const deps = task.dependsOn ?? [];
  const failureDiagnosis = classifyTaskFailure(task.errorMessage);

  return (
    <div className="flex h-full flex-col bg-[#0C1628]">
      <div className="flex items-center justify-between gap-2 border-b border-[#1B2B48] px-3.5 py-2.5">
        <div className="min-w-0">
          <p className="text-[11px] font-semibold uppercase tracking-[0.05em] text-zinc-400">
            Task Inspector
          </p>
          <p className="truncate font-mono text-xs text-cyan-300">
            {task.taskKey ?? `task-${task.id}`}
          </p>
        </div>
        <StatusBadge status={task.status ?? "PENDING"} />
      </div>

      <div className="flex-1 space-y-3.5 overflow-y-auto p-3.5 text-xs">
        <div>
          <p className="text-[13px] font-semibold text-[#F1F5FA]">{task.name}</p>
          <p className="mt-0.5 font-mono text-[11px] text-zinc-500">
            ID #{task.id} · {task.taskType ?? "NOOP"} ·{" "}
            {task.joinPolicy ?? "ALL_SUCCESS"}
          </p>
          {task.agentKey && (
            <p className="mt-1 font-mono text-[11px] text-[#F7B267]">
              Assigned Agent: {task.agentKey}
            </p>
          )}
        </div>

        {task.errorMessage && (
          <div
            role="alert"
            className="space-y-2 rounded-md border border-rose-500/30 bg-rose-500/[0.08] p-2.5 text-[11px] text-rose-200"
          >
            <div className="flex items-start gap-2">
              <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-rose-400" />
              <div className="min-w-0 flex-1 space-y-1">
                {failureDiagnosis && (
                  <span className="inline-block rounded border border-rose-500/35 bg-rose-500/15 px-1.5 py-0.5 font-mono text-[10px] text-rose-200">
                    {failureDiagnosis.label}
                  </span>
                )}
                <p className="break-words font-mono">
                  {sanitizeDisplayText(task.errorMessage)}
                </p>
              </div>
            </div>
            {failureDiagnosis && (
              <div className="flex flex-wrap items-center justify-between gap-2 border-t border-rose-500/20 pt-2 text-[11px] text-zinc-300">
                <span>{failureDiagnosis.guidance}</span>
                {failureDiagnosis.actionHref && failureDiagnosis.actionLabel && (
                  <Link
                    href={failureDiagnosis.actionHref}
                    className="inline-flex items-center gap-1 font-medium text-[#F7B267] hover:text-[#66CBB8]"
                  >
                    {failureDiagnosis.actionLabel}
                    <ExternalLink className="h-3 w-3" />
                  </Link>
                )}
              </div>
            )}
          </div>
        )}

        <div className="grid grid-cols-2 gap-2 rounded-md border border-[#243656] bg-[#070E1B] p-3">
          <div>
            <p className="text-[10px] uppercase tracking-wider text-zinc-500">
              Duration
            </p>
            <p className="mt-0.5 font-mono text-xs font-medium tabular-nums text-[#F1F5FA]">
              {duration}
            </p>
          </div>
          <div>
            <p className="text-[10px] uppercase tracking-wider text-zinc-500">
              Retries
            </p>
            <p className="mt-0.5 font-mono text-xs font-medium tabular-nums text-[#F1F5FA]">
              {task.retryCount ?? 0} / {task.maxRetries ?? 0}
            </p>
          </div>
          <div>
            <p className="text-[10px] uppercase tracking-wider text-zinc-500">
              Timeout
            </p>
            <p className="mt-0.5 font-mono text-xs tabular-nums text-zinc-300">
              {task.timeoutMs ? `${task.timeoutMs} ms` : "-"}
            </p>
          </div>
          <div>
            <p className="text-[10px] uppercase tracking-wider text-zinc-500">
              Order
            </p>
            <p className="mt-0.5 font-mono text-xs tabular-nums text-zinc-300">
              {task.executionOrder ?? "-"}
            </p>
          </div>
          <div className="col-span-2 border-t border-[#1B2B48] pt-2">
            <p className="text-[10px] uppercase tracking-wider text-zinc-500">
              Timing Window
            </p>
            <p className="mt-0.5 font-mono text-[11px] text-zinc-400">
              Start: {formatEpochTimestamp(task.startedAt)}
            </p>
            <p className="font-mono text-[11px] text-zinc-400">
              End: {formatEpochTimestamp(task.completedAt)}
            </p>
          </div>
        </div>

        {/* Upstream Dependencies */}
        <div className="space-y-1.5">
          <p className="text-[11px] font-medium text-zinc-400">
            Dependencies ({deps.length})
          </p>
          {deps.length === 0 ? (
            <p className="font-mono text-[11px] text-zinc-500">
              Root task (no upstream dependencies)
            </p>
          ) : (
            <div className="flex flex-wrap gap-1.5">
              {deps.map((depKey) => (
                <button
                  key={depKey}
                  type="button"
                  onClick={() => onSelectTaskByKey(depKey)}
                  className="rounded border border-[#243656] bg-[#070E1B] px-2 py-0.5 font-mono text-[11px] text-cyan-300 transition-colors hover:border-cyan-400/50 hover:bg-[#12203A]"
                >
                  {depKey}
                </button>
              ))}
            </div>
          )}
        </div>

        {/* Correlated W3C Traces */}
        {taskTraces.length > 0 && (
          <div className="space-y-1.5">
            <p className="text-[11px] font-medium text-zinc-400">
              Correlated Traces ({taskTraces.length})
            </p>
            <div className="space-y-1">
              {taskTraces.map((traceId) => (
                <Link
                  key={traceId}
                  href={`/observability?traceId=${encodeURIComponent(traceId)}`}
                  className="flex items-center justify-between gap-2 rounded-md border border-[#243656] bg-[#070E1B] px-2.5 py-1.5 font-mono text-[11px] text-cyan-300 transition-colors hover:border-cyan-400/40 hover:bg-[#12203A]"
                >
                  <span className="truncate">{traceId}</span>
                  <ExternalLink className="h-3 w-3 shrink-0" />
                </Link>
              ))}
            </div>
          </div>
        )}

        {/* Phase 3 Control-Flow & Extraction Summary */}
        {(() => {
          const summary = extractControlFlowSummary(task.outputJson);
          if (!summary) return null;
          return (
            <div className="space-y-1.5 rounded-md border border-[#243656] bg-[#070E1B] p-2.5 text-[11px]">
              <p className="font-medium text-[#F7B267]">Control Flow Summary</p>
              <div className="flex flex-wrap gap-1.5">
                {summary.chips.map((c) => (
                  <span
                    key={c}
                    className="rounded border border-[#243656] bg-[#0B1120] px-2 py-0.5 font-mono text-[10px] text-zinc-200"
                  >
                    {c}
                  </span>
                ))}
                {summary.childExecId !== null && summary.targetWfId !== null && (
                  <Link
                    href={`/workflows/${summary.targetWfId}?executionId=${summary.childExecId}`}
                    className="inline-flex items-center gap-1 rounded border border-[#F59E3F]/50 bg-[#F59E3F]/10 px-2 py-0.5 font-mono text-[10px] text-[#F7B267] hover:underline"
                  >
                    Child Execution #{summary.childExecId}
                    <ExternalLink className="h-2.5 w-2.5" />
                  </Link>
                )}
              </div>
            </div>
          );
        })()}

        <JsonBlock label="Task Output (sanitized)" raw={task.outputJson} />
        <JsonBlock label="Task Config (sanitized)" raw={task.configJson} />
        <JsonBlock label="Condition Predicate (when)" raw={task.whenJson} />
        <JsonBlock label="Retry Policy" raw={task.retryPolicyJson} />
      </div>
    </div>
  );
}
