"use client";

import Button from "@mui/material/Button";
import Link from "next/link";
import {
  Activity,
  ArrowRight,
  ChevronLeft,
  ChevronRight,
  Info,
  RefreshCw,
  Search,
  Server,
  X,
} from "lucide-react";
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
} from "react";

import { PageHeader } from "@/components/ui/PageHeader";
import { SectionHeader } from "@/components/ui/SectionHeader";
import { StatStrip, StatTile } from "@/components/ui/StatTile";
import {
  EmptyState,
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  DEFAULT_PAGE_SIZE,
  getAnalytics,
  getDashboardSummary,
  getObservabilityOverview,
  getPlatformHealth,
  getWorkflowHealth,
  getWorkflowsByStatusPage,
} from "@/services/api";
import type { Analytics } from "@/types/analytics";
import type { ObservabilityOverview } from "@/types/observability";
import type { DashboardSummary, PlatformHealth, Workflow } from "@/types/workflow";
import type { WorkflowHealth } from "@/types/workflow-health";
import { formatDurationMs } from "@/utils/workflowDetailHelpers";
import { formatEpochTimestamp } from "@/utils/workflowManagementHelpers";
import {
  buildPlatformServiceInventory,
  computeWorkloadDistribution,
  countHealthyPlatformServices,
  filterAndSortWorkload,
  formatFreshnessTime,
  sanitizeHealthReason,
  WORKLOAD_STATUS_TABS,
  type WorkloadSortKey,
  type WorkloadStatusTab,
} from "@/utils/workerDashboardHelpers";

const AUTO_REFRESH_MS = 30_000;

function readAuthToken(): string | undefined {
  if (typeof window === "undefined") return undefined;
  return (
    localStorage.getItem("orynx_token") ??
    localStorage.getItem("token") ??
    undefined
  );
}

