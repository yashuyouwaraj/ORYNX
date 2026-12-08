"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import IconButton from "@mui/material/IconButton";
import Link from "next/link";
import {
  ArrowRight,
  CalendarClock,
  ChevronLeft,
  ChevronRight,
  Clock,
  Pause,
  Play,
  Plus,
  Power,
  RefreshCw,
  Search,
  Trash2,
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
  createSchedule,
  deleteSchedule,
  getSchedulesPage,
  getWorkflowsPage,
  previewCronSchedule,
  triggerScheduleLifecycle,
} from "@/services/api";
import type {
  MissedFirePolicy,
  NextFirePreview,
  ScheduleConcurrencyPolicy,
  ScheduleLifecycleAction,
  ScheduleVersionPolicy,
  Workflow,
  WorkflowSchedule,
} from "@/types/workflow";
import {
  AUTH_CHANGED_EVENT,
  getActiveAuthToken,
  getStoredAuthToken,
} from "@/lib/auth/session";
import { getBrowserTimeZone } from "@/utils/schedulingHelpers";

const PAGE_SIZE = 20;

const COMMON_TIMEZONES = [
  "UTC",
  "Asia/Kolkata",
  "America/New_York",
  "America/Los_Angeles",
  "Europe/London",
  "Europe/Berlin",
  "Asia/Tokyo",
  "Australia/Sydney",
];

const CRON_PRESETS = [
  { label: "Every minute", value: "0 * * * * *" },
  { label: "Every 5 minutes", value: "0 */5 * * * *" },
  { label: "Hourly", value: "0 0 * * * *" },
  { label: "Daily 09:00", value: "0 0 9 * * *" },
];

type ScheduleFilterState = "ALL" | "ACTIVE" | "PAUSED" | "DISABLED";

function readAuthToken(): string | undefined {
  return getActiveAuthToken(getStoredAuthToken()) ?? undefined;
}

function formatEpochInZone(epochMs: number | null | undefined, tz: string): string {
  if (!epochMs) return "—";
  try {
    return new Intl.DateTimeFormat(undefined, {
      timeZone: tz,
      year: "numeric",
      month: "short",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit",
      timeZoneName: "short",
    }).format(new Date(epochMs));
  } catch {
    return new Date(epochMs).toISOString();
  }
}

function getScheduleStatusBadge(schedule: WorkflowSchedule): {
  label: string;
  tone: "success" | "warning" | "neutral";
} {
  if (!schedule.enabled) {
    return { label: "DISABLED", tone: "neutral" };
  }
  if (schedule.paused) {
    return { label: "PAUSED", tone: "warning" };
  }
  return { label: "ACTIVE", tone: "success" };
}

