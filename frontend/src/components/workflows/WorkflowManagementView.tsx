"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import Divider from "@mui/material/Divider";
import IconButton from "@mui/material/IconButton";
import ListItemIcon from "@mui/material/ListItemIcon";
import ListItemText from "@mui/material/ListItemText";
import Menu from "@mui/material/Menu";
import MenuItem from "@mui/material/MenuItem";
import Tooltip from "@mui/material/Tooltip";
import Link from "next/link";
import { useRouter } from "next/navigation";
import {
  ArrowRight,
  ChevronLeft,
  ChevronRight,
  Copy,
  ExternalLink,
  GitBranch,
  Info,
  MoreHorizontal,
  Pause,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
  X,
  XCircle,
} from "lucide-react";
import { useCallback, useEffect, useMemo, useState, useSyncExternalStore } from "react";

import { PageHeader } from "@/components/ui/PageHeader";
import { StatStrip, StatTile } from "@/components/ui/StatTile";
import { EmptyState, ErrorState, LoadingSkeleton } from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  createWorkflow,
  DEFAULT_PAGE_SIZE,
  getDashboardSummary,
  getMyOrganizations,
  getWorkflowsByStatusPage,
  getWorkflowsPage,
  getWorkflowTasksPage,
  triggerWorkflowAction,
} from "@/services/api";
import { useUiStore } from "@/store/ui-store";
import type { MyEnterpriseOrg } from "@/types/enterprise";
import type {
  DashboardSummary,
  Workflow,
  WorkflowLifecycleAction,
} from "@/types/workflow";
import { formatDurationMs } from "@/utils/workflowDetailHelpers";
import {
  buildDuplicateWorkflowPayload,
  filterAndSortWorkflows,
  formatEpochTimestamp,
  getAvailableLifecycleActions,
  validateWorkflowCreateInput,
  WORKFLOW_SORT_OPTIONS,
  WORKFLOW_STATUS_OPTIONS,
  type WorkflowSortKey,
  type WorkflowStatusFilter,
} from "@/utils/workflowManagementHelpers";

const ACTION_LABELS: Record<WorkflowLifecycleAction, string> = {
  start: "Start Workflow",
  pause: "Pause Workflow",
  resume: "Resume Workflow",
  retry: "Retry Failed Workflow",
  cancel: "Cancel Workflow",
};

function readAuthToken(): string | undefined {
  if (typeof window === "undefined") return undefined;
  return (
    localStorage.getItem("orynx_token") ??
    localStorage.getItem("token") ??
    undefined
  );
}