export default function WorkersDashboardView() {
  const [platformHealth, setPlatformHealth] = useState<PlatformHealth | null>(
    null,
  );
  const [overview, setOverview] = useState<ObservabilityOverview | null>(null);
  const [summary, setSummary] = useState<DashboardSummary | null>(null);
  const [analytics, setAnalytics] = useState<Analytics | null>(null);
  const [healthSignals, setHealthSignals] = useState<WorkflowHealth[]>([]);

  const [workloadTab, setWorkloadTab] = useState<WorkloadStatusTab>("RUNNING");
  const [workload, setWorkload] = useState<Workflow[]>([]);
  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [totalElements, setTotalElements] = useState(0);

  const [searchQuery, setSearchQuery] = useState("");
  const [sortKey, setSortKey] = useState<WorkloadSortKey>("id-desc");

  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [workloadError, setWorkloadError] = useState<string | null>(null);
  const [partialFailures, setPartialFailures] = useState(0);
  const [autoRefresh, setAutoRefresh] = useState(false);
  const [lastUpdatedMs, setLastUpdatedMs] = useState<number | null>(null);

  const isMountedRef = useRef(true);
  const fetchGenRef = useRef(0);
  const inFlightRef = useRef(false);

  useEffect(() => {
    isMountedRef.current = true;
    return () => {
      isMountedRef.current = false;
    };
  }, []);

  const hasAuthToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      return () => window.removeEventListener("storage", onStoreChange);
    },
    () => Boolean(readAuthToken()),
    () => false,
  );

  const loadDashboard = useCallback(
    async (targetStatus: WorkloadStatusTab, targetPage: number, silent = false) => {
      if (inFlightRef.current && silent) return;
      inFlightRef.current = true;
      const gen = ++fetchGenRef.current;
      const token = readAuthToken();

      if (silent) {
        setRefreshing(true);
      } else {
        setLoading(true);
      }
      setError(null);

      try {
        const [
          healthRes,
          overviewRes,
          summaryRes,
          analyticsRes,
          wfHealthRes,
          workloadRes,
        ] = await Promise.allSettled([
          getPlatformHealth(token),
          getObservabilityOverview(token),
          getDashboardSummary(token),
          getAnalytics(token),
          getWorkflowHealth(token),
          getWorkflowsByStatusPage(
            targetStatus,
            token,
            targetPage,
            DEFAULT_PAGE_SIZE,
          ),
        ]);

        if (!isMountedRef.current || fetchGenRef.current !== gen) return;

        if (healthRes.status === "fulfilled") {
          setPlatformHealth(healthRes.value);
        }
        if (overviewRes.status === "fulfilled") {
          setOverview(overviewRes.value);
        }
        if (summaryRes.status === "fulfilled") {
          setSummary(summaryRes.value);
        }
        if (analyticsRes.status === "fulfilled") {
          setAnalytics(analyticsRes.value as Analytics);
        }
        if (wfHealthRes.status === "fulfilled") {
          setHealthSignals(
            Array.isArray(wfHealthRes.value) ? wfHealthRes.value : [],
          );
        }
        if (workloadRes.status === "fulfilled") {
          setWorkloadError(null);
          const pageData = workloadRes.value;
          const nextTotalPages =
            pageData.totalPages ?? (pageData.content.length > 0 ? 1 : 0);
          if (targetPage > 0 && nextTotalPages > 0 && targetPage >= nextTotalPages) {
            setPage(Math.max(0, nextTotalPages - 1));
            return;
          }
          setWorkload(pageData.content);
          setTotalPages(nextTotalPages);
          setTotalElements(pageData.totalElements ?? pageData.content.length);
        } else {
          setWorkload([]);
          setWorkloadError(
            workloadRes.reason instanceof Error
              ? workloadRes.reason.message
              : "Unable to load workload queue.",
          );
        }

        const results = [
          healthRes,
          overviewRes,
          summaryRes,
          analyticsRes,
          wfHealthRes,
          workloadRes,
        ];
        const failedCount = results.filter((r) => r.status === "rejected").length;
        setPartialFailures(failedCount);

        if (failedCount === results.length) {
          setPlatformHealth(null);
          setOverview(null);
          setSummary(null);
          setAnalytics(null);
          setHealthSignals([]);
          const reason = workloadRes.status === "rejected" ? workloadRes.reason : null;
          setError(
            reason instanceof Error
              ? reason.message
              : "Unable to reach orchestrator-service.",
          );
        } else {
          setLastUpdatedMs(Date.now());
        }
      } finally {
        inFlightRef.current = false;
        if (isMountedRef.current && fetchGenRef.current === gen) {
          setLoading(false);
          setRefreshing(false);
        }
      }
    },
    [],
  );

  useEffect(() => {
    const gen = ++fetchGenRef.current;
    const token = readAuthToken();
    inFlightRef.current = true;

    Promise.allSettled([
      getPlatformHealth(token),
      getObservabilityOverview(token),
      getDashboardSummary(token),
      getAnalytics(token),
      getWorkflowHealth(token),
      getWorkflowsByStatusPage(workloadTab, token, page, DEFAULT_PAGE_SIZE),
    ])
      .then(
        ([
          healthRes,
          overviewRes,
          summaryRes,
          analyticsRes,
          wfHealthRes,
          workloadRes,
        ]) => {
          if (!isMountedRef.current || fetchGenRef.current !== gen) return;

          if (healthRes.status === "fulfilled") setPlatformHealth(healthRes.value);
          if (overviewRes.status === "fulfilled") setOverview(overviewRes.value);
          if (summaryRes.status === "fulfilled") setSummary(summaryRes.value);
          if (analyticsRes.status === "fulfilled") {
            setAnalytics(analyticsRes.value as Analytics);
          }
          if (wfHealthRes.status === "fulfilled") {
            setHealthSignals(
              Array.isArray(wfHealthRes.value) ? wfHealthRes.value : [],
            );
          }
          if (workloadRes.status === "fulfilled") {
            setWorkloadError(null);
            const pageData = workloadRes.value;
            const nextTotalPages =
              pageData.totalPages ?? (pageData.content.length > 0 ? 1 : 0);
            if (page > 0 && nextTotalPages > 0 && page >= nextTotalPages) {
              setPage(Math.max(0, nextTotalPages - 1));
              return;
            }
            setWorkload(pageData.content);
            setTotalPages(nextTotalPages);
            setTotalElements(pageData.totalElements ?? pageData.content.length);
          } else {
            setWorkload([]);
            setWorkloadError(
              workloadRes.reason instanceof Error
                ? workloadRes.reason.message
                : "Unable to load workload queue.",
            );
          }

          const results = [
            healthRes,
            overviewRes,
            summaryRes,
            analyticsRes,
            wfHealthRes,
            workloadRes,
          ];
          const failedCount = results.filter(
            (r) => r.status === "rejected",
          ).length;
          setPartialFailures(failedCount);

          if (failedCount === results.length) {
            setPlatformHealth(null);
            setOverview(null);
            setSummary(null);
            setAnalytics(null);
            setHealthSignals([]);
            const reason = workloadRes.status === "rejected" ? workloadRes.reason : null;
            setError(
              reason instanceof Error
                ? reason.message
                : "Unable to reach orchestrator-service.",
            );
          } else {
            setError(null);
            setLastUpdatedMs(Date.now());
          }
        },
      )
      .finally(() => {
        inFlightRef.current = false;
        if (isMountedRef.current && fetchGenRef.current === gen) {
          setLoading(false);
        }
      });
  }, [workloadTab, page, hasAuthToken]);

  useEffect(() => {
    if (!autoRefresh) return;
    const timer = window.setInterval(() => {
      if (typeof document !== "undefined" && document.hidden) return;
      void loadDashboard(workloadTab, page, true);
    }, AUTO_REFRESH_MS);
    return () => window.clearInterval(timer);
  }, [autoRefresh, loadDashboard, workloadTab, page]);

  const services = useMemo(
    () => buildPlatformServiceInventory(platformHealth, overview),
    [platformHealth, overview],
  );
  const serviceHealthCounts = useMemo(
    () => countHealthyPlatformServices(platformHealth),
    [platformHealth],
  );
  const distribution = useMemo(
    () => computeWorkloadDistribution(summary),
    [summary],
  );
  const visibleWorkload = useMemo(
    () => filterAndSortWorkload(workload, searchQuery, sortKey),
    [workload, searchQuery, sortKey],
  );

  return (
    <div className="space-y-5">
      <PageHeader
        title="Resources & Workers"
        subtitle="Platform service health, execution workload distribution, and active runtime capacity."
        breadcrumbs={[
          { label: "OrynX", href: "/" },
          { label: "Resources & Workers" },
        ]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-mono text-[11px] text-[#9FB1CA]">
              Updated: {formatFreshnessTime(lastUpdatedMs)}
              {partialFailures > 0 && (
                <span className="ml-1.5 text-[#E4B87A]">
                  ({partialFailures} source{partialFailures === 1 ? "" : "s"} failed)
                </span>
              )}
            </span>
            <Button
              variant={autoRefresh ? "contained" : "outlined"}
              size="small"
              onClick={() => setAutoRefresh((v) => !v)}
            >
              {autoRefresh ? "Auto-refresh: 30s" : "Auto-refresh: Off"}
            </Button>
            <Button
              variant="outlined"
              size="small"
              disabled={loading || refreshing}
              onClick={() => void loadDashboard(workloadTab, page, false)}
              startIcon={<RefreshCw className="h-3.5 w-3.5" />}
            >
              Refresh
            </Button>
            <Link href="/observability">
              <Button
                variant="outlined"
                size="small"
                startIcon={<Activity className="h-3.5 w-3.5" />}
              >
                Observability
              </Button>
            </Link>
          </div>
        }
      />

      {!hasAuthToken && (
        <div
          role="status"
          className="flex items-start gap-2.5 rounded-lg border border-[#D6A35D]/35 bg-[#D6A35D]/10 px-3.5 py-2.5 text-xs text-[#E4B87A]"
        >
          <Info
            className="mt-0.5 h-4 w-4 shrink-0 text-[#D6A35D]"
            aria-hidden="true"
          />
          <span>
            No local JWT token detected (<code className="font-mono">orynx_token</code>). Platform and workload endpoints require authentication when security is enabled.
          </span>
        </div>
      )}

      <div
        role="note"
        className="flex items-start gap-2.5 rounded-lg border border-[#243656] bg-[#0C1628] px-3.5 py-2.5 text-xs text-[#9FB1CA]"
      >
        <Server
          className="mt-0.5 h-4 w-4 shrink-0 text-[#F7B267]"
          aria-hidden="true"
        />
        <p className="leading-5">
          <span className="font-medium text-[#F1F5FA]">
            Backend capability scope:
          </span>{" "}
          OrynX does not expose a per-worker registry, worker heartbeat, or CPU/memory REST API. Worker pool concurrency and JVM/Redis metrics are exported to Prometheus/Grafana via{" "}
          <Link href="/observability" className="text-[#F7B267] hover:underline">
            Observability
          </Link>
          ; this view displays real platform service health, workflow workload distribution, and active executions.
        </p>
      </div>

      {error && (
        <ErrorState
          compact
          title="Unable to load infrastructure telemetry"
          message={error}
          onRetry={() => void loadDashboard(workloadTab, page, false)}
        />
      )}

      {/* Authoritative Overview Metrics */}
      <StatStrip>
        <StatTile
          label="Platform Services"
          value={
            serviceHealthCounts
              ? `${serviceHealthCounts.upCount}/${serviceHealthCounts.totalKnown}`
              : "—"
          }
          meta={serviceHealthCounts ? "UP" : "unavailable"}
          tone={
            serviceHealthCounts &&
            serviceHealthCounts.upCount === serviceHealthCounts.totalKnown
              ? "success"
              : serviceHealthCounts
                ? "warning"
                : "default"
          }
        />
        <StatTile
          label="Running Workflows"
          value={summary ? summary.runningWorkflows : "—"}
          tone="info"
        />
        <StatTile
          label="Paused Workflows"
          value={summary ? summary.pausedWorkflows : "—"}
          tone="warning"
        />
        <StatTile
          label="Failed Workflows"
          value={summary ? summary.failedWorkflows : "—"}
          tone="error"
        />
        <StatTile
          label="Executed Tasks"
          value={analytics ? analytics.executedTaskCount : "—"}
        />
        <StatTile
          label="Workflow Success"
          value={
            analytics &&
            typeof analytics.workflowSuccessRate === "number" &&
            Number.isFinite(analytics.workflowSuccessRate)
              ? `${analytics.workflowSuccessRate.toFixed(1)}%`
              : "—"
          }
          tone={
            analytics &&
            typeof analytics.workflowSuccessRate === "number" &&
            analytics.workflowSuccessRate >= 90
              ? "success"
              : "default"
          }
        />
      </StatStrip>

      {/* Platform Services & Workload Distribution */}
      <div className="grid grid-cols-1 gap-5 lg:grid-cols-2">
        <section className="rounded-lg border border-[#243656] bg-[#0C1628] p-4">
          <SectionHeader
            title="Platform Services & Telemetry"
            count={services.length}
            subtitle="Reported via /api/v1/platform/health and /api/v1/observability/overview"
          />
          {loading && services.length === 0 ? (
            <div className="mt-3">
              <LoadingSkeleton rows={3} height={44} />
            </div>
          ) : services.length === 0 ? (
            <div className="mt-3">
              <EmptyState
                compact
                title="No platform service data available"
                description="Connect to orchestrator-service to inspect reported service health and OTLP telemetry."
              />
            </div>
          ) : (
            <div className="mt-3 divide-y divide-[#1B2B48] rounded-md border border-[#243656] bg-[#070E1B]">
              {services.map((svc) => (
                <div
                  key={svc.id}
                  className="flex flex-wrap items-center justify-between gap-2 px-3.5 py-2.5 text-xs"
                >
                  <div className="min-w-0">
                    <p className="font-mono font-medium text-[#F1F5FA]">
                      {svc.name}
                    </p>
                    <p className="mt-0.5 text-[11px] text-[#9FB1CA]">
                      {svc.role}
                    </p>
                  </div>
                  <div className="flex items-center gap-1.5">
                    <StatusBadge
                      status={svc.healthStatus}
                      tone={
                        svc.healthStatus === "UP"
                          ? "success"
                          : svc.healthStatus === "REPORTED"
                            ? "info"
                            : "neutral"
                      }
                    />
                    <StatusBadge
                      status={svc.telemetryStatus}
                      tone={
                        svc.telemetryStatus === "ACTIVE" ||
                        svc.telemetryStatus === "ENABLED"
                          ? "accent"
                          : "neutral"
                      }
                    />
                  </div>
                </div>
              ))}
            </div>
          )}
        </section>

        <section className="rounded-lg border border-[#243656] bg-[#0C1628] p-4">
          <SectionHeader
            title="Execution Workload Distribution"
            count={summary?.totalWorkflows ?? 0}
            subtitle="Authoritative workflow state distribution across the cluster"
          />
          {!distribution ? (
            <div className="mt-3">
              <EmptyState
                compact
                title="Workload distribution unavailable"
                description="Dashboard summary counts from /api/v1/workflows/dashboard/summary are unavailable."
              />
            </div>
          ) : (
            <div className="mt-4 space-y-4">
              <div className="flex h-3 w-full overflow-hidden rounded-full border border-[#243656] bg-[#070E1B]">
                {distribution.map((seg) =>
                  seg.count > 0 ? (
                    <div
                      key={seg.key}
                      title={`${seg.label}: ${seg.count} (${seg.percent}%)`}
                      style={{ width: `${Math.max(seg.percent, 2)}%` }}
                      className={seg.colorClass}
                    />
                  ) : null,
                )}
              </div>

              <div className="grid grid-cols-2 gap-2 sm:grid-cols-3">
                {distribution.map((seg) => (
                  <div
                    key={seg.key}
                    className="flex items-center justify-between rounded-md border border-[#243656] bg-[#070E1B] px-2.5 py-2 text-xs"
                  >
                    <div className="flex items-center gap-1.5">
                      <span
                        className={`h-2 w-2 rounded-full ${seg.dotClass}`}
                        aria-hidden="true"
                      />
                      <span className="text-[#9FB1CA]">{seg.label}</span>
                    </div>
                    <span className="font-mono font-medium text-[#F1F5FA]">
                      {seg.count}
                    </span>
                  </div>
                ))}
              </div>
            </div>
          )}
        </section>
      </div>

      {/* Active & Attention Execution Workload */}
      <section className="space-y-3 rounded-lg border border-[#243656] bg-[#0C1628] p-4">
        <div className="flex flex-col gap-3 lg:flex-row lg:items-center lg:justify-between">
          <div className="flex flex-wrap items-center gap-2">
            <h2 className="text-sm font-semibold text-[#F1F5FA]">
              Workload Queue
            </h2>
            <div className="inline-flex rounded-md border border-[#243656] bg-[#070E1B] p-0.5 text-xs">
              {WORKLOAD_STATUS_TABS.map((tab) => (
                <button
                  key={tab}
                  type="button"
                  onClick={() => {
                    setPage(0);
                    setWorkloadTab(tab);
                  }}
                  className={`rounded px-2.5 py-1 font-medium transition-colors ${
                    workloadTab === tab
                      ? "bg-[#182948] text-[#F1F5FA]"
                      : "text-[#9FB1CA] hover:text-[#F1F5FA]"
                  }`}
                >
                  {tab}
                </button>
              ))}
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <div className="relative">
              <Search
                className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[#9FB1CA]"
                aria-hidden="true"
              />
              <input
                type="search"
                value={searchQuery}
                onChange={(e) => setSearchQuery(e.target.value)}
                placeholder="Filter workload..."
                aria-label="Filter workload"
                className="h-8 w-52 rounded-md border border-[#243656] bg-[#070E1B] pl-8 pr-7 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
              />
              {searchQuery && (
                <button
                  type="button"
                  onClick={() => setSearchQuery("")}
                  aria-label="Clear workload filter"
                  className="absolute right-1.5 top-1/2 -translate-y-1/2 text-[#9FB1CA] hover:text-[#F1F5FA]"
                >
                  <X className="h-3 w-3" />
                </button>
              )}
            </div>

            <select
              aria-label="Sort workload"
              value={sortKey}
              onChange={(e) => setSortKey(e.target.value as WorkloadSortKey)}
              className="h-8 rounded-md border border-[#243656] bg-[#070E1B] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
            >
              <option value="id-desc">ID (Newest)</option>
              <option value="started-desc">Started (Recent)</option>
              <option value="name-asc">Name (A → Z)</option>
            </select>
          </div>
        </div>

        {loading && workload.length === 0 ? (
          <LoadingSkeleton rows={4} height={44} />
        ) : workloadError ? (
          <ErrorState
            compact
            title="Unable to load workload queue"
            message={workloadError}
            onRetry={() => void loadDashboard(workloadTab, page, false)}
          />
        ) : visibleWorkload.length === 0 ? (
          <EmptyState
            compact
            title={`No ${workloadTab.toLowerCase()} workflows`}
            description={`There are currently no workflows in ${workloadTab} state matching your filter.`}
          />
        ) : (
          <div className="overflow-hidden rounded-md border border-[#243656] bg-[#070E1B]">
            <div className="overflow-x-auto">
              <table className="w-full border-collapse text-left text-xs">
                <thead>
                  <tr className="border-b border-[#243656] bg-[#12203A] text-[11px] font-medium uppercase tracking-wider text-[#9FB1CA]">
                    <th className="px-4 py-2">Workflow</th>
                    <th className="px-3 py-2">Status</th>
                    <th className="px-3 py-2">Started</th>
                    <th className="px-3 py-2">Duration</th>
                    <th className="px-4 py-2 text-right">Inspect</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-[#1B2B48]">
                  {visibleWorkload.map((wf) => (
                    <tr
                      key={wf.id}
                      className="transition-colors hover:bg-[#0C1628]"
                    >
                      <td className="max-w-[340px] px-4 py-2.5">
                        <div className="flex items-center gap-2">
                          <span className="rounded border border-[#243656] bg-[#0C1628] px-1.5 py-0.5 font-mono text-[11px] text-[#9FB1CA]">
                            #{wf.id}
                          </span>
                          <Link
                            href={`/workflows/${wf.id}`}
                            className="truncate font-medium text-[#F1F5FA] hover:text-[#F7B267]"
                          >
                            {wf.name}
                          </Link>
                        </div>
                      </td>
                      <td className="whitespace-nowrap px-3 py-2.5">
                        <StatusBadge status={wf.status} />
                      </td>
                      <td className="whitespace-nowrap px-3 py-2.5 font-mono text-[11px] text-[#9FB1CA]">
                        {formatEpochTimestamp(wf.startedAt)}
                      </td>
                      <td className="whitespace-nowrap px-3 py-2.5 font-mono text-[11px] text-[#F1F5FA]">
                        {formatDurationMs(wf.startedAt, wf.completedAt)}
                      </td>
                      <td className="whitespace-nowrap px-4 py-2.5 text-right">
                        <Link
                          href={`/workflows/${wf.id}`}
                          className="inline-flex items-center gap-1 rounded border border-[#243656] bg-[#0C1628] px-2.5 py-1 text-[11px] font-medium text-[#F1F5FA] hover:border-[#F59E3F] hover:text-[#F7B267]"
                        >
                          Inspect
                          <ArrowRight className="h-3 w-3" aria-hidden="true" />
                        </Link>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <div className="flex items-center justify-between border-t border-[#243656] bg-[#0C1628] px-4 py-2 text-[11px] text-[#9FB1CA]">
              <span>
                Page {page + 1}
                {totalPages > 0 ? ` of ${totalPages}` : ""} ({totalElements}{" "}
                {workloadTab.toLowerCase()} total)
                {totalPages > 1 ? " · search & sort apply to current page" : ""}
              </span>
              <div className="flex items-center gap-1.5">
                <Button
                  variant="outlined"
                  size="small"
                  disabled={page === 0 || loading}
                  onClick={() => setPage((p) => Math.max(0, p - 1))}
                  startIcon={<ChevronLeft className="h-3.5 w-3.5" />}
                >
                  Prev
                </Button>
                <Button
                  variant="outlined"
                  size="small"
                  disabled={totalPages === 0 || page + 1 >= totalPages || loading}
                  onClick={() => setPage((p) => p + 1)}
                  endIcon={<ChevronRight className="h-3.5 w-3.5" />}
                >
                  Next
                </Button>
              </div>
            </div>
          </div>
        )}
      </section>

      {/* Workflow Health Signals */}
      {healthSignals.length > 0 && (
        <section className="space-y-3 rounded-lg border border-[#243656] bg-[#0C1628] p-4">
          <SectionHeader
            title="Workflow Health Signals"
            count={healthSignals.length}
            subtitle="Execution latency & health assessments from /api/v1/performance/health"
          />
          <div className="overflow-x-auto rounded-md border border-[#243656] bg-[#070E1B]">
            <table className="w-full border-collapse text-left text-xs">
              <thead>
                <tr className="border-b border-[#243656] bg-[#12203A] text-[11px] font-medium uppercase tracking-wider text-[#9FB1CA]">
                  <th className="px-4 py-2">Workflow</th>
                  <th className="px-3 py-2">Health</th>
                  <th className="px-3 py-2">Duration</th>
                  <th className="px-4 py-2">Reason</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-[#1B2B48]">
                {healthSignals.slice(0, 15).map((item, idx) => (
                  <tr key={`${item.workflowName}-${idx}`}>
                    <td className="px-4 py-2 font-medium text-[#F1F5FA]">
                      {item.workflowName}
                    </td>
                    <td className="px-3 py-2">
                      <StatusBadge status={item.health} />
                    </td>
                    <td className="px-3 py-2 font-mono text-[11px] text-[#9FB1CA]">
                      {item.durationMs}ms
                    </td>
                    <td className="px-4 py-2 text-[11px] text-[#9FB1CA]">
                      {sanitizeHealthReason(item.reason)}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </section>
      )}
    </div>
  );
}
