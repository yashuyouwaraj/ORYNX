"use client";

import Link from "next/link";
import { useCallback, useEffect, useState } from "react";

import { getTimelineEvents } from "@/services/api";
import type { WorkflowTaskNode } from "@/types/graph";
import type {
  TimelineCategory,
  TimelineEvent,
  TimelineOutcome,
  TimelineQueryFilters,
} from "@/types/timeline";
import {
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
    <div className="mb-8">
      <div className="mb-4 flex flex-wrap items-center justify-between gap-3">
        <h2 className="text-2xl font-semibold">Execution Timeline</h2>
        {workflowId !== null && (
          <span className="text-xs text-zinc-400">
            Workflow #{workflowId} · {events.length} event
            {events.length === 1 ? "" : "s"}
          </span>
        )}
      </div>

      <div className="mb-4 grid grid-cols-1 gap-2 sm:grid-cols-3">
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
          className="rounded-lg border border-zinc-800 bg-zinc-900 px-3 py-1.5 text-xs text-zinc-200 focus:border-cyan-500 focus:outline-none"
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
          className="rounded-lg border border-zinc-800 bg-zinc-900 px-3 py-1.5 text-xs text-zinc-200 focus:border-cyan-500 focus:outline-none"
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
          className="rounded-lg border border-zinc-800 bg-zinc-900 px-3 py-1.5 text-xs text-zinc-200 focus:border-cyan-500 focus:outline-none"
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
        <div
          role="alert"
          className="mb-3 flex items-center justify-between gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-300"
        >
          <span>{error}</span>
          <button
            type="button"
            onClick={() => {
              setError(null);
              setLoadingKey(currentFilterKey);
              setRetryNonce((n) => n + 1);
            }}
            className="shrink-0 rounded border border-rose-400/40 px-2 py-0.5 text-[11px] font-medium text-rose-200 hover:bg-rose-500/20"
          >
            Retry
          </button>
        </div>
      )}

      {workflowId === null ? (
        <div className="rounded-xl border border-zinc-800 bg-zinc-900/60 p-4 text-sm text-zinc-400">
          Select a workflow to inspect its execution timeline.
        </div>
      ) : loading && events.length === 0 ? (
        <div className="rounded-xl border border-zinc-800 bg-zinc-900/60 p-4 text-sm text-zinc-400">
          Loading execution timeline...
        </div>
      ) : events.length === 0 ? (
        <div className="rounded-xl border border-zinc-800 bg-zinc-900/60 p-4 text-sm text-zinc-400">
          No timeline events match the current filters.
        </div>
      ) : (
        <div className="max-h-[460px] space-y-3 overflow-y-auto pr-1">
          {events.map((event, index) => {
            const key = String(event.eventId ?? event.id ?? index);
            const badge = resolveOutcomeBadge(event);
            const transition = formatStateTransition(event);
            const metadata = parseSafeMetadata(event.metadataJson);
            const expanded = Boolean(expandedKeys[key]);

            return (
              <div
                key={key}
                className="rounded-xl border border-zinc-800 bg-zinc-900 p-4"
              >
                <div className="flex items-start justify-between gap-2">
                  <div className="min-w-0">
                    <p className="truncate text-sm font-medium text-cyan-400">
                      {formatEventTitle(event)}
                    </p>
                    {transition && (
                      <p className="mt-0.5 text-xs text-zinc-300">
                        {transition}
                      </p>
                    )}
                    {event.message && (
                      <p className="mt-1 text-xs text-zinc-400">
                        {event.message}
                      </p>
                    )}
                  </div>
                  <span
                    className={`shrink-0 rounded-full border px-2 py-0.5 text-[10px] font-semibold uppercase ${badge.className}`}
                  >
                    {badge.label}
                  </span>
                </div>

                <div className="mt-2 flex flex-wrap items-center justify-between gap-2 text-[11px] text-zinc-500">
                  <span>{formatTimelineTimestamp(event.timestamp)}</span>
                  <button
                    type="button"
                    aria-expanded={expanded}
                    onClick={() => toggleExpanded(key)}
                    className="text-cyan-400 hover:text-cyan-300"
                  >
                    {expanded ? "Hide details" : "Details"}
                  </button>
                </div>

                {expanded && (
                  <div className="mt-3 space-y-1 border-t border-zinc-800 pt-2 text-[11px] text-zinc-400">
                    {event.eventCategory && (
                      <p>Category: {event.eventCategory}</p>
                    )}
                    {event.sourceService && (
                      <p>Source: {event.sourceService}</p>
                    )}
                    {(event.actorType || event.actorId) && (
                      <p>
                        Actor: {event.actorType ?? "UNKNOWN"}
                        {event.actorId ? ` (${event.actorId})` : ""}
                      </p>
                    )}
                    {event.executionId !== undefined &&
                      event.executionId !== null && (
                        <p>Execution ID: {event.executionId}</p>
                      )}
                    {event.attemptNumber !== undefined &&
                      event.attemptNumber !== null && (
                        <p>Attempt: #{event.attemptNumber}</p>
                      )}
                    {event.correlationId && (
                      <p className="truncate">
                        Correlation: {event.correlationId}
                      </p>
                    )}
                    {event.traceId && (
                      <p className="flex items-center justify-between gap-2 truncate">
                        <span className="truncate">
                          Trace: {event.traceId}
                          {event.spanId ? ` · Span: ${event.spanId}` : ""}
                        </span>
                        <Link
                          href={`/observability?traceId=${encodeURIComponent(event.traceId)}`}
                          className="shrink-0 text-cyan-400 hover:text-cyan-300"
                        >
                          Inspect trace
                        </Link>
                      </p>
                    )}
                    {event.errorCode && (
                      <p className="text-rose-300">Error: {event.errorCode}</p>
                    )}
                    {metadata && (
                      <pre className="mt-1 overflow-x-auto rounded bg-zinc-950 p-2 text-[10px] text-zinc-300">
                        {JSON.stringify(metadata, null, 2)}
                      </pre>
                    )}
                  </div>
                )}
              </div>
            );
          })}

          {hasMore && (
            <button
              type="button"
              onClick={handleLoadMore}
              disabled={loadingMore}
              className="w-full rounded-lg border border-zinc-700 bg-zinc-800/80 py-2 text-xs font-medium text-zinc-200 hover:bg-zinc-800 disabled:opacity-50"
            >
              {loadingMore ? "Loading..." : "Load more events"}
            </button>
          )}
        </div>
      )}
    </div>
  );
}
