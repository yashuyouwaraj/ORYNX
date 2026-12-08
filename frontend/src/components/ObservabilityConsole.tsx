"use client";

import Button from "@mui/material/Button";
import Table from "@mui/material/Table";
import TableBody from "@mui/material/TableBody";
import TableCell from "@mui/material/TableCell";
import TableHead from "@mui/material/TableHead";
import TableRow from "@mui/material/TableRow";
import Link from "next/link";
import { useSearchParams } from "next/navigation";
import { FormEvent, useCallback, useEffect, useRef, useState } from "react";
import { ArrowLeft, ExternalLink, RefreshCw, Search } from "lucide-react";

import AppShell from "@/components/shell/AppShell";
import { getActiveAuthToken, getStoredAuthToken } from "@/lib/auth/session";
import { PageHeader } from "@/components/ui/PageHeader";
import { SectionHeader } from "@/components/ui/SectionHeader";
import { StatStrip, StatTile } from "@/components/ui/StatTile";
import {
  EmptyState,
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import { animateEntranceStagger } from "@/lib/motion";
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

  const containerRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    return animateEntranceStagger(containerRef.current);
  }, []);

  const getToken = () => getActiveAuthToken(getStoredAuthToken()) ?? undefined;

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
    const token = getToken();
    if (!token) {
      const idleTimer = window.setTimeout(() => {
        setOverviewLoading(false);
      }, 0);
      return () => window.clearTimeout(idleTimer);
    }
    let cancelled = false;
    getObservabilityOverview(token)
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
    const token = getToken();
    const trimmed = initialTraceParam.trim();
    if (!token || !trimmed || !TRACE_ID_REGEX.test(trimmed) || /^0+$/.test(trimmed)) {
      return;
    }
    let cancelled = false;
    getTraceCorrelation(trimmed, token)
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
    <AppShell>
      <div ref={containerRef} className="flex flex-col gap-6">
        <div data-animate="stagger">
          <PageHeader
            title="Trace Correlation & Service Telemetry"
            subtitle="Follow W3C trace context across OrynX services, workflow executions, and lifecycle audit events."
            breadcrumbs={[
              { label: "Workspace", href: "/workspace" },
              { label: "Observability" },
            ]}
            actions={
              <div className="flex items-center gap-2">
                <Button
                  variant="outlined"
                  onClick={() => void loadOverview()}
                  startIcon={<RefreshCw className="h-3.5 w-3.5" />}
                >
                  Refresh
                </Button>
                <Button
                  component={Link}
                  href="/workspace"
                  variant="outlined"
                  startIcon={<ArrowLeft className="h-3.5 w-3.5" />}
                >
                  Workspace
                </Button>
              </div>
            }
          />
        </div>

        {/* Platform & Telemetry Overview */}
        <section
          data-animate="stagger"
          aria-labelledby="platform-overview-heading"
          className="space-y-3"
        >
          <SectionHeader
            title="Platform & Telemetry Overview"
            subtitle="Active OrynX service telemetry and distributed tracing configuration (Organization & RBAC controls live under Admin)"
          />

          {overviewError && (
            <ErrorState
              title="Observability overview unavailable"
              message={overviewError}
              onRetry={() => void loadOverview()}
              compact
            />
          )}

          {overviewLoading && !overview ? (
            <LoadingSkeleton rows={3} height={42} />
          ) : overview ? (
            <div className="space-y-4">
              <StatStrip>
                <StatTile
                  label="Total Workflows"
                  value={overview.totalWorkflows}
                  meta={`${overview.runningWorkflows} running`}
                />
                <StatTile
                  label="Failed Workflows"
                  value={overview.failedWorkflows}
                  tone={overview.failedWorkflows > 0 ? "error" : "default"}
                />
                <StatTile
                  label="Traced Events"
                  value={overview.tracedEvents}
                  tone="info"
                  meta={`of ${overview.totalEvents}`}
                />
                <StatTile
                  label="Failure Events"
                  value={overview.failureEvents}
                  tone={overview.failureEvents > 0 ? "error" : "default"}
                />
                <StatTile
                  label="Tracing Mode"
                  value={overview.tracingAgentEnabled ? "Agent" : "Header/MDC"}
                  tone="success"
                />
                <StatTile
                  label="OTLP Pipeline"
                  value={overview.otlpProtocol.toUpperCase()}
                  meta={overview.environment}
                />
              </StatStrip>

              <div className="overflow-x-auto rounded-lg border border-[#243656] bg-[#0C1628]">
                <Table size="small" aria-label="Service telemetry coverage">
                  <TableHead>
                    <TableRow>
                      <TableCell>Service</TableCell>
                      <TableCell>Responsibility</TableCell>
                      <TableCell>Source</TableCell>
                      <TableCell align="right">Telemetry</TableCell>
                    </TableRow>
                  </TableHead>
                  <TableBody>
                    {overview.services
                      .filter(
                        (svc) =>
                          svc.name !== "task-engine-service" &&
                          svc.name !== "observability-service",
                      )
                      .map((svc) => (
                      <TableRow key={svc.name}>
                        <TableCell>
                          <span className="font-mono text-xs text-cyan-300">
                            {svc.name}
                          </span>
                        </TableCell>
                        <TableCell>
                          <span className="text-xs text-zinc-300">
                            {svc.role}
                          </span>
                        </TableCell>
                        <TableCell>
                          <span className="text-[11px] font-medium text-zinc-400">
                            {svc.liveHealthChecked ||
                            svc.statusSource === "LIVE_HEALTH_PROBE"
                              ? "Live Probe"
                              : "Static Inventory"}
                          </span>
                        </TableCell>
                        <TableCell align="right">
                          <StatusBadge status={svc.telemetryStatus} />
                        </TableCell>
                      </TableRow>
                    ))}
                  </TableBody>
                </Table>
              </div>
            </div>
          ) : (
            !overviewError && (
              <EmptyState
                compact
                title="No telemetry overview loaded"
                description="Sign in with a valid Bearer session to inspect user-scoped workflow telemetry."
              />
            )
          )}
        </section>

        {/* Trace Lookup & Workflow Correlation */}
        <section
          data-animate="stagger"
          aria-labelledby="trace-lookup-heading"
          className="space-y-3"
        >
          <SectionHeader
            title="Trace Lookup & Workflow Correlation"
            subtitle="Inspect durable lifecycle events correlated to a 32-character hexadecimal W3C trace ID"
          />

          <form
            onSubmit={handleSearch}
            className="flex flex-col gap-2.5 sm:flex-row"
          >
            <div className="relative flex-1">
              <Search
                aria-hidden="true"
                className="pointer-events-none absolute left-3 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-zinc-500"
              />
              <input
                type="text"
                aria-label="W3C Trace ID"
                placeholder="Enter 32-character hex W3C traceId (e.g. 4bf92f3577b34da6a3ce929d0e0e4736)"
                value={traceInput}
                onChange={(e) => setTraceInput(e.target.value)}
                className="h-9 w-full rounded-md border border-[#243656] bg-[#0C1628] pl-9 pr-3 font-mono text-xs text-[#F1F5FA] placeholder:text-zinc-500 focus:border-[#F59E3F] focus:outline-none"
              />
            </div>
            <Button
              type="submit"
              variant="contained"
              disabled={traceLoading}
              sx={{ height: 36, px: 2.5 }}
            >
              {traceLoading ? "Searching..." : "Lookup Trace"}
            </Button>
          </form>

          {traceError && (
            <ErrorState
              title="Trace lookup error"
              message={traceError}
              compact
            />
          )}

          {traceResult ? (
            <div className="space-y-4 rounded-lg border border-[#243656] bg-[#0C1628] p-4">
              <div className="flex flex-wrap items-center justify-between gap-3 border-b border-[#1B2B48] pb-3">
                <div>
                  <p className="text-[11px] uppercase tracking-wider text-zinc-500">
                    Trace ID
                  </p>
                  <p className="mt-0.5 font-mono text-xs text-cyan-300">
                    {traceResult.traceId}
                  </p>
                </div>

                {grafanaTraceUrl && (
                  <Button
                    component="a"
                    href={grafanaTraceUrl}
                    target="_blank"
                    rel="noopener noreferrer"
                    variant="outlined"
                    endIcon={<ExternalLink className="h-3.5 w-3.5" />}
                  >
                    Open in Grafana Tempo
                  </Button>
                )}
              </div>

              <div className="grid grid-cols-2 gap-4 text-xs sm:grid-cols-4">
                <div>
                  <p className="text-[11px] text-zinc-500">Correlated Events</p>
                  <p className="mt-0.5 font-mono text-sm font-semibold tabular-nums text-[#F1F5FA]">
                    {traceResult.eventCount}
                  </p>
                </div>
                <div>
                  <p className="text-[11px] text-zinc-500">Errors</p>
                  <p
                    className={`mt-0.5 font-mono text-sm font-semibold tabular-nums ${
                      traceResult.errorCount > 0
                        ? "text-rose-400"
                        : "text-emerald-400"
                    }`}
                  >
                    {traceResult.errorCount}
                  </p>
                </div>
                <div>
                  <p className="text-[11px] text-zinc-500">
                    Observed Span Window
                  </p>
                  <p className="mt-0.5 font-mono text-sm font-semibold tabular-nums text-[#F1F5FA]">
                    {traceResult.durationMs !== null
                      ? `${traceResult.durationMs} ms`
                      : "-"}
                  </p>
                </div>
                <div>
                  <p className="text-[11px] text-zinc-500">Services</p>
                  <p className="mt-0.5 truncate font-mono text-xs font-medium text-zinc-200">
                    {traceResult.servicesInvolved.length > 0
                      ? traceResult.servicesInvolved.join(", ")
                      : "-"}
                  </p>
                </div>
              </div>

              <div className="flex flex-wrap items-center gap-2 border-t border-[#1B2B48] pt-3 font-mono text-[11px] text-zinc-400">
                <span>
                  Workflows:{" "}
                  {traceResult.workflowIds.length > 0
                    ? traceResult.workflowIds.map((id) => `#${id}`).join(", ")
                    : "None"}
                </span>
                <span className="text-zinc-600">·</span>
                <span>
                  Executions:{" "}
                  {traceResult.executionIds.length > 0
                    ? traceResult.executionIds.map((id) => `#${id}`).join(", ")
                    : "None"}
                </span>
                <span className="text-zinc-600">·</span>
                <span>
                  Tasks:{" "}
                  {traceResult.taskIds.length > 0
                    ? traceResult.taskIds.map((id) => `#${id}`).join(", ")
                    : "None"}
                </span>
              </div>

              <p className="text-[11px] text-zinc-500">
                Showing durable workflow lifecycle audit events correlated with
                this trace ID.
                {traceResult.truncated ? " (Showing first 500 events.)" : ""}
              </p>

              {traceResult.correlatedEvents.length === 0 ? (
                <EmptyState
                  compact
                  title="No matching events"
                  description="No workflow lifecycle events owned by your account match this trace ID."
                />
              ) : (
                <div className="space-y-2">
                  {traceResult.correlatedEvents.map((event, idx) => {
                    const badge = resolveOutcomeBadge(event);
                    const transition = formatStateTransition(event);
                    const start = traceResult.startTimestamp ?? event.timestamp;
                    const offsetMs = Math.max(0, event.timestamp - start);

                    return (
                      <div
                        key={String(event.eventId ?? event.id ?? idx)}
                        className="rounded-md border border-[#243656] bg-[#070E1B] p-3"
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
                          <StatusBadge
                            status={event.outcome ?? badge.label}
                            label={badge.label}
                          />
                        </div>

                        <div className="mt-2 flex flex-wrap items-center gap-3 font-mono text-[11px] text-zinc-500">
                          <span>+{offsetMs}ms</span>
                          {event.sourceService && (
                            <span className="text-zinc-400">
                              {event.sourceService}
                            </span>
                          )}
                          {event.spanId && <span>span:{event.spanId}</span>}
                          {event.workflowId && <span>wf:#{event.workflowId}</span>}
                          <span>{formatTimelineTimestamp(event.timestamp)}</span>
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          ) : (
            !traceError && (
              <EmptyState
                compact
                title="Ready for trace correlation"
                description="Paste a 32-character W3C traceId above or click a trace link from any Workflow Timeline event."
              />
            )
          )}
        </section>
      </div>
    </AppShell>
  );
}
