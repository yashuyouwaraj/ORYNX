"use client";

import Button from "@mui/material/Button";
import {
  Activity,
  AlertCircle,
  AlertTriangle,
  ArrowUpRight,
  Clock,
  Info,
  RefreshCw,
  X,
} from "lucide-react";
import Link from "next/link";
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
} from "react";

import AnalyticsStatusChart from "@/components/analytics/AnalyticsStatusChart";
import ExecutionTrendChart from "@/components/analytics/ExecutionTrendChart";
import { PageHeader } from "@/components/ui/PageHeader";
import { SectionHeader } from "@/components/ui/SectionHeader";
import {
  EmptyState,
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  getAnalytics,
  getDashboardSummary,
  getPerformance,
  getPerformanceSummary,
  getWorkflowAnalyticsById,
  getWorkflowHealth,
  getWorkflowsPage,
} from "@/services/api";
import type {
  AnalyticsStatusFilter,
  AnalyticsTimeRange,
  GlobalWorkflowAnalytics,
  WorkflowHealthItem,
  WorkflowPerformanceItem,
  WorkflowPerformanceSummary,
} from "@/types/analytics";
import type {
  DashboardSummary,
  Workflow,
  WorkflowExecutionAnalytics,
} from "@/types/workflow";
import {
  buildExecutionTrendBuckets,
  computeSafeRate,
  deriveOperationalInsights,
  filterWorkflowsForAnalytics,
  formatDurationSafe,
  formatRatePercent,
  mergePerformanceAndHealth,
} from "@/utils/analyticsHelpers";
import {
  extractHttpStatus,
  sanitizeDisplayText,
} from "@/utils/organizationHelpers";

function readAuthToken(): string | undefined {
  if (typeof window === "undefined") return undefined;
  return (
    localStorage.getItem("orynx_token") ??
    localStorage.getItem("token") ??
    undefined
  );
}

const TIME_RANGES: Array<{ value: AnalyticsTimeRange; label: string }> = [
  { value: "24h", label: "Last 24h" },
  { value: "7d", label: "Last 7d" },
  { value: "30d", label: "Last 30d" },
  { value: "90d", label: "Last 90d" },
  { value: "ALL", label: "All fetched" },
];

const STATUS_FILTERS: AnalyticsStatusFilter[] = [
  "ALL",
  "COMPLETED",
  "FAILED",
  "RUNNING",
  "PAUSED",
  "CREATED",
  "CANCELLED",
];