export default function WorkflowManagementView() {
  const router = useRouter();
  const setWorkspaceWorkflows = useUiStore((s) => s.setWorkspaceWorkflows);

  const [workflows, setWorkflows] = useState<Workflow[]>([]);
  const [summary, setSummary] = useState<DashboardSummary | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [totalElements, setTotalElements] = useState(0);

  const [searchQuery, setSearchQuery] = useState("");
  const [statusFilter, setStatusFilter] = useState<WorkflowStatusFilter>("ALL");
  const [sortKey, setSortKey] = useState<WorkflowSortKey>("id-desc");

  const [actionBusyId, setActionBusyId] = useState<number | null>(null);
  const [feedbackError, setFeedbackError] = useState<string | null>(null);
  const [feedbackSuccess, setFeedbackSuccess] = useState<string | null>(null);

  // Row action menu state
  const [menuAnchor, setMenuAnchor] = useState<HTMLElement | null>(null);
  const [menuWorkflow, setMenuWorkflow] = useState<Workflow | null>(null);

  // Create workflow modal state
  const [createOpen, setCreateOpen] = useState(false);
  const [createName, setCreateName] = useState("");
  const [createGoal, setCreateGoal] = useState("");
  const [createOrgKey, setCreateOrgKey] = useState("");
  const [myOrgs, setMyOrgs] = useState<MyEnterpriseOrg[]>([]);
  const [createError, setCreateError] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);

  useEffect(() => {
    if (!createOpen) return;
    const token = readAuthToken();
    let cancelled = false;
    getMyOrganizations(token)
      .then((orgs) => {
        if (cancelled) return;
        setMyOrgs(orgs);
        const active = orgs.filter((o) => o.status === "ACTIVE");
        if (active.length === 1) {
          setCreateOrgKey((prev) => prev || active[0].orgKey);
        }
      })
      .catch(() => {
        if (!cancelled) setMyOrgs([]);
      });
    return () => {
      cancelled = true;
    };
  }, [createOpen]);

  // Duplicate workflow modal state
  const [duplicateTarget, setDuplicateTarget] = useState<Workflow | null>(null);
  const [duplicateName, setDuplicateName] = useState("");
  const [duplicateGoal, setDuplicateGoal] = useState("");
  const [duplicateError, setDuplicateError] = useState<string | null>(null);
  const [duplicating, setDuplicating] = useState(false);

  // Cancel confirmation modal state
  const [cancelTarget, setCancelTarget] = useState<Workflow | null>(null);

  const loadWorkflows = useCallback(
    async (targetPage: number, targetStatus: WorkflowStatusFilter) => {
      const token = readAuthToken();
      setLoading(true);
      setError(null);
      try {
        const [pageRes, summaryRes] = await Promise.all([
          targetStatus === "ALL"
            ? getWorkflowsPage(token, targetPage, DEFAULT_PAGE_SIZE)
            : getWorkflowsByStatusPage(
                targetStatus,
                token,
                targetPage,
                DEFAULT_PAGE_SIZE,
              ),
          getDashboardSummary(token).catch(() => null),
        ]);
        const nextTotalPages =
          pageRes.totalPages ?? (pageRes.content.length > 0 ? 1 : 0);
        if (targetPage > 0 && nextTotalPages > 0 && targetPage >= nextTotalPages) {
          setPage(Math.max(0, nextTotalPages - 1));
          return;
        }
        setWorkflows(pageRes.content);
        setTotalPages(nextTotalPages);
        setTotalElements(pageRes.totalElements ?? pageRes.content.length);
        setSummary(summaryRes);
        if (targetStatus === "ALL") {
          setWorkspaceWorkflows(pageRes.content);
        }
      } catch (err) {
        setError(
          err instanceof Error ? err.message : "Unable to load workflows.",
        );
      } finally {
        setLoading(false);
      }
    },
    [setWorkspaceWorkflows],
  );

  useEffect(() => {
    let active = true;
    const token = readAuthToken();
    Promise.all([
      statusFilter === "ALL"
        ? getWorkflowsPage(token, page, DEFAULT_PAGE_SIZE)
        : getWorkflowsByStatusPage(
            statusFilter,
            token,
            page,
            DEFAULT_PAGE_SIZE,
          ),
      getDashboardSummary(token).catch(() => null),
    ])
      .then(([pageRes, summaryRes]) => {
        if (!active) return;
        const nextTotalPages =
          pageRes.totalPages ?? (pageRes.content.length > 0 ? 1 : 0);
        if (page > 0 && nextTotalPages > 0 && page >= nextTotalPages) {
          setPage(Math.max(0, nextTotalPages - 1));
          return;
        }
        setWorkflows(pageRes.content);
        setTotalPages(nextTotalPages);
        setTotalElements(pageRes.totalElements ?? pageRes.content.length);
        setSummary(summaryRes);
        setError(null);
        if (statusFilter === "ALL") {
          setWorkspaceWorkflows(pageRes.content);
        }
      })
      .catch((err) => {
        if (!active) return;
        setError(
          err instanceof Error ? err.message : "Unable to load workflows.",
        );
      })
      .finally(() => {
        if (active) setLoading(false);
      });

    return () => {
      active = false;
    };
  }, [page, statusFilter, setWorkspaceWorkflows]);

  const visibleWorkflows = useMemo(
    () => filterAndSortWorkflows(workflows, searchQuery, statusFilter, sortKey),
    [workflows, searchQuery, statusFilter, sortKey],
  );

  const closeMenu = () => {
    setMenuAnchor(null);
    setMenuWorkflow(null);
  };

  const handleLifecycleAction = async (
    wf: Workflow,
    action: WorkflowLifecycleAction,
  ) => {
    if (actionBusyId !== null) return;
    const token = readAuthToken();
    setActionBusyId(wf.id);
    setFeedbackError(null);
    setFeedbackSuccess(null);
    try {
      const updated = await triggerWorkflowAction(wf.id, action, token);
      setWorkflows((prev) =>
        prev.map((item) => (item.id === updated.id ? updated : item)),
      );
      setFeedbackSuccess(
        `Workflow #${updated.id} (${updated.name}) transitioned to ${updated.status}.`,
      );
      void loadWorkflows(page, statusFilter);
    } catch (err) {
      setFeedbackError(
        err instanceof Error
          ? err.message
          : `Failed to ${action} workflow #${wf.id}.`,
      );
    } finally {
      setActionBusyId(null);
    }
  };

  const handleCreateSubmit = async () => {
    if (creating) return;
    const validation = validateWorkflowCreateInput(createName, createGoal);
    if (!validation.valid) {
      setCreateError(validation.error);
      return;
    }
    const activeOrgs = myOrgs.filter((o) => o.status === "ACTIVE");
    if (activeOrgs.length > 1 && !createOrgKey) {
      setCreateError("Select an organization before creating this workflow.");
      return;
    }
    const token = readAuthToken();
    setCreating(true);
    setCreateError(null);
    try {
      const created = await createWorkflow(
        {
          name: createName.trim(),
          goal: createGoal.trim(),
          ...(createOrgKey ? { orgKey: createOrgKey } : {}),
          tasks: [],
        },
        token,
      );
      setCreateOpen(false);
      setCreateName("");
      setCreateGoal("");
      setCreateOrgKey("");
      router.push(`/workflows/${created.id}`);
    } catch (err) {
      setCreateError(
        err instanceof Error ? err.message : "Failed to create workflow.",
      );
    } finally {
      setCreating(false);
    }
  };

  const openDuplicateModal = (wf: Workflow) => {
    closeMenu();
    setDuplicateTarget(wf);
    setDuplicateName(`${wf.name} (Copy)`);
    setDuplicateGoal(wf.goal ?? "");
    setDuplicateError(null);
  };

  const handleDuplicateSubmit = async () => {
    if (!duplicateTarget || duplicating) return;
    const validation = validateWorkflowCreateInput(
      duplicateName,
      duplicateGoal,
    );
    if (!validation.valid) {
      setDuplicateError(validation.error);
      return;
    }
    const token = readAuthToken();
    setDuplicating(true);
    setDuplicateError(null);
    try {
      const sourceTasks = [];
      let taskPage = 0;
      let taskTotalPages = 1;
      const MAX_TASK_PAGES = 20;
      while (taskPage < taskTotalPages) {
        if (taskPage >= MAX_TASK_PAGES) {
          throw new Error(
            "Workflow has too many task pages to safely duplicate in browser.",
          );
        }
        const pageData = await getWorkflowTasksPage(
          duplicateTarget.id,
          token,
          taskPage,
          100,
        );
        sourceTasks.push(...pageData.content);
        taskTotalPages = pageData.totalPages ?? (pageData.last ? taskPage + 1 : taskPage + 2);
        if (pageData.last || pageData.content.length === 0) break;
        taskPage += 1;
      }

      const payload = buildDuplicateWorkflowPayload(
        duplicateTarget,
        sourceTasks,
        duplicateName,
        duplicateGoal,
      );
      const created = await createWorkflow(payload, token);
      setDuplicateTarget(null);
      router.push(`/workflows/${created.id}`);
    } catch (err) {
      setDuplicateError(
        err instanceof Error ? err.message : "Failed to duplicate workflow.",
      );
    } finally {
      setDuplicating(false);
    }
  };

  const hasAuthToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      return () => window.removeEventListener("storage", onStoreChange);
    },
    () => Boolean(readAuthToken()),
    () => false,
  );

  const stats = useMemo(() => {
    if (summary) {
      return {
        total: summary.totalWorkflows,
        running: summary.runningWorkflows,
        paused: summary.pausedWorkflows,
        completed: summary.completedWorkflows,
        failed: summary.failedWorkflows,
        cancelled: summary.cancelledWorkflows,
      };
    }
    return {
      total: totalElements > 0 ? totalElements : "—",
      running: "—",
      paused: "—",
      completed: "—",
      failed: "—",
      cancelled: "—",
    };
  }, [summary, totalElements]);

  return (
    <div className="space-y-5">
      <PageHeader
        title="Workflows"
        subtitle="Manage orchestration definitions, inspect execution states, and trigger supported lifecycle transitions."
        breadcrumbs={[
          { label: "OrynX", href: "/" },
          { label: "Workflows" },
        ]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Button
              variant="outlined"
              size="small"
              onClick={() => void loadWorkflows(page, statusFilter)}
              disabled={loading}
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
                setCreateOpen(true);
              }}
              startIcon={<Plus className="h-3.5 w-3.5" />}
            >
              New Workflow
            </Button>
          </div>
        }
      />

      {!hasAuthToken && (
        <div
          role="status"
          className="flex items-start gap-2.5 rounded-lg border border-[#D6A35D]/35 bg-[#D6A35D]/10 px-3.5 py-2.5 text-xs text-[#E4B87A]"
        >
          <Info className="mt-0.5 h-4 w-4 shrink-0 text-[#D6A35D]" aria-hidden="true" />
          <span>
            No local JWT token detected (<code className="font-mono">orynx_token</code>). Requests to{" "}
            <code className="font-mono">orchestrator-service</code> require authentication when security is enabled.
          </span>
        </div>
      )}

      {feedbackError && (
        <ErrorState
          compact
          title="Workflow action failed"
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
        <StatTile label="Total Workflows" value={stats.total} />
        <StatTile label="Running" value={stats.running} tone="info" />
        <StatTile label="Paused" value={stats.paused} tone="warning" />
        <StatTile label="Completed" value={stats.completed} tone="success" />
        <StatTile label="Failed" value={stats.failed} tone="error" />
        <StatTile label="Cancelled" value={stats.cancelled} />
      </StatStrip>

      {/* Search, Filter & Sort Toolbar */}
      <div className="flex flex-col gap-3 rounded-lg border border-[#243656] bg-[#0C1628] p-3 lg:flex-row lg:items-center lg:justify-between">
        <div className="relative flex-1">
          <Search
            className="pointer-events-none absolute left-3 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[#9FB1CA]"
            aria-hidden="true"
          />
          <input
            type="search"
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="Search workflows by name, goal, or ID..."
            aria-label="Search workflows"
            className="h-9 w-full rounded-md border border-[#243656] bg-[#070E1B] pl-9 pr-8 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
          />
          {searchQuery && (
            <button
              type="button"
              onClick={() => setSearchQuery("")}
              aria-label="Clear search"
              className="absolute right-2 top-1/2 -translate-y-1/2 rounded p-1 text-[#9FB1CA] hover:text-[#F1F5FA]"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <label className="flex items-center gap-1.5 text-xs text-[#9FB1CA]">
            <span>Status</span>
            <select
              aria-label="Filter by workflow status"
              value={statusFilter}
              onChange={(e) => {
                setPage(0);
                setStatusFilter(e.target.value as WorkflowStatusFilter);
              }}
              className="h-9 rounded-md border border-[#243656] bg-[#070E1B] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
            >
              {WORKFLOW_STATUS_OPTIONS.map((status) => (
                <option key={status} value={status}>
                  {status === "ALL" ? "All statuses" : status}
                </option>
              ))}
            </select>
          </label>

          <label className="flex items-center gap-1.5 text-xs text-[#9FB1CA]">
            <span>Sort</span>
            <select
              aria-label="Sort workflows"
              value={sortKey}
              onChange={(e) => setSortKey(e.target.value as WorkflowSortKey)}
              className="h-9 rounded-md border border-[#243656] bg-[#070E1B] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
            >
              {WORKFLOW_SORT_OPTIONS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </select>
          </label>
        </div>
      </div>

      {/* Main Listing */}
      {loading ? (
        <LoadingSkeleton rows={6} height={48} />
      ) : error ? (
        <ErrorState
          title="Unable to load workflows"
          message={error}
          onRetry={() => void loadWorkflows(page, statusFilter)}
        />
      ) : visibleWorkflows.length === 0 ? (
        <EmptyState
          title={
            searchQuery || statusFilter !== "ALL"
              ? "No workflows match current filters"
              : "No workflows created yet"
          }
          description={
            searchQuery || statusFilter !== "ALL"
              ? "Try clearing your search query or switching the status filter."
              : "Create your first workflow definition or author a multi-step DAG in the Visual Designer."
          }
          action={
            searchQuery || statusFilter !== "ALL" ? (
              <Button
                variant="outlined"
                size="small"
                onClick={() => {
                  setSearchQuery("");
                  setStatusFilter("ALL");
                  setPage(0);
                }}
              >
                Reset filters
              </Button>
            ) : (
              <div className="flex flex-wrap items-center justify-center gap-2">
                <Button
                  variant="contained"
                  size="small"
                  onClick={() => setCreateOpen(true)}
                  startIcon={<Plus className="h-3.5 w-3.5" />}
                >
                  New Workflow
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
              </div>
            )
          }
        />
      ) : (
        <div className="overflow-hidden rounded-lg border border-[#243656] bg-[#0C1628]">
          {/* Desktop Table */}
          <div className="hidden overflow-x-auto md:block">
            <table className="w-full border-collapse text-left text-xs">
              <thead>
                <tr className="border-b border-[#243656] bg-[#12203A] text-[11px] font-medium uppercase tracking-wider text-[#9FB1CA]">
                  <th className="px-4 py-2.5">Workflow</th>
                  <th className="px-3 py-2.5">Status</th>
                  <th className="px-3 py-2.5">Trigger / Deps</th>
                  <th className="px-3 py-2.5">Started</th>
                  <th className="px-3 py-2.5">Duration</th>
                  <th className="px-4 py-2.5 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-[#1B2B48]">
                {visibleWorkflows.map((wf) => {
                  const busy = actionBusyId === wf.id;
                  const actions = getAvailableLifecycleActions(wf.status);
                  const quickAction = actions.immediate[0];

                  return (
                    <tr
                      key={wf.id}
                      className="transition-colors hover:bg-[#12203A]/70"
                    >
                      <td className="max-w-[380px] px-4 py-3">
                        <div className="flex items-center gap-2">
                          <span className="shrink-0 rounded border border-[#243656] bg-[#070E1B] px-1.5 py-0.5 font-mono text-[11px] text-[#9FB1CA]">
                            #{wf.id}
                          </span>
                          <Link
                            href={`/workflows/${wf.id}`}
                            className="truncate font-medium text-[#F1F5FA] transition-colors hover:text-[#F7B267]"
                          >
                            {wf.name}
                          </Link>
                        </div>
                        <p className="mt-1 truncate text-[11px] text-[#9FB1CA]">
                          {wf.goal || "No goal description provided"}
                        </p>
                      </td>

                      <td className="whitespace-nowrap px-3 py-3">
                        <StatusBadge status={wf.status} />
                      </td>

                      <td className="whitespace-nowrap px-3 py-3 font-mono text-[11px] text-[#9FB1CA]">
                        {wf.dependsOnWorkflow?.id
                          ? `Depends on #${wf.dependsOnWorkflow.id}`
                          : wf.scheduled
                            ? "Scheduled"
                            : "On-demand"}
                      </td>

                      <td className="whitespace-nowrap px-3 py-3 font-mono text-[11px] text-[#9FB1CA]">
                        {formatEpochTimestamp(wf.startedAt)}
                      </td>

                      <td className="whitespace-nowrap px-3 py-3 font-mono text-[11px] tabular-nums text-[#F1F5FA]">
                        {formatDurationMs(wf.startedAt, wf.completedAt)}
                      </td>

                      <td className="whitespace-nowrap px-4 py-3 text-right">
                        <div className="inline-flex items-center justify-end gap-1.5">
                          {quickAction && (
                            <Button
                              variant="outlined"
                              size="small"
                              disabled={busy}
                              onClick={() =>
                                void handleLifecycleAction(wf, quickAction)
                              }
                            >
                              {quickAction.charAt(0).toUpperCase() +
                                quickAction.slice(1)}
                            </Button>
                          )}

                          <Link
                            href={`/workflows/${wf.id}`}
                            className="inline-flex h-7 items-center gap-1 rounded border border-[#243656] bg-[#070E1B] px-2.5 text-[11px] font-medium text-[#F1F5FA] transition-colors hover:border-[#F59E3F]/60 hover:text-[#F7B267]"
                          >
                            Inspect
                            <ArrowRight className="h-3 w-3" aria-hidden="true" />
                          </Link>

                          <IconButton
                            size="small"
                            aria-label={`Actions for workflow ${wf.name}`}
                            onClick={(e) => {
                              setMenuAnchor(e.currentTarget);
                              setMenuWorkflow(wf);
                            }}
                          >
                            <MoreHorizontal className="h-4 w-4 text-[#9FB1CA]" />
                          </IconButton>
                        </div>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          {/* Mobile Compact List */}
          <div className="divide-y divide-[#1B2B48] md:hidden">
            {visibleWorkflows.map((wf) => (
              <div key={wf.id} className="space-y-2.5 p-3.5">
                <div className="flex items-start justify-between gap-2">
                  <div className="min-w-0">
                    <div className="flex items-center gap-2">
                      <span className="rounded border border-[#243656] bg-[#070E1B] px-1.5 py-0.5 font-mono text-[11px] text-[#9FB1CA]">
                        #{wf.id}
                      </span>
                      <Link
                        href={`/workflows/${wf.id}`}
                        className="truncate text-xs font-medium text-[#F1F5FA] hover:text-[#F7B267]"
                      >
                        {wf.name}
                      </Link>
                    </div>
                    <p className="mt-1 line-clamp-2 text-[11px] text-[#9FB1CA]">
                      {wf.goal || "No goal description provided"}
                    </p>
                  </div>
                  <StatusBadge status={wf.status} />
                </div>

                <div className="flex items-center justify-between gap-2 text-[11px] text-[#9FB1CA]">
                  <span className="font-mono">
                    {formatEpochTimestamp(wf.startedAt)} ·{" "}
                    {formatDurationMs(wf.startedAt, wf.completedAt)}
                  </span>
                  <div className="flex items-center gap-1.5">
                    <Link
                      href={`/workflows/${wf.id}`}
                      className="rounded border border-[#243656] bg-[#070E1B] px-2 py-1 text-[11px] font-medium text-[#F1F5FA] hover:border-[#F59E3F]"
                    >
                      Inspect
                    </Link>
                    <IconButton
                      size="small"
                      aria-label={`Actions for workflow ${wf.name}`}
                      onClick={(e) => {
                        setMenuAnchor(e.currentTarget);
                        setMenuWorkflow(wf);
                      }}
                    >
                      <MoreHorizontal className="h-4 w-4 text-[#9FB1CA]" />
                    </IconButton>
                  </div>
                </div>
              </div>
            ))}
          </div>

          {/* Pagination & Capability Footer */}
          <div className="flex flex-col gap-2 border-t border-[#243656] bg-[#12203A]/50 px-4 py-2.5 text-[11px] text-[#9FB1CA] sm:flex-row sm:items-center sm:justify-between">
            <div className="flex items-center gap-1.5">
              <Tooltip title="Metadata editing, deletion, and version history are not exposed by orchestrator-service.">
                <Info className="h-3.5 w-3.5 shrink-0 text-[#7489A8]" aria-hidden="true" />
              </Tooltip>
              <span>
                Showing {visibleWorkflows.length} workflow(s) on page {page + 1}
                {totalPages > 0 ? ` of ${totalPages}` : ""} ({totalElements} total)
                {totalPages > 1 ? " · search & sort apply to current page." : "."}
              </span>
            </div>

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

      {/* Row Context Action Menu */}
      <Menu
        anchorEl={menuAnchor}
        open={Boolean(menuAnchor && menuWorkflow)}
        onClose={closeMenu}
        slotProps={{
          paper: {
            sx: {
              backgroundColor: "#12203A",
              border: "1px solid #243656",
              color: "#F1F5FA",
              minWidth: 210,
            },
          },
        }}
      >
        {menuWorkflow && (
          <div>
            <MenuItem
              onClick={() => {
                const id = menuWorkflow.id;
                closeMenu();
                router.push(`/workflows/${id}`);
              }}
            >
              <ListItemIcon>
                <ExternalLink className="h-3.5 w-3.5 text-[#F7B267]" />
              </ListItemIcon>
              <ListItemText>
                <span className="text-xs">View Workflow Detail</span>
              </ListItemText>
            </MenuItem>

            <MenuItem
              onClick={() => {
                const id = menuWorkflow.id;
                closeMenu();
                router.push(`/designer?workflowId=${id}`);
              }}
            >
              <ListItemIcon>
                <GitBranch className="h-3.5 w-3.5 text-[#9FB1CA]" />
              </ListItemIcon>
              <ListItemText>
                <span className="text-xs">Edit in Designer</span>
              </ListItemText>
            </MenuItem>

            <MenuItem onClick={() => openDuplicateModal(menuWorkflow)}>
              <ListItemIcon>
                <Copy className="h-3.5 w-3.5 text-[#9FB1CA]" />
              </ListItemIcon>
              <ListItemText>
                <span className="text-xs">Duplicate Workflow...</span>
              </ListItemText>
            </MenuItem>

            {(getAvailableLifecycleActions(menuWorkflow.status).immediate.length > 0 ||
              getAvailableLifecycleActions(menuWorkflow.status).confirmRequired.length > 0) && (
              <Divider sx={{ borderColor: "#243656", my: 0.5 }} />
            )}

            {getAvailableLifecycleActions(menuWorkflow.status).immediate.map(
              (action) => (
                <MenuItem
                  key={action}
                  onClick={() => {
                    const wf = menuWorkflow;
                    closeMenu();
                    void handleLifecycleAction(wf, action);
                  }}
                >
                  <ListItemIcon>
                    {action === "start" || action === "resume" ? (
                      <Play className="h-3.5 w-3.5 text-[#5CC293]" />
                    ) : action === "pause" ? (
                      <Pause className="h-3.5 w-3.5 text-[#E4B87A]" />
                    ) : (
                      <RotateCcw className="h-3.5 w-3.5 text-[#E4B87A]" />
                    )}
                  </ListItemIcon>
                  <ListItemText>
                    <span className="text-xs">{ACTION_LABELS[action]}</span>
                  </ListItemText>
                </MenuItem>
              ),
            )}

            {getAvailableLifecycleActions(
              menuWorkflow.status,
            ).confirmRequired.map((action) => (
              <MenuItem
                key={action}
                onClick={() => {
                  const wf = menuWorkflow;
                  closeMenu();
                  setCancelTarget(wf);
                }}
              >
                <ListItemIcon>
                  <XCircle className="h-3.5 w-3.5 text-[#E88B8B]" />
                </ListItemIcon>
                <ListItemText>
                  <span className="text-xs text-[#E88B8B]">
                    {ACTION_LABELS[action]}...
                  </span>
                </ListItemText>
              </MenuItem>
            ))}
          </div>
        )}
      </Menu>

      {/* Create Workflow Dialog */}
      <Dialog
        open={createOpen}
        onClose={() => !creating && setCreateOpen(false)}
        maxWidth="sm"
        fullWidth
        aria-labelledby="create-workflow-dialog-title"
      >
        <form
          onSubmit={(e) => {
            e.preventDefault();
            void handleCreateSubmit();
          }}
          className="border border-[#243656] bg-[#0C1628] p-5"
        >
          <div className="flex items-center justify-between border-b border-[#243656] pb-3">
            <div>
              <h2
                id="create-workflow-dialog-title"
                className="text-sm font-semibold text-[#F1F5FA]"
              >
                Create Workflow
              </h2>
              <p className="mt-0.5 text-xs text-[#9FB1CA]">
                Register a workflow resource in orchestrator-service or open the DAG Designer.
              </p>
            </div>
            <IconButton
              aria-label="Close create dialog"
              onClick={() => !creating && setCreateOpen(false)}
            >
              <X className="h-4 w-4 text-[#9FB1CA]" />
            </IconButton>
          </div>

          <div className="mt-4 space-y-3">
            {createError && (
              <ErrorState compact title="Unable to create workflow" message={createError} />
            )}

            <div>
              <label
                htmlFor="new-workflow-name"
                className="block text-[11px] font-medium uppercase tracking-wider text-[#9FB1CA]"
              >
                Workflow Name
              </label>
              <input
                id="new-workflow-name"
                type="text"
                value={createName}
                onChange={(e) => setCreateName(e.target.value)}
                placeholder="e.g. nightly-ledger-reconciliation"
                className="mt-1 h-9 w-full rounded-md border border-[#243656] bg-[#070E1B] px-3 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>

            <div>
              <label
                htmlFor="new-workflow-goal"
                className="block text-[11px] font-medium uppercase tracking-wider text-[#9FB1CA]"
              >
                Goal / Description
              </label>
              <textarea
                id="new-workflow-goal"
                rows={3}
                value={createGoal}
                onChange={(e) => setCreateGoal(e.target.value)}
                placeholder="Describe what this workflow orchestrates..."
                className="mt-1 w-full rounded-md border border-[#243656] bg-[#070E1B] p-3 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>

            {myOrgs.length > 0 && (
              <div>
                <label
                  htmlFor="new-workflow-org"
                  className="block text-[11px] font-medium uppercase tracking-wider text-[#9FB1CA]"
                >
                  Organization
                  {myOrgs.filter((o) => o.status === "ACTIVE").length > 1 ? " *" : ""}
                </label>
                <select
                  id="new-workflow-org"
                  value={createOrgKey}
                  onChange={(e) => setCreateOrgKey(e.target.value)}
                  className="mt-1 h-9 w-full rounded-md border border-[#243656] bg-[#070E1B] px-3 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                >
                  <option value="">Select organization...</option>
                  {myOrgs.map((org) => (
                    <option
                      key={org.orgKey}
                      value={org.orgKey}
                      disabled={org.status !== "ACTIVE"}
                    >
                      {org.displayName} ({org.orgKey})
                      {org.status !== "ACTIVE" ? " — SUSPENDED" : ""}
                    </option>
                  ))}
                </select>
              </div>
            )}
          </div>

          <div className="mt-5 flex flex-wrap items-center justify-between gap-2 border-t border-[#243656] pt-3">
            <Link href="/designer" onClick={() => setCreateOpen(false)}>
              <Button
                variant="outlined"
                size="small"
                startIcon={<GitBranch className="h-3.5 w-3.5" />}
              >
                Author DAG in Designer
              </Button>
            </Link>

            <div className="flex items-center gap-2">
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
              >
                {creating ? "Creating..." : "Create Workflow"}
              </Button>
            </div>
          </div>
        </form>
      </Dialog>

      {/* Duplicate Workflow Dialog */}
      <Dialog
        open={Boolean(duplicateTarget)}
        onClose={() => !duplicating && setDuplicateTarget(null)}
        maxWidth="sm"
        fullWidth
        aria-labelledby="duplicate-workflow-dialog-title"
      >
        <form
          onSubmit={(e) => {
            e.preventDefault();
            void handleDuplicateSubmit();
          }}
          className="border border-[#243656] bg-[#0C1628] p-5"
        >
          <div className="flex items-center justify-between border-b border-[#243656] pb-3">
            <div>
              <h2
                id="duplicate-workflow-dialog-title"
                className="text-sm font-semibold text-[#F1F5FA]"
              >
                Duplicate Workflow #{duplicateTarget?.id}
              </h2>
              <p className="mt-0.5 text-xs text-[#9FB1CA]">
                Creates an independent CREATED workflow with the task DAG definition. Execution history, runtime state, and raw credentials are excluded.
              </p>
            </div>
            <IconButton
              aria-label="Close duplicate dialog"
              onClick={() => !duplicating && setDuplicateTarget(null)}
            >
              <X className="h-4 w-4 text-[#9FB1CA]" />
            </IconButton>
          </div>

          <div className="mt-4 space-y-3">
            {duplicateError && (
              <ErrorState compact title="Duplication failed" message={duplicateError} />
            )}

            <div>
              <label
                htmlFor="duplicate-workflow-name"
                className="block text-[11px] font-medium uppercase tracking-wider text-[#9FB1CA]"
              >
                New Workflow Name
              </label>
              <input
                id="duplicate-workflow-name"
                type="text"
                value={duplicateName}
                onChange={(e) => setDuplicateName(e.target.value)}
                className="mt-1 h-9 w-full rounded-md border border-[#243656] bg-[#070E1B] px-3 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>

            <div>
              <label
                htmlFor="duplicate-workflow-goal"
                className="block text-[11px] font-medium uppercase tracking-wider text-[#9FB1CA]"
              >
                Goal / Description
              </label>
              <textarea
                id="duplicate-workflow-goal"
                rows={3}
                value={duplicateGoal}
                onChange={(e) => setDuplicateGoal(e.target.value)}
                className="mt-1 w-full rounded-md border border-[#243656] bg-[#070E1B] p-3 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>
          </div>

          <div className="mt-5 flex items-center justify-end gap-2 border-t border-[#243656] pt-3">
            <Button
              variant="outlined"
              size="small"
              disabled={duplicating}
              onClick={() => setDuplicateTarget(null)}
            >
              Cancel
            </Button>
            <Button
              type="submit"
              variant="contained"
              size="small"
              disabled={duplicating}
              startIcon={<Copy className="h-3.5 w-3.5" />}
            >
              {duplicating ? "Duplicating..." : "Create Duplicate"}
            </Button>
          </div>
        </form>
      </Dialog>

      {/* Cancel Confirmation Dialog */}
      <Dialog
        open={Boolean(cancelTarget)}
        onClose={() => setCancelTarget(null)}
        maxWidth="xs"
        fullWidth
        aria-labelledby="cancel-workflow-dialog-title"
      >
        <div className="border border-[#243656] bg-[#0C1628] p-5">
          <h2
            id="cancel-workflow-dialog-title"
            className="text-sm font-semibold text-[#F1F5FA]"
          >
            Cancel Workflow #{cancelTarget?.id}?
          </h2>
          <p className="mt-2 text-xs leading-5 text-[#9FB1CA]">
            Cancelling <span className="font-medium text-[#F1F5FA]">{cancelTarget?.name}</span>{" "}
            transitions it to <code className="font-mono">CANCELLED</code> and halts active execution. This action cannot be undone.
          </p>
          <div className="mt-5 flex items-center justify-end gap-2">
            <Button
              variant="outlined"
              size="small"
              onClick={() => setCancelTarget(null)}
            >
              Keep Running
            </Button>
            <Button
              variant="contained"
              color="error"
              size="small"
              disabled={actionBusyId !== null}
              onClick={() => {
                if (!cancelTarget) return;
                const wf = cancelTarget;
                setCancelTarget(null);
                void handleLifecycleAction(wf, "cancel");
              }}
            >
              Confirm Cancel
            </Button>
          </div>
        </div>
      </Dialog>
    </div>
  );
}
