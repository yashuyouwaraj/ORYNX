"use client";

import Button from "@mui/material/Button";
import Link from "next/link";
import { useCallback, useEffect, useState } from "react";

import { SectionHeader } from "@/components/ui/SectionHeader";
import {
  EmptyState,
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import { getTimelineEvents } from "@/services/api";
import type { WorkflowTaskNode } from "@/types/graph";
import type {
  TimelineCategory,
  TimelineEvent,
  TimelineOutcome,
  TimelineQueryFilters,
} from "@/types/timeline";
import {
  extractAgentHandoffSummary,
  formatEventTitle,
  formatStateTransition,
  formatTimelineTimestamp,
  parseSafeMetadata,
  resolveOutcomeBadge,
} from "@/utils/timelineHelpers";

interface WorkflowTimelineProps {
  workflowId: number | null;
  tasks?: WorkflowTaskNode[];
  initialEvents?: TimelineEvent[];
  token?: string;
}

interface LoadedTimelineState {
  workflowId: number;
  filterKey: string;
  events: TimelineEvent[];
  hasMore: boolean;
  nextCursorTs: number | null;
  nextCursorId: number | null;
}

const CATEGORIES: Array<{ value: "" | TimelineCategory; label: string }> = [
  { value: "", label: "All categories" },
  { value: "WORKFLOW", label: "Workflow" },
  { value: "TASK", label: "Task" },
  { value: "EXECUTION", label: "Execution" },
  { value: "CONTROL", label: "Control" },
  { value: "ADMIN", label: "Admin" },
];

const OUTCOMES: Array<{ value: "" | TimelineOutcome; label: string }> = [
  { value: "", label: "All outcomes" },
  { value: "SUCCESS", label: "Success" },
  { value: "FAILURE", label: "Failure" },
  { value: "RETRY", label: "Retry" },
  { value: "CANCELLED", label: "Cancelled" },
  { value: "WARNING", label: "Warning" },
  { value: "INFO", label: "Info" },
];

const PAGE_SIZE = 20;

export default function WorkflowTimeline({
  workflowId,
  tasks = [],
  initialEvents = [],
  token,
}: WorkflowTimelineProps) {
  const [loadedState, setLoadedState] = useState<LoadedTimelineState | null>(
    null,
  );
  const [category, setCategory] = useState<"" | TimelineCategory>("");
  const [outcome, setOutcome] = useState<"" | TimelineOutcome>("");
  const [taskId, setTaskId] = useState<string>("");
  const [loadingKey, setLoadingKey] = useState<string | null>(null);
  const [loadingMore, setLoadingMore] = useState<boolean>(false);
  const [error, setError] = useState<string | null>(null);
  const [retryNonce, setRetryNonce] = useState<number>(0);
  const [expandedKeys, setExpandedKeys] = useState<Record<string, boolean>>({});

  const currentFilterKey = `${workflowId ?? "none"}|${category}|${outcome}|${taskId}`;

  const buildFilters = useCallback(
    (cursorTs?: number | null, cursorId?: number | null): TimelineQueryFilters => {
      const filters: TimelineQueryFilters = { size: PAGE_SIZE };
      if (category) filters.category = category;
      if (outcome) filters.outcome = outcome;
      if (taskId) {
        const parsedTaskId = Number(taskId);
        if (Number.isFinite(parsedTaskId)) {
          filters.taskId = parsedTaskId;
        }
      }
      if (cursorTs !== undefined && cursorTs !== null) {
        filters.cursorTs = cursorTs;
      }
      if (cursorId !== undefined && cursorId !== null) {
        filters.cursorId = cursorId;
      }
      return filters;
    },
    [category, outcome, taskId],
  );

  useEffect(() => {
    if (workflowId === null) {
      return;
    }

    let cancelled = false;
    const requestKey = `${workflowId}|${category}|${outcome}|${taskId}`;

    getTimelineEvents(workflowId, buildFilters(), token)
      .then((page) => {
        if (cancelled) return;
        setError(null);
        setLoadedState({
          workflowId,
          filterKey: requestKey,
          events: page.content,
          hasMore: page.hasMore,
          nextCursorTs: page.nextCursorTs,
          nextCursorId: page.nextCursorId,
        });
      })
      .catch((err) => {
        if (cancelled) return;
        const msg =
          err instanceof Error ? err.message : "Failed to load timeline events";
        setError(msg);
      })
      .finally(() => {
        if (!cancelled) {
          setLoadingKey(null);
        }
      });

    return () => {
      cancelled = true;
    };
  }, [workflowId, category, outcome, taskId, token, buildFilters, retryNonce]);

  const activeLoaded =
    workflowId !== null &&
    loadedState !== null &&
    loadedState.workflowId === workflowId &&
    loadedState.filterKey === currentFilterKey
      ? loadedState
      : null;

  const hasActiveFilters = Boolean(category || outcome || taskId);
  const events =
    workflowId === null
      ? []
      : activeLoaded
        ? activeLoaded.events
        : hasActiveFilters
          ? []
          : initialEvents;
  const hasMore = activeLoaded?.hasMore ?? false;
  const loading = workflowId !== null && activeLoaded === null && loadingKey === currentFilterKey;

  const handleLoadMore = async () => {
    if (workflowId === null || !activeLoaded || !activeLoaded.hasMore || loadingMore) {
      return;
    }
    setLoadingMore(true);
    setError(null);
    try {
      const page = await getTimelineEvents(
        workflowId,
        buildFilters(activeLoaded.nextCursorTs, activeLoaded.nextCursorId),
        token,
      );
      setLoadedState((prev) =>
        prev && prev.filterKey === currentFilterKey
          ? {
              ...prev,
              events: [...prev.events, ...page.content],
              hasMore: page.hasMore,
              nextCursorTs: page.nextCursorTs,
              nextCursorId: page.nextCursorId,
            }
          : prev,
      );
    } catch (err) {
      const msg =
        err instanceof Error ? err.message : "Failed to load more events";
      setError(msg);
    } finally {
      setLoadingMore(false);
    }
  };

  const toggleExpanded = (key: string) => {
    setExpandedKeys((prev) => ({ ...prev, [key]: !prev[key] }));
  };

  return (
    <div className="space-y-3">
      <SectionHeader
        title="Execution Timeline"
        count={events.length}
        subtitle={
          workflowId !== null ? `Workflow #${workflowId}` : "No workflow selected"
        }
      />

      <div className="grid grid-cols-1 gap-1.5 sm:grid-cols-3">
        <select
          aria-label="Filter by category"
          value={category}
          onChange={(e) => {
            const nextCat = e.target.value as "" | TimelineCategory;
            setCategory(nextCat);
            if (workflowId !== null) {
              setLoadingKey(`${workflowId}|${nextCat}|${outcome}|${taskId}`);
            }
          }}
          className="h-8 rounded-md border border-[#243656] bg-[#070E1B] px-2 text-xs text-zinc-200 focus:border-[#F59E3F] focus:outline-none"
        >
          {CATEGORIES.map((item) => (
            <option key={item.label} value={item.value}>
              {item.label}
            </option>
          ))}
        </select>

        <select
          aria-label="Filter by outcome"
          value={outcome}
          onChange={(e) => {
            const nextOutcome = e.target.value as "" | TimelineOutcome;
            setOutcome(nextOutcome);
            if (workflowId !== null) {
              setLoadingKey(`${workflowId}|${category}|${nextOutcome}|${taskId}`);
            }
          }}
          className="h-8 rounded-md border border-[#243656] bg-[#070E1B] px-2 text-xs text-zinc-200 focus:border-[#F59E3F] focus:outline-none"
        >
          {OUTCOMES.map((item) => (
            <option key={item.label} value={item.value}>
              {item.label}
            </option>
          ))}
        </select>

        <select
          aria-label="Filter by task"
          value={taskId}
          onChange={(e) => {
            const nextTask = e.target.value;
            setTaskId(nextTask);
            if (workflowId !== null) {
              setLoadingKey(`${workflowId}|${category}|${outcome}|${nextTask}`);
            }
          }}
          className="h-8 rounded-md border border-[#243656] bg-[#070E1B] px-2 text-xs text-zinc-200 focus:border-[#F59E3F] focus:outline-none"
        >
          <option value="">All tasks</option>
          {tasks.map((task) => (
            <option key={task.id} value={String(task.id)}>
              {task.name} (#{task.id})
            </option>
          ))}
        </select>
      </div>

      {error && workflowId !== null && (
        <ErrorState
          compact
          title="Timeline fetch failed"
          message={error}
          onRetry={() => {
            setError(null);
            setLoadingKey(currentFilterKey);
            setRetryNonce((n) => n + 1);
          }}
        />
      )}

      {workflowId === null ? (
        <EmptyState
          compact
          title="No workflow selected"
          description="Select a workflow to inspect its durable execution timeline."
        />
      ) : loading && events.length === 0 ? (
        <LoadingSkeleton rows={3} height={52} />
      ) : events.length === 0 ? (
        <EmptyState
          compact
          title="No matching events"
          description="No timeline events match the active category, outcome, or task filters."
        />
      ) : (
        <div className="max-h-[440px] space-y-2 overflow-y-auto pr-0.5">
          {events.map((event, index) => {
            const key = String(event.eventId ?? event.id ?? index);
            const badge = resolveOutcomeBadge(event);
            const transition = formatStateTransition(event);
            const metadata = parseSafeMetadata(event.metadataJson);
            const handoff = extractAgentHandoffSummary(event, metadata);
            const expanded = Boolean(expandedKeys[key]);

            return (
              <div
                key={key}
                className="rounded-md border border-[#243656] bg-[#070E1B] p-3"
              >
                <div className="flex items-start justify-between gap-2">
                  <div className="min-w-0">
                    <p className="truncate text-xs font-medium text-[#F1F5FA]">
                      {formatEventTitle(event)}
                    </p>
                    {handoff ? (
                      <div className="mt-1 flex flex-wrap items-center gap-1.5 font-mono text-[11px]">
                        <span className="rounded border border-[#F59E3F]/45 bg-[#F59E3F]/15 px-1.5 py-0.5 text-[#F7B267]">
                          {handoff.fromAgentKey}
                        </span>
                        <span className="text-zinc-500">→</span>
                        <span className="rounded border border-sky-500/40 bg-sky-500/12 px-1.5 py-0.5 text-sky-300">
                          {handoff.toAgentKey}
                        </span>
                        {handoff.sourceTaskKey && handoff.targetTaskKey && (
                          <span className="text-zinc-400">
                            ({handoff.sourceTaskKey} → {handoff.targetTaskKey})
                          </span>
                        )}
                      </div>
                    ) : (
                      transition && (
                        <p className="mt-0.5 text-[11px] text-zinc-300">
                          {transition}
                        </p>
                      )
                    )}
                    {event.message && (
                      <p className="mt-1 text-[11px] text-zinc-400">
                        {event.message}
                      </p>
                    )}
                  </div>
                  <StatusBadge
                    status={event.outcome ?? badge.label}
                    label={badge.label}
                  />
                </div>

                <div className="mt-2 flex flex-wrap items-center justify-between gap-2 font-mono text-[11px] tabular-nums text-zinc-500">
                  <span>{formatTimelineTimestamp(event.timestamp)}</span>
                  <button
                    type="button"
                    aria-expanded={expanded}
                    onClick={() => toggleExpanded(key)}
                    className="font-sans text-[11px] font-medium text-[#F7B267] transition-colors hover:text-[#66CBB8]"
                  >
                    {expanded ? "Hide details" : "Details"}
                  </button>
                </div>

                {expanded && (
                  <div className="mt-2.5 space-y-1 border-t border-[#1B2B48] pt-2 text-[11px] text-zinc-400">
                    {event.eventCategory && (
                      <p>Category: {event.eventCategory}</p>
                    )}
                    {event.sourceService && (
                      <p className="font-mono">Source: {event.sourceService}</p>
                    )}
                    {(event.actorType || event.actorId) && (
                      <p>
                        Actor: {event.actorType ?? "UNKNOWN"}
                        {event.actorId ? ` (${event.actorId})` : ""}
                      </p>
                    )}
                    {event.executionId !== undefined &&
                      event.executionId !== null && (
                        <p className="font-mono">
                          Execution ID: {event.executionId}
                        </p>
                      )}
                    {event.attemptNumber !== undefined &&
                      event.attemptNumber !== null && (
                        <p className="font-mono">
                          Attempt: #{event.attemptNumber}
                        </p>
                      )}
                    {event.correlationId && (
                      <p className="truncate font-mono">
                        Correlation: {event.correlationId}
                      </p>
                    )}
                    {event.traceId && (
                      <p className="flex items-center justify-between gap-2 truncate font-mono">
                        <span className="truncate">
                          Trace: {event.traceId}
                          {event.spanId ? ` · Span: ${event.spanId}` : ""}
                        </span>
                        <Link
                          href={`/observability?traceId=${encodeURIComponent(event.traceId)}`}
                          className="shrink-0 font-sans font-medium text-cyan-400 hover:text-cyan-300"
                        >
                          Inspect trace
                        </Link>
                      </p>
                    )}
                    {event.errorCode && (
                      <p className="font-mono text-rose-300">
                        Error: {event.errorCode}
                      </p>
                    )}
                    {metadata && (
                      <pre className="mt-1 overflow-x-auto rounded border border-[#1B2B48] bg-[#0C1628] p-2 font-mono text-[10px] text-zinc-300">
                        {JSON.stringify(metadata, null, 2)}
                      </pre>
                    )}
                  </div>
                )}
              </div>
            );
          })}

          {hasMore && (
            <Button
              variant="outlined"
              fullWidth
              onClick={handleLoadMore}
              disabled={loadingMore}
            >
              {loadingMore ? "Loading..." : "Load more events"}
            </Button>
          )}
        </div>
      )}
    </div>
  );
}