export default function WorkflowAnalyticsView() {
  const [timeRange, setTimeRange] = useState<AnalyticsTimeRange>("30d");
  const [statusFilter, setStatusFilter] =
    useState<AnalyticsStatusFilter>("ALL");
  const [selectedWorkflowId, setSelectedWorkflowId] = useState<number | "ALL">(
    "ALL",
  );

  const [refreshing, setRefreshing] = useState(false);

  const [snapshot, setSnapshot] = useState<{
    token: string;
    lastUpdated: Date | null;
    fatalError: string | null;
    partialErrors: string[];
    analytics: GlobalWorkflowAnalytics | null;
    summary: DashboardSummary | null;
    perfSummary: WorkflowPerformanceSummary | null;
    performance: WorkflowPerformanceItem[];
    healthItems: WorkflowHealthItem[];
    workflows: Workflow[];
    totalWorkflowsInRepo: number | null;
  }>({
    token: "",
    lastUpdated: null,
    fatalError: null,
    partialErrors: [],
    analytics: null,
    summary: null,
    perfSummary: null,
    performance: [],
    healthItems: [],
    workflows: [],
    totalWorkflowsInRepo: null,
  });

  // Per-workflow execution analytics drilldown
  const [wfDrilldown, setWfDrilldown] = useState<{
    key: string;
    data: WorkflowExecutionAnalytics | null;
    error: string | null;
  }>({
    key: "",
    data: null,
    error: null,
  });

  const requestGenRef = useRef(0);
  const wfGenRef = useRef(0);

  const authToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener("focus", onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener("focus", onStoreChange);
      };
    },
    () => readAuthToken() ?? "",
    () => "",
  );

  const loadAll = useCallback(
    async (isManualRefresh = false) => {
      if (!authToken) {
        return;
      }

      if (
        !isManualRefresh &&
        typeof document !== "undefined" &&
        document.hidden
      ) {
        return;
      }

      const gen = ++requestGenRef.current;
      if (isManualRefresh) setRefreshing(true);

      const results = await Promise.allSettled([
        getAnalytics(authToken),
        getDashboardSummary(authToken),
        getPerformanceSummary(authToken),
        getPerformance(authToken),
        getWorkflowHealth(authToken),
        getWorkflowsPage(authToken, 0, 100),
      ]);

      if (gen !== requestGenRef.current) return;

      const labels = [
        "Global analytics",
        "Dashboard summary",
        "Performance summary",
        "Performance list",
        "Workflow health",
        "Workflows list",
      ];
      const errors: string[] = [];
      let authFailed = false;

      results.forEach((res, idx) => {
        if (res.status === "rejected") {
          const st = extractHttpStatus(res.reason);
          if (st === 401) authFailed = true;
          const msg =
            res.reason instanceof Error
              ? sanitizeDisplayText(res.reason.message)
              : "Request failed";
          errors.push(`${labels[idx]}: ${msg}`);
        }
      });

      if (authFailed && errors.length === results.length) {
        setSnapshot({
          token: authToken,
          lastUpdated: null,
          fatalError:
            "Session unauthorized or expired (401). Sign in again to load workflow analytics.",
          partialErrors: [],
          analytics: null,
          summary: null,
          perfSummary: null,
          performance: [],
          healthItems: [],
          workflows: [],
          totalWorkflowsInRepo: null,
        });
        setRefreshing(false);
        return;
      }

      setSnapshot((prev) => {
        const base = prev.token === authToken ? prev : null;
        return {
          token: authToken,
          lastUpdated: new Date(),
          fatalError: null,
          partialErrors: errors,
          analytics:
            results[0].status === "fulfilled"
              ? results[0].value
              : (base?.analytics ?? null),
          summary:
            results[1].status === "fulfilled"
              ? results[1].value
              : (base?.summary ?? null),
          perfSummary:
            results[2].status === "fulfilled"
              ? results[2].value
              : (base?.perfSummary ?? null),
          performance:
            results[3].status === "fulfilled"
              ? Array.isArray(results[3].value)
                ? results[3].value
                : []
              : (base?.performance ?? []),
          healthItems:
            results[4].status === "fulfilled"
              ? Array.isArray(results[4].value)
                ? results[4].value
                : []
              : (base?.healthItems ?? []),
          workflows:
            results[5].status === "fulfilled"
              ? Array.isArray(results[5].value.content)
                ? results[5].value.content
                : []
              : (base?.workflows ?? []),
          totalWorkflowsInRepo:
            results[5].status === "fulfilled" &&
            typeof results[5].value.totalElements === "number"
              ? results[5].value.totalElements
              : (base?.totalWorkflowsInRepo ?? null),
        };
      });
      setRefreshing(false);
    },
    [authToken],
  );

  const isCurrentToken = Boolean(authToken && snapshot.token === authToken);
  const loading = Boolean(authToken && snapshot.token !== authToken);
  const lastUpdated = isCurrentToken ? snapshot.lastUpdated : null;
  const fatalError = isCurrentToken ? snapshot.fatalError : null;
  const partialErrors = isCurrentToken ? snapshot.partialErrors : [];
  const analytics = isCurrentToken ? snapshot.analytics : null;
  const summary = isCurrentToken ? snapshot.summary : null;
  const perfSummary = isCurrentToken ? snapshot.perfSummary : null;
  const performance = useMemo(
    () => (isCurrentToken ? snapshot.performance : []),
    [isCurrentToken, snapshot.performance],
  );
  const healthItems = useMemo(
    () => (isCurrentToken ? snapshot.healthItems : []),
    [isCurrentToken, snapshot.healthItems],
  );
  const workflows = useMemo(
    () => (isCurrentToken ? snapshot.workflows : []),
    [isCurrentToken, snapshot.workflows],
  );
  const totalWorkflowsInRepo = isCurrentToken
    ? snapshot.totalWorkflowsInRepo
    : null;

  useEffect(() => {
    if (!authToken) return;
    const timer = setTimeout(() => {
      void loadAll(false);
    }, 0);
    return () => clearTimeout(timer);
  }, [authToken, loadAll]);

  const activeWfKey =
    authToken && selectedWorkflowId !== "ALL"
      ? `${authToken}:${selectedWorkflowId}`
      : "";

  useEffect(() => {
    if (!authToken || selectedWorkflowId === "ALL") {
      return;
    }

    const key = `${authToken}:${selectedWorkflowId}`;
    const gen = ++wfGenRef.current;

    getWorkflowAnalyticsById(selectedWorkflowId, authToken)
      .then((data) => {
        if (gen !== wfGenRef.current) return;
        setWfDrilldown({ key, data, error: null });
      })
      .catch((err) => {
        if (gen !== wfGenRef.current) return;
        setWfDrilldown({
          key,
          data: null,
          error:
            err instanceof Error
              ? sanitizeDisplayText(err.message)
              : "Failed to load workflow execution analytics.",
        });
      });
  }, [authToken, selectedWorkflowId]);

  const wfAnalyticsLoading = Boolean(
    activeWfKey && wfDrilldown.key !== activeWfKey,
  );
  const wfAnalytics =
    activeWfKey && wfDrilldown.key === activeWfKey ? wfDrilldown.data : null;
  const wfAnalyticsError =
    activeWfKey && wfDrilldown.key === activeWfKey ? wfDrilldown.error : null;

  const filteredWorkflows = useMemo(
    () =>
      filterWorkflowsForAnalytics(
        workflows,
        timeRange,
        statusFilter,
        selectedWorkflowId,
      ),
    [workflows, timeRange, statusFilter, selectedWorkflowId],
  );

  const trendData = useMemo(
    () => buildExecutionTrendBuckets(filteredWorkflows, timeRange),
    [filteredWorkflows, timeRange],
  );

  const mergedPerformance = useMemo(
    () => mergePerformanceAndHealth(performance, healthItems),
    [performance, healthItems],
  );

  const failedWorkflows = useMemo(
    () =>
      filteredWorkflows.filter((w) => w.status.toUpperCase() === "FAILED"),
    [filteredWorkflows],
  );

  const insights = useMemo(
    () =>
      deriveOperationalInsights(
        analytics,
        summary,
        perfSummary,
        healthItems,
        workflows,
      ),
    [analytics, summary, perfSummary, healthItems, workflows],
  );

  const totalCount = summary?.totalWorkflows ?? analytics?.totalWorkflows ?? 0;
  const completedCount =
    summary?.completedWorkflows ?? analytics?.completedWorkflows ?? 0;
  const failedCount = summary?.failedWorkflows ?? 0;
  const runningCount =
    summary?.runningWorkflows ?? analytics?.runningWorkflows ?? 0;
  const cancelledCount = summary?.cancelledWorkflows ?? 0;

  const successRate = computeSafeRate(completedCount, totalCount);
  const failureRate = computeSafeRate(failedCount, totalCount);

  const hasFilters =
    timeRange !== "30d" ||
    statusFilter !== "ALL" ||
    selectedWorkflowId !== "ALL";

  const resetFilters = () => {
    setTimeRange("30d");
    setStatusFilter("ALL");
    setSelectedWorkflowId("ALL");
  };

  return (
    <div className="space-y-4">
      <PageHeader
        breadcrumbs={[{ label: "OrynX", href: "/" }, { label: "Analytics" }]}
        title="Workflow Analytics"
        subtitle="User-scoped execution reliability, duration performance, and bounded trend diagnostics"
        actions={
          <div className="flex items-center gap-2">
            {lastUpdated && (
              <span className="font-mono text-[11px] text-[#737D88]">
                Updated {lastUpdated.toLocaleTimeString()}
              </span>
            )}
            <Button
              variant="outlined"
              size="small"
              disabled={!authToken || refreshing || loading}
              onClick={() => void loadAll(true)}
              startIcon={
                <RefreshCw
                  className={`h-3.5 w-3.5 ${refreshing ? "animate-spin" : ""}`}
                />
              }
            >
              {refreshing ? "Refreshing…" : "Refresh"}
            </Button>
          </div>
        }
      />

      {!authToken ? (
        <EmptyState
          title="Authentication required"
          description="Sign in to view user-scoped workflow analytics, reliability metrics, and execution performance."
        />
      ) : loading ? (
        <LoadingSkeleton rows={6} />
      ) : fatalError ? (
        <ErrorState
          title="Unable to load analytics"
          message={fatalError}
          onRetry={() => void loadAll(true)}
        />
      ) : (
        <>
          {/* Scope Disclosure & Partial Error Banner */}
          <div className="flex items-start gap-2.5 rounded-lg border border-[#30363D] bg-[#161A1F] px-3.5 py-2.5 text-xs text-[#9AA3AD]">
            <Info className="mt-0.5 h-3.5 w-3.5 shrink-0 text-[#4FB8A9]" />
            <p className="leading-relaxed">
              <span className="font-medium text-[#E6E8EB]">Data scope:</span>{" "}
              Overview KPIs reflect all-time user totals from{" "}
              <span className="font-mono text-[#E6E8EB]">
                /api/v1/analytics
              </span>{" "}
              and{" "}
              <span className="font-mono text-[#E6E8EB]">
                /api/v1/workflows/dashboard/summary
              </span>
              . Time-range and status filters apply to the bounded fetched
              workflow window (
              {totalWorkflowsInRepo !== null &&
              totalWorkflowsInRepo > workflows.length
                ? `${workflows.length} of ${totalWorkflowsInRepo} workflows`
                : `${workflows.length} workflow${workflows.length === 1 ? "" : "s"}`}
              ).
            </p>
          </div>

          {partialErrors.length > 0 && (
            <div
              role="alert"
              className="flex items-start gap-2.5 rounded-lg border border-[#D6A35D]/45 bg-[#D6A35D]/10 px-3.5 py-2.5 text-xs text-[#E4B87A]"
            >
              <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0" />
              <div className="space-y-0.5">
                <p className="font-medium">
                  Partial analytics load ({partialErrors.length} endpoint
                  {partialErrors.length === 1 ? "" : "s"} unavailable)
                </p>
                <p className="font-mono text-[11px] text-[#E4B87A]/90">
                  {partialErrors.join(" · ")}
                </p>
              </div>
            </div>
          )}

          {/* Coordinated Filter Bar */}
          <div className="flex flex-wrap items-center gap-2 rounded-lg border border-[#30363D] bg-[#161A1F] p-3">
            <div className="flex flex-wrap items-center gap-1">
              {TIME_RANGES.map((tr) => (
                <button
                  key={tr.value}
                  type="button"
                  onClick={() => setTimeRange(tr.value)}
                  className={`rounded-md border px-2.5 py-1 text-xs transition-colors ${
                    timeRange === tr.value
                      ? "border-[#2F8F83] bg-[#2F8F83]/15 font-medium text-[#4FB8A9]"
                      : "border-[#30363D] bg-[#20252B] text-[#9AA3AD] hover:border-[#414850] hover:text-[#E6E8EB]"
                  }`}
                >
                  {tr.label}
                </button>
              ))}
            </div>

            <select
              aria-label="Filter analytics by workflow"
              value={String(selectedWorkflowId)}
              onChange={(e) => {
                const v = e.target.value;
                setSelectedWorkflowId(v === "ALL" ? "ALL" : Number(v));
              }}
              className="h-8 min-w-[180px] flex-1 rounded-md border border-[#30363D] bg-[#20252B] px-2.5 text-xs text-[#E6E8EB] focus:border-[#2F8F83] focus:outline-none"
            >
              <option value="ALL">All workflows ({workflows.length})</option>
              {workflows.map((wf) => (
                <option key={wf.id} value={wf.id}>
                  #{wf.id} · {sanitizeDisplayText(wf.name)}
                </option>
              ))}
            </select>

            <select
              aria-label="Filter analytics by status"
              value={statusFilter}
              onChange={(e) =>
                setStatusFilter(e.target.value as AnalyticsStatusFilter)
              }
              className="h-8 rounded-md border border-[#30363D] bg-[#20252B] px-2.5 text-xs text-[#E6E8EB] focus:border-[#2F8F83] focus:outline-none"
            >
              {STATUS_FILTERS.map((st) => (
                <option key={st} value={st}>
                  {st === "ALL" ? "All statuses" : st}
                </option>
              ))}
            </select>

            {hasFilters && (
              <Button
                variant="outlined"
                size="small"
                onClick={resetFilters}
                startIcon={<X className="h-3.5 w-3.5" />}
              >
                Reset
              </Button>
            )}
          </div>

          {/* A. Execution Overview */}
          <section className="grid grid-cols-2 gap-3 sm:grid-cols-3 lg:grid-cols-6">
            <div className="rounded-lg border border-[#30363D] bg-[#161A1F] p-3">
              <p className="text-[11px] text-[#737D88]">Total Workflows</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-[#E6E8EB]">
                {totalCount}
              </p>
              <p className="mt-0.5 font-mono text-[10px] text-[#9AA3AD]">
                {analytics?.totalTasks ?? 0} tasks ·{" "}
                {analytics?.eventCount ?? 0} events
              </p>
            </div>

            <div className="rounded-lg border border-[#30363D] bg-[#161A1F] p-3">
              <p className="text-[11px] text-[#737D88]">Completed</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-[#4FB8A9]">
                {completedCount}
              </p>
              <p className="mt-0.5 font-mono text-[10px] text-[#9AA3AD]">
                Success rate: {formatRatePercent(successRate)}
              </p>
            </div>

            <div className="rounded-lg border border-[#30363D] bg-[#161A1F] p-3">
              <p className="text-[11px] text-[#737D88]">Failed</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-[#E88B8B]">
                {failedCount}
              </p>
              <p className="mt-0.5 font-mono text-[10px] text-[#9AA3AD]">
                Failure rate: {formatRatePercent(failureRate)}
              </p>
            </div>

            <div className="rounded-lg border border-[#30363D] bg-[#161A1F] p-3">
              <p className="text-[11px] text-[#737D88]">Running</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-[#E6E8EB]">
                {runningCount}
              </p>
              <p className="mt-0.5 font-mono text-[10px] text-[#9AA3AD]">
                Active state
              </p>
            </div>

            <div className="rounded-lg border border-[#30363D] bg-[#161A1F] p-3">
              <p className="text-[11px] text-[#737D88]">Cancelled</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-[#9AA3AD]">
                {cancelledCount}
              </p>
              <p className="mt-0.5 font-mono text-[10px] text-[#737D88]">
                Paused: {summary?.pausedWorkflows ?? 0}
              </p>
            </div>

            <div className="rounded-lg border border-[#30363D] bg-[#161A1F] p-3">
              <p className="text-[11px] text-[#737D88]">Avg Workflow Time</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-[#E6E8EB]">
                {formatDurationSafe(perfSummary?.averageDuration)}
              </p>
              <p className="mt-0.5 font-mono text-[10px] text-[#9AA3AD]">
                Avg task:{" "}
                {(analytics?.executedTaskCount ?? 0) > 0
                  ? formatDurationSafe(analytics?.averageExecutionTime)
                  : "—"}
              </p>
            </div>
          </section>

          {/* Per-Workflow Execution Drilldown (when specific workflow selected) */}
          {selectedWorkflowId !== "ALL" && (
            <section className="rounded-lg border border-[#2F8F83]/50 bg-[#161A1F] p-4">
              <SectionHeader
                title={`Execution Analytics · Workflow #${selectedWorkflowId}`}
                subtitle="Authoritative execution-level metrics from GET /api/v1/workflows/{id}/analytics"
                actions={
                  <Link
                    href={`/workflows/${selectedWorkflowId}`}
                    className="inline-flex items-center gap-1 text-xs font-medium text-[#4FB8A9] hover:text-[#66CBB8]"
                  >
                    Open Workflow Detail
                    <ArrowUpRight className="h-3.5 w-3.5" />
                  </Link>
                }
              />
              {wfAnalyticsLoading ? (
                <p className="mt-3 text-xs text-[#9AA3AD]">
                  Loading execution analytics…
                </p>
              ) : wfAnalyticsError ? (
                <p className="mt-3 text-xs text-[#E4B87A]">
                  {wfAnalyticsError}
                </p>
              ) : wfAnalytics ? (
                <div className="mt-3 grid grid-cols-2 gap-3 sm:grid-cols-4 lg:grid-cols-7">
                  <div className="rounded border border-[#30363D] bg-[#20252B] p-2.5">
                    <p className="text-[10px] text-[#737D88]">Executions</p>
                    <p className="mt-0.5 font-mono text-sm font-semibold text-[#E6E8EB]">
                      {wfAnalytics.totalExecutions}
                    </p>
                  </div>
                  <div className="rounded border border-[#30363D] bg-[#20252B] p-2.5">
                    <p className="text-[10px] text-[#737D88]">Succeeded</p>
                    <p className="mt-0.5 font-mono text-sm font-semibold text-[#4FB8A9]">
                      {wfAnalytics.successfulExecutions}
                    </p>
                  </div>
                  <div className="rounded border border-[#30363D] bg-[#20252B] p-2.5">
                    <p className="text-[10px] text-[#737D88]">Failed</p>
                    <p className="mt-0.5 font-mono text-sm font-semibold text-[#E88B8B]">
                      {wfAnalytics.failedExecutions}
                    </p>
                  </div>
                  <div className="rounded border border-[#30363D] bg-[#20252B] p-2.5">
                    <p className="text-[10px] text-[#737D88]">Success Rate</p>
                    <p className="mt-0.5 font-mono text-sm font-semibold text-[#E6E8EB]">
                      {wfAnalytics.totalExecutions > 0
                        ? formatRatePercent(wfAnalytics.successRate)
                        : "—"}
                    </p>
                  </div>
                  <div className="rounded border border-[#30363D] bg-[#20252B] p-2.5">
                    <p className="text-[10px] text-[#737D88]">Avg Duration</p>
                    <p className="mt-0.5 font-mono text-sm font-semibold text-[#E6E8EB]">
                      {formatDurationSafe(wfAnalytics.averageDurationMs)}
                    </p>
                  </div>
                  <div className="rounded border border-[#30363D] bg-[#20252B] p-2.5">
                    <p className="text-[10px] text-[#737D88]">Fastest</p>
                    <p className="mt-0.5 font-mono text-sm font-semibold text-[#4FB8A9]">
                      {formatDurationSafe(wfAnalytics.fastestExecutionMs)}
                    </p>
                  </div>
                  <div className="rounded border border-[#30363D] bg-[#20252B] p-2.5">
                    <p className="text-[10px] text-[#737D88]">Slowest</p>
                    <p className="mt-0.5 font-mono text-sm font-semibold text-[#E4B87A]">
                      {formatDurationSafe(wfAnalytics.slowestExecutionMs)}
                    </p>
                  </div>
                </div>
              ) : null}
            </section>
          )}

          {/* B. Status Distribution & Execution Trends */}
          <div className="grid grid-cols-1 gap-4 lg:grid-cols-12">
            <section className="rounded-lg border border-[#30363D] bg-[#161A1F] p-4 lg:col-span-5">
              <SectionHeader
                title="Status Distribution"
                subtitle="Current workflow state breakdown across user scope"
              />
              <div className="mt-3">
                <AnalyticsStatusChart summary={summary} />
              </div>
            </section>

            <section className="rounded-lg border border-[#30363D] bg-[#161A1F] p-4 lg:col-span-7">
              <SectionHeader
                title="Execution Volume Trend"
                count={filteredWorkflows.length}
                subtitle={`Timestamped runs in ${timeRange === "ALL" ? "all fetched workflows" : timeRange} window`}
              />
              <div className="mt-3">
                <ExecutionTrendChart
                  buckets={trendData.buckets}
                  untrackedTimestampCount={trendData.untrackedTimestampCount}
                />
              </div>
            </section>
          </div>

          {/* C & E. Performance & Health Comparison + D. Failure Analysis */}
          <div className="grid grid-cols-1 gap-4 lg:grid-cols-12">
            {/* Performance */}
            <section className="rounded-lg border border-[#30363D] bg-[#161A1F] p-4 lg:col-span-7">
              <SectionHeader
                title="Workflow Performance & Duration Health"
                count={mergedPerformance.length}
                subtitle="Completed workflow durations compared against user average"
              />

              {perfSummary && (perfSummary.completedWorkflowCount ?? 0) > 0 && (
                <div className="mt-3 grid grid-cols-1 gap-2 sm:grid-cols-3">
                  <div className="rounded border border-[#30363D] bg-[#20252B] px-3 py-2 text-xs">
                    <p className="text-[10px] text-[#737D88]">Fastest</p>
                    <p className="truncate font-medium text-[#E6E8EB]">
                      {perfSummary.fastestWorkflow
                        ? sanitizeDisplayText(perfSummary.fastestWorkflow)
                        : "—"}
                    </p>
                    <p className="font-mono text-[11px] text-[#4FB8A9]">
                      {formatDurationSafe(perfSummary.fastestDuration)}
                    </p>
                  </div>
                  <div className="rounded border border-[#30363D] bg-[#20252B] px-3 py-2 text-xs">
                    <p className="text-[10px] text-[#737D88]">Average</p>
                    <p className="font-medium text-[#E6E8EB]">
                      {perfSummary.completedWorkflowCount} completed
                    </p>
                    <p className="font-mono text-[11px] text-[#9AA3AD]">
                      {formatDurationSafe(perfSummary.averageDuration)}
                    </p>
                  </div>
                  <div className="rounded border border-[#30363D] bg-[#20252B] px-3 py-2 text-xs">
                    <p className="text-[10px] text-[#737D88]">Slowest</p>
                    <p className="truncate font-medium text-[#E6E8EB]">
                      {perfSummary.slowestWorkflow
                        ? sanitizeDisplayText(perfSummary.slowestWorkflow)
                        : "—"}
                    </p>
                    <p className="font-mono text-[11px] text-[#E4B87A]">
                      {formatDurationSafe(perfSummary.slowestDuration)}
                    </p>
                  </div>
                </div>
              )}

              <div className="mt-3">
                {mergedPerformance.length === 0 ? (
                  <EmptyState
                    compact
                    title="No completed duration records"
                    description="Completed workflows with valid start and completion timestamps will appear here."
                  />
                ) : (
                  <div className="divide-y divide-[#30363D]/70 rounded-md border border-[#30363D] bg-[#20252B]">
                    {mergedPerformance.slice(0, 10).map((item, idx) => (
                      <div
                        key={`${item.workflowName}-${idx}`}
                        className="flex items-center justify-between gap-3 px-3 py-2 text-xs"
                      >
                        <div className="min-w-0">
                          <p className="truncate font-medium text-[#E6E8EB]">
                            {sanitizeDisplayText(item.workflowName)}
                          </p>
                          {item.reason && (
                            <p className="truncate text-[11px] text-[#737D88]">
                              {sanitizeDisplayText(item.reason)}
                            </p>
                          )}
                        </div>
                        <div className="flex shrink-0 items-center gap-2">
                          <span className="flex items-center gap-1 font-mono text-[11px] tabular-nums text-[#E6E8EB]">
                            <Clock className="h-3 w-3 text-[#737D88]" />
                            {formatDurationSafe(item.durationMs)}
                          </span>
                          {item.health && (
                            <StatusBadge status={item.health} />
                          )}
                        </div>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            </section>

            {/* Failure Analysis */}
            <section className="rounded-lg border border-[#30363D] bg-[#161A1F] p-4 lg:col-span-5">
              <SectionHeader
                title="Failure Analysis"
                count={failedWorkflows.length}
                subtitle="Failed workflows in active filter window"
              />
              <p className="mt-2 text-[11px] text-[#737D88]">
                Backend does not aggregate failure categories globally; open a
                failed workflow to inspect sanitized task errors and traces.
              </p>

              <div className="mt-3">
                {failedWorkflows.length === 0 ? (
                  <EmptyState
                    compact
                    title="No failed workflows in window"
                    description="All workflows matching the current filter are healthy or non-failed."
                  />
                ) : (
                  <div className="space-y-2">
                    {failedWorkflows.slice(0, 8).map((wf) => (
                      <Link
                        key={wf.id}
                        href={`/workflows/${wf.id}`}
                        className="flex items-center justify-between gap-2 rounded-md border border-[#D96C6C]/30 bg-[#D96C6C]/[0.06] px-3 py-2 text-xs transition-colors hover:border-[#D96C6C]/55"
                      >
                        <div className="min-w-0">
                          <p className="truncate font-medium text-[#E6E8EB]">
                            {sanitizeDisplayText(wf.name)}
                          </p>
                          <p className="truncate font-mono text-[10px] text-[#9AA3AD]">
                            #{wf.id} ·{" "}
                            {wf.completedAt
                              ? new Date(wf.completedAt).toLocaleString()
                              : "No completion timestamp"}
                          </p>
                        </div>
                        <span className="inline-flex shrink-0 items-center gap-1 text-[11px] font-medium text-[#4FB8A9]">
                          Inspect
                          <ArrowUpRight className="h-3 w-3" />
                        </span>
                      </Link>
                    ))}
                  </div>
                )}
              </div>
            </section>
          </div>

          {/* F. Deterministic Operational Insights */}
          <section className="rounded-lg border border-[#30363D] bg-[#161A1F] p-4">
            <SectionHeader
              title="Operational Insights"
              count={insights.length}
              subtitle="Deterministic observations derived from live user-scoped metrics"
            />
            <div className="mt-3 grid grid-cols-1 gap-2.5 md:grid-cols-2">
              {insights.map((ins) => (
                <div
                  key={ins.id}
                  className={`flex items-start gap-2.5 rounded-md border p-3 text-xs ${
                    ins.severity === "critical"
                      ? "border-[#D96C6C]/40 bg-[#D96C6C]/[0.07]"
                      : ins.severity === "warning"
                        ? "border-[#D6A35D]/40 bg-[#D6A35D]/[0.07]"
                        : "border-[#30363D] bg-[#20252B]"
                  }`}
                >
                  {ins.severity === "critical" ? (
                    <AlertCircle className="mt-0.5 h-4 w-4 shrink-0 text-[#E88B8B]" />
                  ) : ins.severity === "warning" ? (
                    <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-[#E4B87A]" />
                  ) : (
                    <Activity className="mt-0.5 h-4 w-4 shrink-0 text-[#4FB8A9]" />
                  )}
                  <div className="min-w-0 flex-1 space-y-1">
                    <p className="font-medium text-[#E6E8EB]">
                      {sanitizeDisplayText(ins.title)}
                    </p>
                    <p className="text-[11px] leading-relaxed text-[#9AA3AD]">
                      {sanitizeDisplayText(ins.detail)}
                    </p>
                    {ins.workflowId && (
                      <Link
                        href={`/workflows/${ins.workflowId}`}
                        className="inline-flex items-center gap-1 text-[11px] font-medium text-[#4FB8A9] hover:text-[#66CBB8]"
                      >
                        Inspect Workflow #{ins.workflowId}
                        <ArrowUpRight className="h-3 w-3" />
                      </Link>
                    )}
                  </div>
                </div>
              ))}
            </div>
          </section>
        </>
      )}
    </div>
  );
}
