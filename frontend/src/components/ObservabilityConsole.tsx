"use client";

import Link from "next/link";
import { useSearchParams } from "next/navigation";
import { FormEvent, useCallback, useEffect, useState } from "react";

import { getObservabilityOverview, getTraceCorrelation } from "@/services/api";
import { buildGrafanaTraceUrl } from "@/services/observability";
import type {
  ObservabilityOverview,
  TraceCorrelationResponse,
} from "@/types/observability";
import {
  formatEventTitle,
  formatStateTransition,
  formatTimelineTimestamp,
  resolveOutcomeBadge,
} from "@/utils/timelineHelpers";

const TRACE_ID_REGEX = /^[0-9a-fA-F]{32}$/;

export default function ObservabilityConsole() {
  const searchParams = useSearchParams();
  const initialTraceParam = searchParams.get("traceId") ?? "";

  const [overview, setOverview] = useState<ObservabilityOverview | null>(null);
  const [overviewLoading, setOverviewLoading] = useState<boolean>(true);
  const [overviewError, setOverviewError] = useState<string | null>(null);

  const [traceInput, setTraceInput] = useState<string>(initialTraceParam);
  const [traceResult, setTraceResult] =
    useState<TraceCorrelationResponse | null>(null);
  const [traceLoading, setTraceLoading] = useState<boolean>(false);
  const [traceError, setTraceError] = useState<string | null>(null);

  const getToken = () =>
    typeof window !== "undefined"
      ? (localStorage.getItem("orynx_token") ??
        localStorage.getItem("token") ??
        undefined)
      : undefined;

  const loadOverview = useCallback(async () => {
    setOverviewLoading(true);
    setOverviewError(null);
    try {
      const data = await getObservabilityOverview(getToken());
      setOverview(data);
    } catch (err) {
      setOverviewError(
        err instanceof Error
          ? err.message
          : "Failed to load observability overview",
      );
    } finally {
      setOverviewLoading(false);
    }
  }, []);

  const lookupTrace = useCallback(async (rawTraceId: string) => {
    const trimmed = rawTraceId.trim();
    if (!TRACE_ID_REGEX.test(trimmed) || /^0+$/.test(trimmed)) {
      setTraceError(
        "Enter a valid non-zero 32-character hexadecimal W3C trace ID.",
      );
      setTraceResult(null);
      return;
    }
    setTraceLoading(true);
    setTraceError(null);
    try {
      const result = await getTraceCorrelation(trimmed, getToken());
      setTraceResult(result);
    } catch (err) {
      setTraceError(
        err instanceof Error
          ? err.message
          : "Failed to lookup trace correlation",
      );
      setTraceResult(null);
    } finally {
      setTraceLoading(false);
    }
  }, []);

  useEffect(() => {
    let cancelled = false;
    getObservabilityOverview(getToken())
      .then((data) => {
        if (cancelled) return;
        setOverview(data);
        setOverviewError(null);
      })
      .catch((err) => {
        if (cancelled) return;
        setOverviewError(
          err instanceof Error
            ? err.message
            : "Failed to load observability overview",
        );
      })
      .finally(() => {
        if (!cancelled) {
          setOverviewLoading(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, []);

  useEffect(() => {
    const trimmed = initialTraceParam.trim();
    if (!trimmed || !TRACE_ID_REGEX.test(trimmed) || /^0+$/.test(trimmed)) {
      return;
    }
    let cancelled = false;
    getTraceCorrelation(trimmed, getToken())
      .then((result) => {
        if (cancelled) return;
        setTraceResult(result);
        setTraceError(null);
      })
      .catch((err) => {
        if (cancelled) return;
        setTraceError(
          err instanceof Error
            ? err.message
            : "Failed to lookup trace correlation",
        );
        setTraceResult(null);
      });
    return () => {
      cancelled = true;
    };
  }, [initialTraceParam]);

  const handleSearch = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    void lookupTrace(traceInput);
  };

  const grafanaTraceUrl = traceResult
    ? buildGrafanaTraceUrl(traceResult.traceId)
    : null;

  return (
    <main className="min-h-screen bg-[#080808] text-zinc-100">
      <div className="mx-auto flex w-full max-w-7xl flex-col gap-8 px-5 py-6 sm:px-8 lg:px-10">
        <header className="flex flex-col gap-4 border-b border-zinc-800 pb-6 sm:flex-row sm:items-end sm:justify-between">
          <div>
            <div className="mb-2 flex items-center gap-3">
              <div className="grid h-8 w-8 place-items-center rounded-lg border border-cyan-300/30 bg-cyan-300/10 text-xs font-bold text-cyan-200">
                OX
              </div>
              <span className="rounded-full border border-zinc-800 bg-zinc-900 px-3 py-0.5 text-[11px] font-medium uppercase tracking-wide text-zinc-400">
                Distributed Observability
              </span>
            </div>
            <h1 className="text-2xl font-semibold text-white sm:text-3xl">
              Trace Correlation &amp; Service Telemetry
            </h1>
            <p className="mt-1 text-sm text-zinc-400">
              Follow W3C trace context across OrynX services, workflow
              executions, and lifecycle audit events.
            </p>
          </div>

          <nav aria-label="Observability navigation">
            <Link
              href="/"
              className="rounded-lg border border-zinc-700 bg-zinc-900 px-4 py-2 text-xs font-medium text-zinc-200 transition hover:bg-zinc-800"
            >
              &larr; Back to Control Plane
            </Link>
          </nav>
        </header>

        <section aria-labelledby="platform-overview-heading" className="space-y-4">
          <div className="flex items-center justify-between">
            <h2
              id="platform-overview-heading"
              className="text-lg font-semibold text-white"
            >
              Platform &amp; Telemetry Overview
            </h2>
            <button
              type="button"
              onClick={() => void loadOverview()}
              className="rounded-lg border border-zinc-800 bg-zinc-900 px-3 py-1.5 text-xs text-zinc-300 hover:bg-zinc-800"
            >
              Refresh
            </button>
          </div>

          {overviewError && (
            <div
              role="alert"
              className="rounded-xl border border-rose-500/40 bg-rose-500/10 p-4 text-xs text-rose-300"
            >
              {overviewError}
            </div>
          )}

          {overviewLoading && !overview ? (
            <div className="rounded-xl border border-zinc-800 bg-zinc-900/60 p-6 text-sm text-zinc-400">
              Loading observability overview...
            </div>
          ) : overview ? (
            <div className="space-y-6">
              <div className="grid grid-cols-2 gap-4 md:grid-cols-4">
                <div className="rounded-xl border border-zinc-800 bg-zinc-900 p-4">
                  <p className="text-xs text-zinc-400">Total Workflows</p>
                  <p className="mt-1 text-2xl font-semibold text-white">
                    {overview.totalWorkflows}
                  </p>
                  <p className="mt-1 text-[11px] text-zinc-500">
                    {overview.runningWorkflows} running ·{" "}
                    {overview.failedWorkflows} failed
                  </p>
                </div>

                <div className="rounded-xl border border-zinc-800 bg-zinc-900 p-4">
                  <p className="text-xs text-zinc-400">Traced Events</p>
                  <p className="mt-1 text-2xl font-semibold text-cyan-400">
                    {overview.tracedEvents}
                  </p>
                  <p className="mt-1 text-[11px] text-zinc-500">
                    of {overview.totalEvents} total audit events
                  </p>
                </div>

                <div className="rounded-xl border border-zinc-800 bg-zinc-900 p-4">
                  <p className="text-xs text-zinc-400">Failure Events</p>
                  <p className="mt-1 text-2xl font-semibold text-rose-400">
                    {overview.failureEvents}
                  </p>
                  <p className="mt-1 text-[11px] text-zinc-500">
                    User-scoped lifecycle failures
                  </p>
                </div>

                <div className="rounded-xl border border-zinc-800 bg-zinc-900 p-4">
                  <p className="text-xs text-zinc-400">OTel Configuration</p>
                  <p className="mt-1 text-sm font-semibold text-emerald-400">
                    {overview.tracingAgentEnabled
                      ? "Agent Enabled"
                      : "Header / MDC Active"}
                  </p>
                  <p className="mt-1 truncate text-[11px] text-zinc-500">
                    {overview.environment} · {overview.otlpProtocol} ·{" "}
                    {overview.samplingStrategy}
                  </p>
                </div>
              </div>

              <div className="overflow-x-auto rounded-xl border border-zinc-800 bg-zinc-900">
                <table className="w-full text-left text-xs">
                  <thead className="border-b border-zinc-800 text-zinc-400">
                    <tr>
                      <th className="px-4 py-3 font-medium">Service</th>
                      <th className="px-4 py-3 font-medium">Responsibility</th>
                      <th className="px-4 py-3 font-medium">Telemetry</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-zinc-800/70">
                    {overview.services.map((svc) => (
                      <tr key={svc.name}>
                        <td className="px-4 py-3 font-mono text-cyan-300">
                          {svc.name}
                        </td>
                        <td className="px-4 py-3 text-zinc-300">{svc.role}</td>
                        <td className="px-4 py-3">
                          <span className="rounded-full border border-emerald-500/40 bg-emerald-500/10 px-2.5 py-0.5 text-[10px] font-semibold text-emerald-300">
                            {svc.telemetryStatus}
                          </span>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          ) : null}
        </section>

        <section aria-labelledby="trace-lookup-heading" className="space-y-4">
          <h2
            id="trace-lookup-heading"
            className="text-lg font-semibold text-white"
          >
            Trace Lookup &amp; Workflow Correlation
          </h2>

          <form
            onSubmit={handleSearch}
            className="flex flex-col gap-3 sm:flex-row"
          >
            <input
              type="text"
              aria-label="W3C Trace ID"
              placeholder="Enter 32-character hex W3C traceId (e.g. 4bf92f3577b34da6a3ce929d0e0e4736)"
              value={traceInput}
              onChange={(e) => setTraceInput(e.target.value)}
              className="flex-1 rounded-lg border border-zinc-800 bg-zinc-900 px-3.5 py-2 font-mono text-xs text-zinc-100 placeholder:text-zinc-500 focus:border-cyan-500 focus:outline-none"
            />
            <button
              type="submit"
              disabled={traceLoading}
              className="rounded-lg border border-cyan-500/40 bg-cyan-500/15 px-5 py-2 text-xs font-medium text-cyan-200 transition hover:bg-cyan-500/25 disabled:opacity-50"
            >
              {traceLoading ? "Searching..." : "Lookup Trace"}
            </button>
          </form>

          {traceError && (
            <div
              role="alert"
              className="rounded-xl border border-rose-500/40 bg-rose-500/10 p-4 text-xs text-rose-300"
            >
              {traceError}
            </div>
          )}

          {traceResult && (
            <div className="space-y-4 rounded-xl border border-zinc-800 bg-zinc-900 p-5">
              <div className="flex flex-wrap items-center justify-between gap-3 border-b border-zinc-800 pb-4">
                <div>
                  <p className="text-xs text-zinc-400">Trace ID</p>
                  <p className="font-mono text-sm text-cyan-300">
                    {traceResult.traceId}
                  </p>
                </div>

                {grafanaTraceUrl && (
                  <a
                    href={grafanaTraceUrl}
                    target="_blank"
                    rel="noopener noreferrer"
                    className="rounded-lg border border-zinc-700 bg-zinc-800 px-3 py-1.5 text-xs text-zinc-200 hover:bg-zinc-700"
                  >
                    Open in Grafana Tempo &rarr;
                  </a>
                )}
              </div>

              <div className="grid grid-cols-2 gap-3 text-xs sm:grid-cols-4">
                <div>
                  <p className="text-zinc-500">Correlated Events</p>
                  <p className="font-semibold text-white">
                    {traceResult.eventCount}
                  </p>
                </div>
                <div>
                  <p className="text-zinc-500">Errors</p>
                  <p
                    className={`font-semibold ${traceResult.errorCount > 0 ? "text-rose-400" : "text-emerald-400"}`}
                  >
                    {traceResult.errorCount}
                  </p>
                </div>
                <div>
                  <p className="text-zinc-500">Observed Span Window</p>
                  <p className="font-semibold text-white">
                    {traceResult.durationMs !== null
                      ? `${traceResult.durationMs} ms`
                      : "-"}
                  </p>
                </div>
                <div>
                  <p className="text-zinc-500">Services</p>
                  <p className="truncate font-semibold text-zinc-200">
                    {traceResult.servicesInvolved.length > 0
                      ? traceResult.servicesInvolved.join(", ")
                      : "-"}
                  </p>
                </div>
              </div>

              <div className="flex flex-wrap gap-2 text-[11px] text-zinc-400">
                <span>
                  Workflows:{" "}
                  {traceResult.workflowIds.length > 0
                    ? traceResult.workflowIds.map((id) => `#${id}`).join(", ")
                    : "None"}
                </span>
                <span>·</span>
                <span>
                  Executions:{" "}
                  {traceResult.executionIds.length > 0
                    ? traceResult.executionIds.map((id) => `#${id}`).join(", ")
                    : "None"}
                </span>
                <span>·</span>
                <span>
                  Tasks:{" "}
                  {traceResult.taskIds.length > 0
                    ? traceResult.taskIds.map((id) => `#${id}`).join(", ")
                    : "None"}
                </span>
              </div>

              <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-zinc-500">
                <span>
                  Showing durable workflow lifecycle audit events correlated
                  with this trace ID.
                  {traceResult.truncated
                    ? " (Showing first 500 events.)"
                    : ""}
                </span>
              </div>

              {traceResult.correlatedEvents.length === 0 ? (
                <div className="rounded-lg border border-zinc-800 bg-zinc-950/60 p-4 text-xs text-zinc-400">
                  No workflow lifecycle events owned by your account match this
                  trace ID.
                </div>
              ) : (
                <div className="space-y-2.5">
                  {traceResult.correlatedEvents.map((event, idx) => {
                    const badge = resolveOutcomeBadge(event);
                    const transition = formatStateTransition(event);
                    const start = traceResult.startTimestamp ?? event.timestamp;
                    const offsetMs = Math.max(0, event.timestamp - start);

                    return (
                      <div
                        key={String(event.eventId ?? event.id ?? idx)}
                        className="rounded-lg border border-zinc-800 bg-zinc-950/70 p-3.5"
                      >
                        <div className="flex items-start justify-between gap-2">
                          <div className="min-w-0">
                            <p className="truncate text-xs font-medium text-cyan-300">
                              {formatEventTitle(event)}
                            </p>
                            {transition && (
                              <p className="mt-0.5 text-[11px] text-zinc-300">
                                {transition}
                              </p>
                            )}
                            {event.message && (
                              <p className="mt-1 text-[11px] text-zinc-400">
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

                        <div className="mt-2 flex flex-wrap items-center gap-3 text-[11px] text-zinc-500">
                          <span>+{offsetMs}ms</span>
                          {event.sourceService && (
                            <span className="font-mono text-zinc-400">
                              {event.sourceService}
                            </span>
                          )}
                          {event.spanId && (
                            <span className="font-mono">
                              span:{event.spanId}
                            </span>
                          )}
                          {event.workflowId && (
                            <span>wf:#{event.workflowId}</span>
                          )}
                          <span>{formatTimelineTimestamp(event.timestamp)}</span>
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          )}
        </section>
      </div>
    </main>
  );
}
