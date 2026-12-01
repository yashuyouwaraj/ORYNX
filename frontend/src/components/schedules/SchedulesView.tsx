"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import IconButton from "@mui/material/IconButton";
import Link from "next/link";
import { useRouter } from "next/navigation";
import {
  ArrowRight,
  CalendarClock,
  ChevronLeft,
  ChevronRight,
  Clock,
  GitBranch,
  Info,
  Play,
  Plus,
  RefreshCw,
  Search,
  Square,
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
import { StatStrip, StatTile } from "@/components/ui/StatTile";
import {
  EmptyState,
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  createWorkflow,
  getWorkflowsPage,
  getWorkflowTasksPage,
  triggerWorkflowAction,
} from "@/services/api";
import type { Workflow, WorkflowLifecycleAction } from "@/types/workflow";
import { formatDurationMs } from "@/utils/workflowDetailHelpers";
import {
  buildDuplicateWorkflowPayload,
  formatEpochTimestamp,
  getAvailableLifecycleActions,
  WORKFLOW_STATUS_OPTIONS,
} from "@/utils/workflowManagementHelpers";
import {
  buildPresetLocalDateTime,
  computeScheduleOverviewMetrics,
  extractScheduledWorkflows,
  filterAndSortSchedules,
  formatLocalDateTimeForBackend,
  formatScheduledAtDisplay,
  getBrowserTimeZone,
  getScheduleTimingState,
  SCHEDULE_SORT_OPTIONS,
  validateScheduleCreateInput,
  type ScheduleSortKey,
  type ScheduleTimingFilter,
} from "@/utils/schedulingHelpers";

const PAGE_SIZE = 50;

function readAuthToken(): string | undefined {
  if (typeof window === "undefined") return undefined;
  return (
    localStorage.getItem("orynx_token") ??
    localStorage.getItem("token") ??
    undefined
  );
}

export default function SchedulesView() {
  const router = useRouter();
  const [allWorkflows, setAllWorkflows] = useState<Workflow[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [totalElements, setTotalElements] = useState(0);

  const [searchQuery, setSearchQuery] = useState("");
  const [statusFilter, setStatusFilter] = useState("ALL");
  const [timingFilter, setTimingFilter] = useState<ScheduleTimingFilter>("ALL");
  const [sortKey, setSortKey] = useState<ScheduleSortKey>("scheduled-asc");

  const [actionBusyId, setActionBusyId] = useState<number | null>(null);
  const [feedbackError, setFeedbackError] = useState<string | null>(null);
  const [feedbackSuccess, setFeedbackSuccess] = useState<string | null>(null);

  const [confirmAction, setConfirmAction] = useState<{
    workflow: Workflow;
    action: WorkflowLifecycleAction;
  } | null>(null);

  // Create schedule dialog state
  const [createOpen, setCreateOpen] = useState(false);
  const [sourceWorkflowId, setSourceWorkflowId] = useState<string>("");
  const [createName, setCreateName] = useState("");
  const [createGoal, setCreateGoal] = useState("");
  const [createScheduledAt, setCreateScheduledAt] = useState(() =>
    buildPresetLocalDateTime(60),
  );
  const [createError, setCreateError] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);

  const isMountedRef = useRef(true);
  const fetchGenRef = useRef(0);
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

  const browserTz = useMemo(() => getBrowserTimeZone(), []);

  const loadSchedules = useCallback(async (targetPage: number) => {
    const gen = ++fetchGenRef.current;
    const token = readAuthToken();
    setLoading(true);
    setError(null);
    try {
      const pageRes = await getWorkflowsPage(
        token,
        targetPage,
        PAGE_SIZE,
        "scheduledAt,asc",
      );
      if (!isMountedRef.current || fetchGenRef.current !== gen) return;
      const nextTotalPages =
        pageRes.totalPages ?? (pageRes.content.length > 0 ? 1 : 0);
      if (targetPage > 0 && nextTotalPages > 0 && targetPage >= nextTotalPages) {
        setPage(Math.max(0, nextTotalPages - 1));
        return;
      }
      setAllWorkflows(pageRes.content);
      setTotalPages(nextTotalPages);
      setTotalElements(pageRes.totalElements ?? pageRes.content.length);
    } catch (err) {
      if (!isMountedRef.current || fetchGenRef.current !== gen) return;
      setError(
        err instanceof Error ? err.message : "Unable to load schedules.",
      );
    } finally {
      if (isMountedRef.current && fetchGenRef.current === gen) {
        setLoading(false);
      }
    }
  }, []);

  useEffect(() => {
    const gen = ++fetchGenRef.current;
    const token = readAuthToken();
    getWorkflowsPage(token, page, PAGE_SIZE, "scheduledAt,asc")
      .then((pageRes) => {
        if (!isMountedRef.current || fetchGenRef.current !== gen) return;
        const nextTotalPages =
          pageRes.totalPages ?? (pageRes.content.length > 0 ? 1 : 0);
        if (page > 0 && nextTotalPages > 0 && page >= nextTotalPages) {
          setPage(Math.max(0, nextTotalPages - 1));
          return;
        }
        setAllWorkflows(pageRes.content);
        setTotalPages(nextTotalPages);
        setTotalElements(pageRes.totalElements ?? pageRes.content.length);
        setError(null);
      })
      .catch((err) => {
        if (!isMountedRef.current || fetchGenRef.current !== gen) return;
        setError(
          err instanceof Error ? err.message : "Unable to load schedules.",
        );
      })
      .finally(() => {
        if (isMountedRef.current && fetchGenRef.current === gen) {
          setLoading(false);
        }
      });
  }, [page]);

  const scheduledWorkflows = useMemo(
    () => extractScheduledWorkflows(allWorkflows),
    [allWorkflows],
  );

  const metrics = useMemo(
    () => computeScheduleOverviewMetrics(scheduledWorkflows),
    [scheduledWorkflows],
  );

  const visibleSchedules = useMemo(
    () =>
      filterAndSortSchedules(
        scheduledWorkflows,
        searchQuery,
        statusFilter,
        timingFilter,
        sortKey,
      ),
    [scheduledWorkflows, searchQuery, statusFilter, timingFilter, sortKey],
  );

  const handleLifecycleAction = async (
    wf: Workflow,
    action: WorkflowLifecycleAction,
  ) => {
    if (actionBusyId !== null) return;
    const actionGen = ++fetchGenRef.current;
    const token = readAuthToken();
    setActionBusyId(wf.id);
    setFeedbackError(null);
    setFeedbackSuccess(null);
    try {
      const updated = await triggerWorkflowAction(wf.id, action, token);
      if (!isMountedRef.current || fetchGenRef.current !== actionGen) return;
      setAllWorkflows((prev) =>
        prev.map((item) => (item.id === updated.id ? updated : item)),
      );
      setFeedbackSuccess(
        `Scheduled workflow #${updated.id} (${updated.name}) transitioned to ${updated.status}.`,
      );
      void loadSchedules(page);
    } catch (err) {
      if (!isMountedRef.current) return;
      setFeedbackError(
        err instanceof Error
          ? err.message
          : `Failed to ${action} schedule #${wf.id}.`,
      );
    } finally {
      if (isMountedRef.current) setActionBusyId(null);
    }
  };

  const handleSelectSourceWorkflow = (rawId: string) => {
    setSourceWorkflowId(rawId);
    if (!rawId) return;
    const found = allWorkflows.find((w) => String(w.id) === rawId);
    if (found) {
      setCreateName(`${found.name} (Scheduled)`);
      setCreateGoal(found.goal ?? "");
    }
  };

  const handleCreateSchedule = async () => {
    if (creating) return;
    const validation = validateScheduleCreateInput({
      name: createName,
      goal: createGoal,
      scheduledAtLocal: createScheduledAt,
    });
    if (!validation.valid) {
      setCreateError(validation.error);
      return;
    }

    const token = readAuthToken();
    setCreating(true);
    setCreateError(null);
    try {
      const scheduledAt = formatLocalDateTimeForBackend(createScheduledAt);
      let payload = {
        name: createName.trim(),
        goal: createGoal.trim(),
        scheduledAt,
        tasks: [] as ReturnType<typeof buildDuplicateWorkflowPayload>["tasks"],
      };

      if (sourceWorkflowId) {
        const src = allWorkflows.find((w) => String(w.id) === sourceWorkflowId);
        if (!src) {
          throw new Error(
            "Selected template workflow is no longer loaded. Refresh and try again.",
          );
        }
        const sourceTasks = [];
          let taskPage = 0;
          let taskTotalPages = 1;
          const MAX_TASK_PAGES = 20;
          while (taskPage < taskTotalPages) {
            if (taskPage >= MAX_TASK_PAGES) {
              throw new Error(
                "Source workflow has too many task pages to schedule as a copy.",
              );
            }
            const pageData = await getWorkflowTasksPage(
              src.id,
              token,
              taskPage,
              100,
            );
            sourceTasks.push(...pageData.content);
            taskTotalPages =
              pageData.totalPages ??
              (pageData.last ? taskPage + 1 : taskPage + 2);
            if (pageData.last || pageData.content.length === 0) break;
            taskPage += 1;
          }
        const dupPayload = buildDuplicateWorkflowPayload(
          src,
          sourceTasks,
          createName,
          createGoal,
        );
        payload = { ...dupPayload, scheduledAt };
      }

      const created = await createWorkflow(payload, token);
      if (!isMountedRef.current) return;
      setCreateOpen(false);
      setSourceWorkflowId("");
      setCreateName("");
      setCreateGoal("");
      router.push(`/schedules/${created.id}`);
    } catch (err) {
      if (!isMountedRef.current) return;
      setCreateError(
        err instanceof Error ? err.message : "Failed to create schedule.",
      );
    } finally {
      if (isMountedRef.current) setCreating(false);
    }
  };

  return (
    <div className="space-y-5">
      <PageHeader
        title="Schedules"
        subtitle="Manage one-time scheduled workflow executions, upcoming triggers, and scheduler recovery."
        breadcrumbs={[
          { label: "OrynX", href: "/" },
          { label: "Schedules" },
        ]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Button
              variant="outlined"
              size="small"
              disabled={loading}
              onClick={() => void loadSchedules(page)}
              startIcon={<RefreshCw className="h-3.5 w-3.5" />}
            >
              Refresh
            </Button>
            <Link href="/designer">
              <Button
                variant="outlined"
                size="small"
                startIcon={<GitBranch className="h-3.5 w-3.5" />}
              >
                Open Designer
              </Button>
            </Link>
            <Button
              variant="contained"
              size="small"
              onClick={() => {
                setCreateError(null);
                setCreateScheduledAt(buildPresetLocalDateTime(60));
                setCreateOpen(true);
              }}
              startIcon={<Plus className="h-3.5 w-3.5" />}
            >
              Schedule Workflow
            </Button>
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
            No local JWT token detected (<code className="font-mono">orynx_token</code>). Scheduling API requests require authentication when security is enabled.
          </span>
        </div>
      )}

      <div
        role="note"
        className="flex items-start gap-2.5 rounded-lg border border-[#30363D] bg-[#161A1F] px-3.5 py-2.5 text-xs text-[#9AA3AD]"
      >
        <CalendarClock
          className="mt-0.5 h-4 w-4 shrink-0 text-[#4FB8A9]"
          aria-hidden="true"
        />
        <p className="leading-5">
          <span className="font-medium text-[#E6E8EB]">
            One-time scheduled execution:
          </span>{" "}
          <code className="font-mono">orchestrator-service</code> polls due{" "}
          <code className="font-mono">CREATED</code> workflows every 10s using{" "}
          <code className="font-mono">scheduledAt</code> (server{" "}
          <code className="font-mono">LocalDateTime</code>; browser timezone{" "}
          <code className="font-mono">{browserTz}</code>). Recurring/cron rules and schedule edit/delete endpoints are not yet exposed by the backend.
        </p>
      </div>

      {feedbackError && (
        <ErrorState
          compact
          title="Schedule action failed"
          message={feedbackError}
          onRetry={() => setFeedbackError(null)}
        />
      )}

      {feedbackSuccess && (
        <div
          role="status"
          className="flex items-center justify-between gap-2 rounded-lg border border-[#3D9970]/40 bg-[#3D9970]/12 px-3.5 py-2 text-xs text-[#5CC293]"
        >
          <span>{feedbackSuccess}</span>
          <button
            type="button"
            onClick={() => setFeedbackSuccess(null)}
            aria-label="Dismiss notification"
            className="rounded p-0.5 text-[#5CC293] hover:bg-[#3D9970]/20"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      <StatStrip>
        <StatTile label="Scheduled (Page)" value={metrics.totalScheduled} />
        <StatTile label="Upcoming" value={metrics.upcomingCount} tone="info" />
        <StatTile
          label="Due / Running"
          value={metrics.dueOrRunningCount}
          tone="warning"
        />
        <StatTile label="Paused" value={metrics.pausedCount} tone="warning" />
        <StatTile
          label="Executed"
          value={metrics.completedCount}
          tone="success"
        />
        <StatTile label="Failed" value={metrics.failedCount} tone="error" />
      </StatStrip>

      {/* Search, Filter & Sort Toolbar */}
      <div className="flex flex-col gap-3 rounded-lg border border-[#30363D] bg-[#161A1F] p-3 lg:flex-row lg:items-center lg:justify-between">
        <div className="relative flex-1">
          <Search
            className="pointer-events-none absolute left-3 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[#9AA3AD]"
            aria-hidden="true"
          />
          <input
            type="search"
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="Search scheduled workflows by name, goal, or ID..."
            aria-label="Search schedules"
            className="h-9 w-full rounded-md border border-[#30363D] bg-[#111418] pl-9 pr-8 text-xs text-[#E6E8EB] placeholder:text-[#737D88] focus:border-[#2F8F83] focus:outline-none"
          />
          {searchQuery && (
            <button
              type="button"
              onClick={() => setSearchQuery("")}
              aria-label="Clear schedule search"
              className="absolute right-2 top-1/2 -translate-y-1/2 rounded p-1 text-[#9AA3AD] hover:text-[#E6E8EB]"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <label className="flex items-center gap-1.5 text-xs text-[#9AA3AD]">
            <span>Timing</span>
            <select
              aria-label="Filter by schedule timing"
              value={timingFilter}
              onChange={(e) =>
                setTimingFilter(e.target.value as ScheduleTimingFilter)
              }
              className="h-9 rounded-md border border-[#30363D] bg-[#111418] px-2.5 text-xs text-[#E6E8EB] focus:border-[#2F8F83] focus:outline-none"
            >
              <option value="ALL">All timings</option>
              <option value="UPCOMING">Upcoming</option>
              <option value="DUE">Due / Running</option>
              <option value="EXECUTED">Executed / Terminal</option>
            </select>
          </label>

          <label className="flex items-center gap-1.5 text-xs text-[#9AA3AD]">
            <span>Status</span>
            <select
              aria-label="Filter by schedule status"
              value={statusFilter}
              onChange={(e) => setStatusFilter(e.target.value)}
              className="h-9 rounded-md border border-[#30363D] bg-[#111418] px-2.5 text-xs text-[#E6E8EB] focus:border-[#2F8F83] focus:outline-none"
            >
              {WORKFLOW_STATUS_OPTIONS.map((status) => (
                <option key={status} value={status}>
                  {status === "ALL" ? "All statuses" : status}
                </option>
              ))}
            </select>
          </label>

          <label className="flex items-center gap-1.5 text-xs text-[#9AA3AD]">
            <span>Sort</span>
            <select
              aria-label="Sort schedules"
              value={sortKey}
              onChange={(e) => setSortKey(e.target.value as ScheduleSortKey)}
              className="h-9 rounded-md border border-[#30363D] bg-[#111418] px-2.5 text-xs text-[#E6E8EB] focus:border-[#2F8F83] focus:outline-none"
            >
              {SCHEDULE_SORT_OPTIONS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </select>
          </label>
        </div>
      </div>

      {/* Main Schedule Listing */}
      {loading ? (
        <LoadingSkeleton rows={5} height={48} />
      ) : error ? (
        <ErrorState
          title="Unable to load schedules"
          message={error}
          onRetry={() => void loadSchedules(page)}
        />
      ) : visibleSchedules.length === 0 ? (
        <EmptyState
          title={
            searchQuery || statusFilter !== "ALL" || timingFilter !== "ALL"
              ? "No schedules match current filters"
              : "No scheduled workflows found"
          }
          description={
            searchQuery || statusFilter !== "ALL" || timingFilter !== "ALL"
              ? "Clear your search or reset timing/status filters to view scheduled workflows."
              : "Schedule a new workflow execution or clone an existing workflow DAG with a future scheduledAt timestamp."
          }
          action={
            searchQuery || statusFilter !== "ALL" || timingFilter !== "ALL" ? (
              <Button
                variant="outlined"
                size="small"
                onClick={() => {
                  setSearchQuery("");
                  setStatusFilter("ALL");
                  setTimingFilter("ALL");
                }}
              >
                Reset filters
              </Button>
            ) : (
              <Button
                variant="contained"
                size="small"
                onClick={() => {
                  setCreateError(null);
                  setCreateScheduledAt(buildPresetLocalDateTime(60));
                  setCreateOpen(true);
                }}
                startIcon={<Plus className="h-3.5 w-3.5" />}
              >
                Schedule Workflow
              </Button>
            )
          }
        />
      ) : (
        <div className="overflow-hidden rounded-lg border border-[#30363D] bg-[#161A1F]">
          {/* Desktop Table */}
          <div className="hidden overflow-x-auto md:block">
            <table className="w-full border-collapse text-left text-xs">
              <thead>
                <tr className="border-b border-[#30363D] bg-[#20252B] text-[11px] font-medium uppercase tracking-wider text-[#9AA3AD]">
                  <th className="px-4 py-2.5">Schedule / Workflow</th>
                  <th className="px-3 py-2.5">Status &amp; Timing</th>
                  <th className="px-3 py-2.5">Type</th>
                  <th className="px-3 py-2.5">Scheduled For</th>
                  <th className="px-3 py-2.5">Last / Active Run</th>
                  <th className="px-4 py-2.5 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-[#252A31]">
                {visibleSchedules.map((wf) => {
                  const busy = actionBusyId === wf.id;
                  const timing = getScheduleTimingState(wf);
                  const actions = getAvailableLifecycleActions(wf.status);
                  const canTriggerNow = wf.status.toUpperCase() === "CREATED";
                  const canCancel = actions.confirmRequired.includes("cancel");

                  return (
                    <tr
                      key={wf.id}
                      className="transition-colors hover:bg-[#20252B]/70"
                    >
                      <td className="max-w-[340px] px-4 py-3">
                        <div className="flex items-center gap-2">
                          <span className="shrink-0 rounded border border-[#30363D] bg-[#111418] px-1.5 py-0.5 font-mono text-[11px] text-[#9AA3AD]">
                            #{wf.id}
                          </span>
                          <Link
                            href={`/schedules/${wf.id}`}
                            className="truncate font-medium text-[#E6E8EB] transition-colors hover:text-[#4FB8A9]"
                          >
                            {wf.name}
                          </Link>
                        </div>
                        <p className="mt-1 truncate text-[11px] text-[#9AA3AD]">
                          {wf.goal || "No goal description"}
                        </p>
                      </td>

                      <td className="whitespace-nowrap px-3 py-3">
                        <div className="flex items-center gap-1.5">
                          <StatusBadge status={wf.status} />
                          <StatusBadge
                            status={timing.label}
                            tone={timing.tone}
                          />
                        </div>
                      </td>

                      <td className="whitespace-nowrap px-3 py-3 font-mono text-[11px] text-[#9AA3AD]">
                        One-time
                      </td>

                      <td className="whitespace-nowrap px-3 py-3">
                        <p className="font-mono text-[11px] text-[#E6E8EB]">
                          {formatScheduledAtDisplay(wf.scheduledAt)}
                        </p>
                        <p className="mt-0.5 font-mono text-[10px] text-[#9AA3AD]">
                          {timing.relativeText}
                        </p>
                      </td>

                      <td className="whitespace-nowrap px-3 py-3 font-mono text-[11px] text-[#9AA3AD]">
                        {wf.startedAt ? (
                          <span>
                            {formatEpochTimestamp(wf.startedAt)} ·{" "}
                            {formatDurationMs(wf.startedAt, wf.completedAt)}
                          </span>
                        ) : (
                          "Not triggered"
                        )}
                      </td>

                      <td className="whitespace-nowrap px-4 py-3 text-right">
                        <div className="inline-flex items-center justify-end gap-1.5">
                          {canTriggerNow && (
                            <Button
                              variant="outlined"
                              size="small"
                              disabled={busy}
                              onClick={() =>
                                setConfirmAction({
                                  workflow: wf,
                                  action: "start",
                                })
                              }
                              startIcon={<Play className="h-3 w-3" />}
                            >
                              Trigger Now
                            </Button>
                          )}
                          {canCancel && (
                            <Button
                              variant="outlined"
                              color="error"
                              size="small"
                              disabled={busy}
                              onClick={() =>
                                setConfirmAction({
                                  workflow: wf,
                                  action: "cancel",
                                })
                              }
                              startIcon={<Square className="h-3 w-3" />}
                            >
                              Cancel
                            </Button>
                          )}
                          <Link
                            href={`/schedules/${wf.id}`}
                            className="inline-flex h-7 items-center gap-1 rounded border border-[#30363D] bg-[#111418] px-2.5 text-[11px] font-medium text-[#E6E8EB] transition-colors hover:border-[#2F8F83]/60 hover:text-[#4FB8A9]"
                          >
                            Details
                            <ArrowRight
                              className="h-3 w-3"
                              aria-hidden="true"
                            />
                          </Link>
                        </div>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          {/* Mobile Cards */}
          <div className="divide-y divide-[#252A31] md:hidden">
            {visibleSchedules.map((wf) => {
              const timing = getScheduleTimingState(wf);
              return (
                <div key={wf.id} className="space-y-2.5 p-3.5">
                  <div className="flex items-start justify-between gap-2">
                    <div className="min-w-0">
                      <div className="flex items-center gap-2">
                        <span className="rounded border border-[#30363D] bg-[#111418] px-1.5 py-0.5 font-mono text-[11px] text-[#9AA3AD]">
                          #{wf.id}
                        </span>
                        <Link
                          href={`/schedules/${wf.id}`}
                          className="truncate text-xs font-medium text-[#E6E8EB] hover:text-[#4FB8A9]"
                        >
                          {wf.name}
                        </Link>
                      </div>
                      <p className="mt-1 font-mono text-[11px] text-[#9AA3AD]">
                        {formatScheduledAtDisplay(wf.scheduledAt)} ({timing.relativeText})
                      </p>
                    </div>
                    <StatusBadge status={wf.status} />
                  </div>

                  <div className="flex items-center justify-between gap-2 text-[11px]">
                    <span className="font-mono text-[#9AA3AD]">One-time</span>
                    <div className="flex items-center gap-1.5">
                      <Link
                        href={`/schedules/${wf.id}`}
                        className="rounded border border-[#30363D] bg-[#111418] px-2.5 py-1 font-medium text-[#E6E8EB]"
                      >
                        Details
                      </Link>
                      <Link
                        href={`/workflows/${wf.id}`}
                        className="rounded border border-[#30363D] bg-[#111418] px-2.5 py-1 font-medium text-[#4FB8A9]"
                      >
                        Execution
                      </Link>
                    </div>
                  </div>
                </div>
              );
            })}
          </div>

          {/* Pagination Footer */}
          <div className="flex flex-col gap-2 border-t border-[#30363D] bg-[#20252B]/50 px-4 py-2.5 text-[11px] text-[#9AA3AD] sm:flex-row sm:items-center sm:justify-between">
            <span>
              Showing {visibleSchedules.length} scheduled workflow(s) from page{" "}
              {page + 1}
              {totalPages > 0 ? ` of ${totalPages}` : ""} ({totalElements} total
              workflows).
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

      {/* Schedule Creation Dialog */}
      <Dialog
        open={createOpen}
        onClose={() => !creating && setCreateOpen(false)}
        maxWidth="sm"
        fullWidth
        aria-labelledby="create-schedule-dialog-title"
      >
        <form
          onSubmit={(e) => {
            e.preventDefault();
            void handleCreateSchedule();
          }}
          className="border border-[#30363D] bg-[#161A1F] p-5"
        >
          <div className="flex items-center justify-between border-b border-[#30363D] pb-3">
            <div>
              <h2
                id="create-schedule-dialog-title"
                className="text-sm font-semibold text-[#E6E8EB]"
              >
                Schedule One-Time Workflow
              </h2>
              <p className="mt-0.5 text-xs text-[#9AA3AD]">
                Creates a scheduled workflow using server LocalDateTime (no timezone offset persisted; browser: {browserTz}).
              </p>
            </div>
            <IconButton
              aria-label="Close schedule dialog"
              onClick={() => !creating && setCreateOpen(false)}
            >
              <X className="h-4 w-4 text-[#9AA3AD]" />
            </IconButton>
          </div>

          <div className="mt-4 space-y-3">
            {createError && (
              <ErrorState
                compact
                title="Schedule validation failed"
                message={createError}
              />
            )}

            <div>
              <label
                htmlFor="schedule-source-workflow"
                className="block text-[11px] font-medium uppercase tracking-wider text-[#9AA3AD]"
              >
                Template Workflow (optional — copies sanitized DAG)
              </label>
              <select
                id="schedule-source-workflow"
                value={sourceWorkflowId}
                onChange={(e) => handleSelectSourceWorkflow(e.target.value)}
                className="mt-1 h-9 w-full rounded-md border border-[#30363D] bg-[#111418] px-2.5 text-xs text-[#E6E8EB] focus:border-[#2F8F83] focus:outline-none"
              >
                <option value="">New standalone workflow (no tasks)</option>
                {allWorkflows.map((wf) => (
                  <option key={wf.id} value={String(wf.id)}>
                    #{wf.id} · {wf.name} ({wf.status})
                  </option>
                ))}
              </select>
            </div>

            <div>
              <label
                htmlFor="schedule-name-input"
                className="block text-[11px] font-medium uppercase tracking-wider text-[#9AA3AD]"
              >
                Schedule / Workflow Name
              </label>
              <input
                id="schedule-name-input"
                type="text"
                value={createName}
                onChange={(e) => setCreateName(e.target.value)}
                placeholder="e.g. eod-ledger-close"
                className="mt-1 h-9 w-full rounded-md border border-[#30363D] bg-[#111418] px-3 text-xs text-[#E6E8EB] placeholder:text-[#737D88] focus:border-[#2F8F83] focus:outline-none"
              />
            </div>

            <div>
              <label
                htmlFor="schedule-goal-input"
                className="block text-[11px] font-medium uppercase tracking-wider text-[#9AA3AD]"
              >
                Goal / Description
              </label>
              <textarea
                id="schedule-goal-input"
                rows={2}
                value={createGoal}
                onChange={(e) => setCreateGoal(e.target.value)}
                placeholder="Describe what runs when scheduled..."
                className="mt-1 w-full rounded-md border border-[#30363D] bg-[#111418] p-2.5 text-xs text-[#E6E8EB] placeholder:text-[#737D88] focus:border-[#2F8F83] focus:outline-none"
              />
            </div>

            <div>
              <div className="flex flex-wrap items-center justify-between gap-2">
                <label
                  htmlFor="schedule-datetime-input"
                  className="block text-[11px] font-medium uppercase tracking-wider text-[#9AA3AD]"
                >
                  Run At ({browserTz})
                </label>
                <div className="flex items-center gap-1.5">
                  {[
                    { label: "+15m", mins: 15 },
                    { label: "+1h", mins: 60 },
                    { label: "+24h", mins: 1440 },
                  ].map((preset) => (
                    <button
                      key={preset.label}
                      type="button"
                      onClick={() =>
                        setCreateScheduledAt(
                          buildPresetLocalDateTime(preset.mins),
                        )
                      }
                      className="rounded border border-[#30363D] bg-[#20252B] px-2 py-0.5 font-mono text-[10px] text-[#9AA3AD] hover:border-[#2F8F83] hover:text-[#4FB8A9]"
                    >
                      {preset.label}
                    </button>
                  ))}
                </div>
              </div>
              <input
                id="schedule-datetime-input"
                type="datetime-local"
                value={createScheduledAt}
                onChange={(e) => setCreateScheduledAt(e.target.value)}
                className="mt-1 h-9 w-full rounded-md border border-[#30363D] bg-[#111418] px-3 font-mono text-xs text-[#E6E8EB] focus:border-[#2F8F83] focus:outline-none"
              />
              <p className="mt-1 flex items-center gap-1.5 font-mono text-[10px] text-[#9AA3AD]">
                <Clock className="h-3 w-3 shrink-0" aria-hidden="true" />
                Payload:{" "}
                {createScheduledAt
                  ? formatLocalDateTimeForBackend(createScheduledAt)
                  : "—"}
              </p>
            </div>
          </div>

          <div className="mt-5 flex items-center justify-end gap-2 border-t border-[#30363D] pt-3">
            <Button
              variant="outlined"
              size="small"
              disabled={creating}
              onClick={() => setCreateOpen(false)}
            >
              Cancel
            </Button>
            <Button
              type="submit"
              variant="contained"
              size="small"
              disabled={creating}
              startIcon={<CalendarClock className="h-3.5 w-3.5" />}
            >
              {creating ? "Scheduling..." : "Create Schedule"}
            </Button>
          </div>
        </form>
      </Dialog>

      {/* Lifecycle Confirmation Dialog */}
      <Dialog
        open={Boolean(confirmAction)}
        onClose={() => actionBusyId === null && setConfirmAction(null)}
        maxWidth="xs"
        fullWidth
        aria-labelledby="schedule-action-confirm-title"
      >
        {confirmAction && (
          <div className="border border-[#30363D] bg-[#161A1F] p-5">
            <h2
              id="schedule-action-confirm-title"
              className="text-sm font-semibold text-[#E6E8EB]"
            >
              {confirmAction.action === "cancel"
                ? `Cancel Scheduled Workflow #${confirmAction.workflow.id}?`
                : `Trigger Scheduled Workflow #${confirmAction.workflow.id} Now?`}
            </h2>
            <p className="mt-2 text-xs leading-5 text-[#9AA3AD]">
              {confirmAction.action === "cancel"
                ? `Cancelling ${confirmAction.workflow.name} transitions it to CANCELLED and prevents scheduled execution.`
                : `Starting ${confirmAction.workflow.name} immediately executes it now rather than waiting for ${formatScheduledAtDisplay(confirmAction.workflow.scheduledAt)}.`}
            </p>
            <div className="mt-5 flex justify-end gap-2">
              <Button
                variant="outlined"
                size="small"
                onClick={() => setConfirmAction(null)}
              >
                Keep Schedule
              </Button>
              <Button
                variant="contained"
                color={confirmAction.action === "cancel" ? "error" : "primary"}
                size="small"
                disabled={actionBusyId !== null}
                onClick={() => {
                  const { workflow, action } = confirmAction;
                  setConfirmAction(null);
                  void handleLifecycleAction(workflow, action);
                }}
              >
                {confirmAction.action === "cancel"
                  ? "Confirm Cancel"
                  : "Confirm Trigger"}
              </Button>
            </div>
          </div>
        )}
      </Dialog>
    </div>
  );
}