export default function SchedulesView() {
  const [schedules, setSchedules] = useState<WorkflowSchedule[]>([]);
  const [workflows, setWorkflows] = useState<Workflow[]>([]);
  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [totalElements, setTotalElements] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const [searchQuery, setSearchQuery] = useState("");
  const [statusFilter, setStatusFilter] = useState<ScheduleFilterState>("ALL");
  const [actionBusyId, setActionBusyId] = useState<number | null>(null);
  const [feedbackError, setFeedbackError] = useState<string | null>(null);
  const [feedbackSuccess, setFeedbackSuccess] = useState<string | null>(null);
  const [confirmDelete, setConfirmDelete] = useState<WorkflowSchedule | null>(null);

  const browserTz = useMemo(() => getBrowserTimeZone(), []);
  const timezoneOptions = useMemo(() => {
    const set = new Set([browserTz, ...COMMON_TIMEZONES]);
    return Array.from(set);
  }, [browserTz]);

  // Create schedule dialog state
  const [createOpen, setCreateOpen] = useState(false);
  const [workflowIdInput, setWorkflowIdInput] = useState("");
  const [nameInput, setNameInput] = useState("");
  const [cronInput, setCronInput] = useState("0 */5 * * * *");
  const [timezoneInput, setTimezoneInput] = useState(() => getBrowserTimeZone());
  const [versionPolicy, setVersionPolicy] = useState<ScheduleVersionPolicy>(
    "CURRENT_VERSION_AT_FIRE_TIME",
  );
  const [pinnedVersionInput, setPinnedVersionInput] = useState("1");
  const [missedFirePolicy, setMissedFirePolicy] =
    useState<MissedFirePolicy>("SKIP");
  const [concurrencyPolicy, setConcurrencyPolicy] =
    useState<ScheduleConcurrencyPolicy>("FORBID_OVERLAPPING");
  const [enabledInput, setEnabledInput] = useState(true);
  const [preview, setPreview] = useState<NextFirePreview | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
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
      window.addEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      };
    },
    () => Boolean(readAuthToken()),
    () => false,
  );

  const loadData = useCallback(async (targetPage: number) => {
    const token = readAuthToken();
    if (!token) {
      setLoading(false);
      return;
    }
    const gen = ++fetchGenRef.current;
    setLoading(true);
    setError(null);
    try {
      const [schedRes, wfRes] = await Promise.all([
        getSchedulesPage(token, targetPage, PAGE_SIZE),
        getWorkflowsPage(token, 0, 100),
      ]);
      if (!isMountedRef.current || fetchGenRef.current !== gen) return;
      const nextTotalPages =
        schedRes.totalPages ?? (schedRes.content.length > 0 ? 1 : 0);
      if (targetPage > 0 && nextTotalPages > 0 && targetPage >= nextTotalPages) {
        setPage(Math.max(0, nextTotalPages - 1));
        return;
      }
      setSchedules(schedRes.content);
      setTotalPages(nextTotalPages);
      setTotalElements(schedRes.totalElements ?? schedRes.content.length);
      setWorkflows(wfRes.content);
      setWorkflowIdInput((prev) =>
        prev || (wfRes.content[0] ? String(wfRes.content[0].id) : ""),
      );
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
    const token = readAuthToken();
    if (!token) {
      const idleTimer = window.setTimeout(() => {
        setLoading(false);
      }, 0);
      return () => window.clearTimeout(idleTimer);
    }
    const gen = ++fetchGenRef.current;
    Promise.all([
      getSchedulesPage(token, page, PAGE_SIZE),
      getWorkflowsPage(token, 0, 100),
    ])
      .then(([schedRes, wfRes]) => {
        if (!isMountedRef.current || fetchGenRef.current !== gen) return;
        const nextTotalPages =
          schedRes.totalPages ?? (schedRes.content.length > 0 ? 1 : 0);
        if (page > 0 && nextTotalPages > 0 && page >= nextTotalPages) {
          setPage(Math.max(0, nextTotalPages - 1));
          return;
        }
        setSchedules(schedRes.content);
        setTotalPages(nextTotalPages);
        setTotalElements(schedRes.totalElements ?? schedRes.content.length);
        setWorkflows(wfRes.content);
        setWorkflowIdInput((prev) =>
          prev || (wfRes.content[0] ? String(wfRes.content[0].id) : ""),
        );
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
  }, [page, hasAuthToken]);

  const metrics = useMemo(() => {
    let active = 0;
    let paused = 0;
    let disabled = 0;
    for (const s of schedules) {
      if (!s.enabled) disabled += 1;
      else if (s.paused) paused += 1;
      else active += 1;
    }
    return {
      total: totalElements || schedules.length,
      active,
      paused,
      disabled,
    };
  }, [schedules, totalElements]);

  const filteredSchedules = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    return schedules.filter((s) => {
      if (statusFilter === "ACTIVE" && (!s.enabled || s.paused)) return false;
      if (statusFilter === "PAUSED" && (!s.enabled || !s.paused)) return false;
      if (statusFilter === "DISABLED" && s.enabled) return false;
      if (!q) return true;
      return (
        s.name.toLowerCase().includes(q) ||
        s.workflowName.toLowerCase().includes(q) ||
        s.cronExpression.toLowerCase().includes(q) ||
        s.timezone.toLowerCase().includes(q) ||
        String(s.id).includes(q)
      );
    });
  }, [schedules, searchQuery, statusFilter]);

  const handleLifecycle = async (
    schedule: WorkflowSchedule,
    action: ScheduleLifecycleAction,
  ) => {
    const token = readAuthToken();
    setActionBusyId(schedule.id);
    setFeedbackError(null);
    setFeedbackSuccess(null);
    try {
      const updated = await triggerScheduleLifecycle(schedule.id, action, token);
      setSchedules((prev) =>
        prev.map((item) => (item.id === updated.id ? updated : item)),
      );
      setFeedbackSuccess(`Schedule "${updated.name}" updated (${action}).`);
    } catch (err) {
      setFeedbackError(
        err instanceof Error ? err.message : `Failed to ${action} schedule.`,
      );
    } finally {
      setActionBusyId(null);
    }
  };

  const handleDelete = async (schedule: WorkflowSchedule) => {
    const token = readAuthToken();
    setActionBusyId(schedule.id);
    setFeedbackError(null);
    setFeedbackSuccess(null);
    try {
      await deleteSchedule(schedule.id, token);
      setConfirmDelete(null);
      setFeedbackSuccess(`Schedule "${schedule.name}" deleted.`);
      await loadData(page);
    } catch (err) {
      setFeedbackError(
        err instanceof Error ? err.message : "Failed to delete schedule.",
      );
    } finally {
      setActionBusyId(null);
    }
  };

  const handlePreview = async () => {
    setPreviewLoading(true);
    setCreateError(null);
    try {
      const res = await previewCronSchedule(
        cronInput.trim(),
        timezoneInput.trim(),
        5,
        readAuthToken(),
      );
      setPreview(res);
    } catch (err) {
      setPreview(null);
      setCreateError(
        err instanceof Error ? err.message : "Invalid cron expression or timezone.",
      );
    } finally {
      setPreviewLoading(false);
    }
  };

  const handleCreate = async (e: React.FormEvent) => {
    e.preventDefault();
    setCreateError(null);

    const workflowId = Number(workflowIdInput);
    if (!Number.isFinite(workflowId) || workflowId <= 0) {
      setCreateError("Select a valid target workflow.");
      return;
    }
    if (!nameInput.trim()) {
      setCreateError("Schedule name is required.");
      return;
    }
    if (!cronInput.trim()) {
      setCreateError("Cron expression is required.");
      return;
    }
    if (!timezoneInput.trim()) {
      setCreateError("IANA timezone is required.");
      return;
    }
    const pinnedNum =
      versionPolicy === "PINNED_VERSION" ? Number(pinnedVersionInput) : null;
    if (
      versionPolicy === "PINNED_VERSION" &&
      (!pinnedNum || !Number.isInteger(pinnedNum) || pinnedNum < 1)
    ) {
      setCreateError("Pinned version number must be a positive integer.");
      return;
    }

    setCreating(true);
    try {
      const created = await createSchedule(
        {
          workflowId,
          name: nameInput.trim(),
          cronExpression: cronInput.trim(),
          timezone: timezoneInput.trim(),
          enabled: enabledInput,
          versionPolicy,
          pinnedVersionNumber: pinnedNum,
          missedFirePolicy,
          concurrencyPolicy,
        },
        readAuthToken(),
      );
      setCreateOpen(false);
      setNameInput("");
      setPreview(null);
      setFeedbackSuccess(`Created recurring schedule "${created.name}".`);
      await loadData(0);
    } catch (err) {
      setCreateError(
        err instanceof Error ? err.message : "Failed to create schedule.",
      );
    } finally {
      setCreating(false);
    }
  };

  return (
    <div className="space-y-6">
      <PageHeader
        title="Recurring Schedules"
        subtitle="Timezone-aware durable cron schedules backed by distributed PostgreSQL leasing and immutable workflow version policies."
        actions={
          <div className="flex items-center gap-2">
            <Button
              variant="outlined"
              size="small"
              startIcon={<RefreshCw className="h-4 w-4" />}
              onClick={() => void loadData(page)}
              disabled={loading}
            >
              Refresh
            </Button>
            <Button
              variant="contained"
              size="small"
              startIcon={<Plus className="h-4 w-4" />}
              onClick={() => {
                setCreateError(null);
                setPreview(null);
                setCreateOpen(true);
              }}
            >
              New Schedule
            </Button>
          </div>
        }
      />

      {!hasAuthToken && (
        <div className="rounded-lg border border-amber-500/30 bg-amber-500/10 px-4 py-2.5 text-xs text-amber-200">
          No active auth token found in browser storage. Sign in via{" "}
          <Link href="/login" className="underline">
            Login
          </Link>{" "}
          if requests return 401.
        </div>
      )}

      <StatStrip>
        <StatTile label="Total Schedules" value={metrics.total} />
        <StatTile label="Active (Page)" value={metrics.active} />
        <StatTile label="Paused (Page)" value={metrics.paused} />
        <StatTile label="Disabled (Page)" value={metrics.disabled} />
      </StatStrip>

      {feedbackError && (
        <div className="rounded-lg border border-red-500/30 bg-red-500/10 px-4 py-2.5 text-sm text-red-200">
          {feedbackError}
        </div>
      )}
      {feedbackSuccess && (
        <div className="rounded-lg border border-emerald-500/30 bg-emerald-500/10 px-4 py-2.5 text-sm text-emerald-200">
          {feedbackSuccess}
        </div>
      )}

      <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-white/10 bg-white/[0.02] p-3">
        <div className="relative min-w-[240px] flex-1">
          <Search className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-slate-400" />
          <input
            type="text"
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="Search by schedule, workflow, cron, or timezone..."
            className="w-full rounded-lg border border-white/10 bg-black/30 py-2 pl-9 pr-3 text-sm text-slate-100 placeholder:text-slate-500 focus:border-cyan-400/50 focus:outline-none"
          />
        </div>
        <div className="flex items-center gap-2">
          {(["ALL", "ACTIVE", "PAUSED", "DISABLED"] as const).map((status) => (
            <button
              key={status}
              type="button"
              onClick={() => setStatusFilter(status)}
              className={`rounded-lg px-3 py-1.5 text-xs font-medium transition ${
                statusFilter === status
                  ? "bg-cyan-500/20 text-cyan-200 ring-1 ring-cyan-400/40"
                  : "bg-white/5 text-slate-300 hover:bg-white/10"
              }`}
            >
              {status}
            </button>
          ))}
        </div>
      </div>

      {loading ? (
        <LoadingSkeleton rows={5} />
      ) : error ? (
        <ErrorState message={error} onRetry={() => void loadData(page)} />
      ) : filteredSchedules.length === 0 ? (
        <EmptyState
          title="No recurring schedules found"
          description="Create a cron schedule to trigger workflows automatically across distributed orchestrators."
          action={
            <Button
              variant="contained"
              size="small"
              startIcon={<Plus className="h-4 w-4" />}
              onClick={() => {
                setCreateError(null);
                setPreview(null);
                setCreateOpen(true);
              }}
            >
              Create Schedule
            </Button>
          }
        />
      ) : (
        <div className="overflow-x-auto rounded-xl border border-white/10 bg-white/[0.02]">
          <table className="w-full border-collapse text-left text-sm">
            <thead>
              <tr className="border-b border-white/10 text-xs uppercase tracking-wider text-slate-400">
                <th className="px-4 py-3">Schedule</th>
                <th className="px-4 py-3">Workflow</th>
                <th className="px-4 py-3">Cron & Timezone</th>
                <th className="px-4 py-3">Policies</th>
                <th className="px-4 py-3">Next Fire</th>
                <th className="px-4 py-3">Status</th>
                <th className="px-4 py-3 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-white/5">
              {filteredSchedules.map((s) => {
                const badge = getScheduleStatusBadge(s);
                const busy = actionBusyId === s.id;
                return (
                  <tr key={s.id} className="hover:bg-white/[0.03]">
                    <td className="px-4 py-3">
                      <Link
                        href={`/schedules/${s.id}`}
                        className="font-medium text-cyan-300 hover:underline"
                      >
                        {s.name}
                      </Link>
                      <div className="text-xs text-slate-400">
                        #{s.id} · gen {s.scheduleGeneration}
                      </div>
                    </td>
                    <td className="px-4 py-3">
                      <Link
                        href={`/workflows/${s.workflowId}`}
                        className="text-slate-200 hover:text-cyan-300 hover:underline"
                      >
                        {s.workflowName}
                      </Link>
                      <div className="text-xs text-slate-400">
                        Workflow #{s.workflowId}
                      </div>
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-200">
                      <div>{s.cronExpression}</div>
                      <div className="text-slate-400">{s.timezone}</div>
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-300">
                      <div>
                        {s.versionPolicy === "PINNED_VERSION"
                          ? `Pinned v${s.pinnedVersionNumber ?? "?"}`
                          : "Latest Version"}
                      </div>
                      <div className="text-slate-400">
                        {s.missedFirePolicy} · {s.concurrencyPolicy}
                      </div>
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-200">
                      <div className="flex items-center gap-1.5">
                        <Clock className="h-3.5 w-3.5 text-slate-400" />
                        <span>{formatEpochInZone(s.nextFireAt, s.timezone)}</span>
                      </div>
                      {s.lastFireAt && (
                        <div className="text-slate-400">
                          Last: {formatEpochInZone(s.lastFireAt, s.timezone)}
                        </div>
                      )}
                    </td>
                    <td className="px-4 py-3">
                      <StatusBadge status={badge.label} tone={badge.tone} />
                    </td>
                    <td className="px-4 py-3 text-right">
                      <div className="inline-flex items-center gap-1">
                        {s.paused ? (
                          <IconButton
                            size="small"
                            title="Resume schedule"
                            disabled={busy}
                            onClick={() => void handleLifecycle(s, "resume")}
                          >
                            <Play className="h-4 w-4 text-emerald-300" />
                          </IconButton>
                        ) : (
                          <IconButton
                            size="small"
                            title="Pause schedule"
                            disabled={busy}
                            onClick={() => void handleLifecycle(s, "pause")}
                          >
                            <Pause className="h-4 w-4 text-amber-300" />
                          </IconButton>
                        )}
                        <IconButton
                          size="small"
                          title={s.enabled ? "Disable schedule" : "Enable schedule"}
                          disabled={busy}
                          onClick={() =>
                            void handleLifecycle(s, s.enabled ? "disable" : "enable")
                          }
                        >
                          <Power
                            className={`h-4 w-4 ${
                              s.enabled ? "text-cyan-300" : "text-slate-400"
                            }`}
                          />
                        </IconButton>
                        <IconButton
                          size="small"
                          title="Delete schedule"
                          disabled={busy}
                          onClick={() => setConfirmDelete(s)}
                        >
                          <Trash2 className="h-4 w-4 text-red-400" />
                        </IconButton>
                        <Link
                          href={`/schedules/${s.id}`}
                          className="ml-1 inline-flex items-center rounded p-1 text-slate-300 hover:bg-white/10"
                          title="Inspect schedule"
                        >
                          <ArrowRight className="h-4 w-4" />
                        </Link>
                      </div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}

      {totalPages > 1 && (
        <div className="flex items-center justify-between text-xs text-slate-400">
          <span>
            Page {page + 1} of {totalPages} ({totalElements} total)
          </span>
          <div className="flex items-center gap-2">
            <Button
              size="small"
              variant="outlined"
              disabled={page <= 0}
              onClick={() => setPage((p) => Math.max(0, p - 1))}
              startIcon={<ChevronLeft className="h-4 w-4" />}
            >
              Prev
            </Button>
            <Button
              size="small"
              variant="outlined"
              disabled={page + 1 >= totalPages}
              onClick={() => setPage((p) => p + 1)}
              endIcon={<ChevronRight className="h-4 w-4" />}
            >
              Next
            </Button>
          </div>
        </div>
      )}

      <Dialog
        open={createOpen}
        onClose={() => !creating && setCreateOpen(false)}
        maxWidth="sm"
        fullWidth
      >
        <form
          onSubmit={(e) => void handleCreate(e)}
          className="space-y-4 bg-[#0C1628] p-6 text-slate-100"
        >
          <div className="flex items-center justify-between border-b border-white/10 pb-3">
            <div className="flex items-center gap-2">
              <CalendarClock className="h-5 w-5 text-cyan-400" />
              <h2 className="text-lg font-semibold">New Recurring Schedule</h2>
            </div>
            <IconButton
              size="small"
              onClick={() => !creating && setCreateOpen(false)}
            >
              <X className="h-4 w-4 text-slate-300" />
            </IconButton>
          </div>

          {createError && (
            <div className="rounded border border-red-500/40 bg-red-500/10 px-3 py-2 text-xs text-red-200">
              {createError}
            </div>
          )}

          <div className="space-y-3 text-sm">
            <label className="block">
              <span className="mb-1 block text-xs text-slate-300">Workflow</span>
              {workflows.length === 0 ? (
                <div className="rounded-lg border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-xs text-amber-200">
                  No workflows found for this account yet.{" "}
                  <Link href="/designer" className="underline">
                    Create a workflow in Designer
                  </Link>{" "}
                  or{" "}
                  <Link href="/templates" className="underline">
                    start from a template
                  </Link>{" "}
                  first.
                </div>
              ) : (
                <select
                  value={workflowIdInput}
                  onChange={(e) => setWorkflowIdInput(e.target.value)}
                  className="w-full rounded-lg border border-white/15 bg-black/40 px-3 py-2 text-slate-100"
                >
                  {workflows.map((wf) => (
                    <option key={wf.id} value={wf.id}>
                      #{wf.id} — {wf.name}
                    </option>
                  ))}
                </select>
              )}
            </label>

            <label className="block">
              <span className="mb-1 block text-xs text-slate-300">
                Schedule Name
              </span>
              <input
                type="text"
                value={nameInput}
                onChange={(e) => setNameInput(e.target.value)}
                placeholder="e.g. Nightly ETL Sync"
                className="w-full rounded-lg border border-white/15 bg-black/40 px-3 py-2 text-slate-100"
              />
            </label>

            <div>
              <span className="mb-1 block text-xs text-slate-300">
                Cron Expression (5-field Unix or 6-field Spring)
              </span>
              <div className="flex gap-2">
                <input
                  type="text"
                  value={cronInput}
                  onChange={(e) => setCronInput(e.target.value)}
                  placeholder="0 */5 * * * *"
                  className="flex-1 rounded-lg border border-white/15 bg-black/40 px-3 py-2 font-mono text-xs text-slate-100"
                />
                <Button
                  type="button"
                  size="small"
                  variant="outlined"
                  disabled={previewLoading}
                  onClick={() => void handlePreview()}
                >
                  {previewLoading ? "..." : "Preview"}
                </Button>
              </div>
              <div className="mt-1.5 flex flex-wrap gap-1.5">
                {CRON_PRESETS.map((preset) => (
                  <button
                    key={preset.value}
                    type="button"
                    onClick={() => setCronInput(preset.value)}
                    className="rounded bg-white/5 px-2 py-0.5 text-[11px] text-slate-300 hover:bg-white/10"
                  >
                    {preset.label}
                  </button>
                ))}
              </div>
            </div>

            <label className="block">
              <span className="mb-1 block text-xs text-slate-300">
                IANA Timezone
              </span>
              <input
                list="orynx-iana-tz"
                value={timezoneInput}
                onChange={(e) => setTimezoneInput(e.target.value)}
                className="w-full rounded-lg border border-white/15 bg-black/40 px-3 py-2 text-slate-100"
              />
              <datalist id="orynx-iana-tz">
                {timezoneOptions.map((tz) => (
                  <option key={tz} value={tz} />
                ))}
              </datalist>
            </label>

            {preview && (
              <div className="rounded-lg border border-cyan-500/30 bg-cyan-500/10 p-3 text-xs">
                <div className="mb-1 font-medium text-cyan-200">
                  Upcoming Fire Times ({preview.timezone})
                </div>
                <ul className="space-y-0.5 font-mono text-[11px] text-slate-200">
                  {preview.upcomingFireTimes.map((ts) => (
                    <li key={ts}>{formatEpochInZone(ts, preview.timezone)}</li>
                  ))}
                </ul>
              </div>
            )}

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              <label className="block">
                <span className="mb-1 block text-xs text-slate-300">
                  Version Policy
                </span>
                <select
                  value={versionPolicy}
                  onChange={(e) =>
                    setVersionPolicy(e.target.value as ScheduleVersionPolicy)
                  }
                  className="w-full rounded-lg border border-white/15 bg-black/40 px-3 py-2 text-xs text-slate-100"
                >
                  <option value="CURRENT_VERSION_AT_FIRE_TIME">
                    Current version at fire time
                  </option>
                  <option value="PINNED_VERSION">Pinned version</option>
                </select>
              </label>

              {versionPolicy === "PINNED_VERSION" && (
                <label className="block">
                  <span className="mb-1 block text-xs text-slate-300">
                    Pinned Version #
                  </span>
                  <input
                    type="number"
                    min={1}
                    value={pinnedVersionInput}
                    onChange={(e) => setPinnedVersionInput(e.target.value)}
                    className="w-full rounded-lg border border-white/15 bg-black/40 px-3 py-2 text-xs text-slate-100"
                  />
                </label>
              )}

              <label className="block">
                <span className="mb-1 block text-xs text-slate-300">
                  Missed-Fire Policy
                </span>
                <select
                  value={missedFirePolicy}
                  onChange={(e) =>
                    setMissedFirePolicy(e.target.value as MissedFirePolicy)
                  }
                  className="w-full rounded-lg border border-white/15 bg-black/40 px-3 py-2 text-xs text-slate-100"
                >
                  <option value="SKIP">SKIP</option>
                  <option value="CATCH_UP_ONCE">CATCH_UP_ONCE</option>
                  <option value="CATCH_UP_ALL">CATCH_UP_ALL</option>
                </select>
              </label>

              <label className="block">
                <span className="mb-1 block text-xs text-slate-300">
                  Concurrency Policy
                </span>
                <select
                  value={concurrencyPolicy}
                  onChange={(e) =>
                    setConcurrencyPolicy(
                      e.target.value as ScheduleConcurrencyPolicy,
                    )
                  }
                  className="w-full rounded-lg border border-white/15 bg-black/40 px-3 py-2 text-xs text-slate-100"
                >
                  <option value="FORBID_OVERLAPPING">FORBID_OVERLAPPING</option>
                  <option value="SKIP_IF_RUNNING">SKIP_IF_RUNNING</option>
                  <option value="ALLOW">ALLOW</option>
                </select>
              </label>
            </div>

            <label className="flex items-center gap-2 text-xs text-slate-300">
              <input
                type="checkbox"
                checked={enabledInput}
                onChange={(e) => setEnabledInput(e.target.checked)}
              />
              Enable schedule immediately
            </label>
          </div>

          <div className="flex justify-end gap-2 border-t border-white/10 pt-3">
            <Button
              type="button"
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
              disabled={creating || workflows.length === 0}
            >
              {creating ? "Creating..." : "Create Schedule"}
            </Button>
          </div>
        </form>
      </Dialog>

      <Dialog
        open={Boolean(confirmDelete)}
        onClose={() => setConfirmDelete(null)}
        maxWidth="xs"
        fullWidth
      >
        {confirmDelete && (
          <div className="space-y-4 bg-[#0C1628] p-5 text-slate-100">
            <h3 className="text-base font-semibold">Delete Schedule?</h3>
            <p className="text-sm text-slate-300">
              Delete recurring schedule <strong>{confirmDelete.name}</strong>?
              Existing workflow executions remain intact.
            </p>
            <div className="flex justify-end gap-2">
              <Button
                size="small"
                variant="outlined"
                onClick={() => setConfirmDelete(null)}
              >
                Cancel
              </Button>
              <Button
                size="small"
                variant="contained"
                color="error"
                disabled={actionBusyId === confirmDelete.id}
                onClick={() => void handleDelete(confirmDelete)}
              >
                {actionBusyId === confirmDelete.id ? "Deleting..." : "Delete"}
              </Button>
            </div>
          </div>
        )}
      </Dialog>
    </div>
  );
}
