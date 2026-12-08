"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { useCallback, useEffect, useRef, useState } from "react";
import {
  ArrowLeft,
  CalendarClock,
  Edit3,
  ExternalLink,
  Pause,
  Play,
  Power,
  RefreshCw,
  Trash2,
} from "lucide-react";

import AppShell from "@/components/shell/AppShell";
import { getActiveAuthToken, getStoredAuthToken } from "@/lib/auth/session";
import { PageHeader } from "@/components/ui/PageHeader";
import { StatStrip, StatTile } from "@/components/ui/StatTile";
import { ErrorState, LoadingSkeleton } from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  deleteSchedule,
  getScheduleById,
  getScheduleExecutionsPage,
  getScheduleNextFire,
  triggerScheduleLifecycle,
  updateSchedule,
} from "@/services/api";
import type {
  MissedFirePolicy,
  NextFirePreview,
  ScheduleConcurrencyPolicy,
  ScheduleExecution,
  ScheduleLifecycleAction,
  ScheduleVersionPolicy,
  WorkflowSchedule,
} from "@/types/workflow";
import { parseWorkflowIdParam } from "@/utils/workflowDetailHelpers";

function readAuthToken(): string | undefined {
  return getActiveAuthToken(getStoredAuthToken()) ?? undefined;
}

function formatEpochInZone(
  epochMs: number | null | undefined,
  tz: string,
): string {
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

function getDispatchTone(
  status: ScheduleExecution["dispatchStatus"],
): "success" | "warning" | "error" | "neutral" {
  switch (status) {
    case "DISPATCHED":
      return "success";
    case "FAILED":
      return "error";
    case "SKIPPED_CONCURRENCY":
    case "SKIPPED_MISSED":
      return "warning";
    case "CLAIMED":
    default:
      return "neutral";
  }
}

export default function ScheduleDetailView({
  rawScheduleId,
}: {
  rawScheduleId: string;
}) {
  const router = useRouter();
  const scheduleId = parseWorkflowIdParam(rawScheduleId);

  const [schedule, setSchedule] = useState<WorkflowSchedule | null>(null);
  const [nextFire, setNextFire] = useState<NextFirePreview | null>(null);
  const [executions, setExecutions] = useState<ScheduleExecution[]>([]);
  const [execPage, setExecPage] = useState(0);
  const [execTotalPages, setExecTotalPages] = useState(0);
  const [execTotalElements, setExecTotalElements] = useState(0);

  const [loading, setLoading] = useState(scheduleId !== null);
  const [error, setError] = useState<string | null>(null);
  const [execError, setExecError] = useState<string | null>(null);
  const [actionBusy, setActionBusy] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const [actionSuccess, setActionSuccess] = useState<string | null>(null);

  const [editOpen, setEditOpen] = useState(false);
  const [editName, setEditName] = useState("");
  const [editCron, setEditCron] = useState("");
  const [editTimezone, setEditTimezone] = useState("");
  const [editVersionPolicy, setEditVersionPolicy] =
    useState<ScheduleVersionPolicy>("CURRENT_VERSION_AT_FIRE_TIME");
  const [editPinnedVersion, setEditPinnedVersion] = useState("1");
  const [editMissedPolicy, setEditMissedPolicy] =
    useState<MissedFirePolicy>("SKIP");
  const [editConcurrencyPolicy, setEditConcurrencyPolicy] =
    useState<ScheduleConcurrencyPolicy>("FORBID_OVERLAPPING");
  const [editError, setEditError] = useState<string | null>(null);
  const [confirmDeleteOpen, setConfirmDeleteOpen] = useState(false);

  const isMountedRef = useRef(true);
  const genRef = useRef(0);
  useEffect(() => {
    isMountedRef.current = true;
    return () => {
      isMountedRef.current = false;
    };
  }, []);

  const loadData = useCallback(async () => {
    if (scheduleId === null) return;
    const token = readAuthToken();
    if (!token) {
      setLoading(false);
      return;
    }
    const gen = ++genRef.current;
    setLoading(true);
    setError(null);

    const [schedRes, previewRes, execRes] = await Promise.allSettled([
      getScheduleById(scheduleId, token),
      getScheduleNextFire(scheduleId, 5, token),
      getScheduleExecutionsPage(scheduleId, token, execPage, 20),
    ]);

    if (!isMountedRef.current || genRef.current !== gen) return;

    if (schedRes.status === "fulfilled") {
      setSchedule(schedRes.value);
    } else {
      setError(
        schedRes.reason instanceof Error
          ? schedRes.reason.message
          : "Failed to load schedule.",
      );
    }

    if (previewRes.status === "fulfilled") {
      setNextFire(previewRes.value);
    }

    if (execRes.status === "fulfilled") {
      setExecutions(execRes.value.content);
      setExecTotalPages(execRes.value.totalPages ?? 1);
      setExecTotalElements(
        execRes.value.totalElements ?? execRes.value.content.length,
      );
      setExecError(null);
    } else {
      setExecError(
        execRes.reason instanceof Error
          ? execRes.reason.message
          : "Failed to load schedule execution history.",
      );
    }

    setLoading(false);
  }, [scheduleId, execPage]);

  useEffect(() => {
    if (scheduleId === null) return;
    const token = readAuthToken();
    if (!token) {
      const idleTimer = window.setTimeout(() => {
        setLoading(false);
      }, 0);
      return () => window.clearTimeout(idleTimer);
    }
    const gen = ++genRef.current;

    Promise.allSettled([
      getScheduleById(scheduleId, token),
      getScheduleNextFire(scheduleId, 5, token),
      getScheduleExecutionsPage(scheduleId, token, execPage, 20),
    ])
      .then(([schedRes, previewRes, execRes]) => {
        if (!isMountedRef.current || genRef.current !== gen) return;
        if (schedRes.status === "fulfilled") {
          setSchedule(schedRes.value);
          setError(null);
        } else {
          setError(
            schedRes.reason instanceof Error
              ? schedRes.reason.message
              : "Failed to load schedule.",
          );
        }
        if (previewRes.status === "fulfilled") {
          setNextFire(previewRes.value);
        }
        if (execRes.status === "fulfilled") {
          setExecutions(execRes.value.content);
          setExecTotalPages(execRes.value.totalPages ?? 1);
          setExecTotalElements(
            execRes.value.totalElements ?? execRes.value.content.length,
          );
          setExecError(null);
        } else {
          setExecError(
            execRes.reason instanceof Error
              ? execRes.reason.message
              : "Failed to load schedule execution history.",
          );
        }
      })
      .finally(() => {
        if (isMountedRef.current && genRef.current === gen) {
          setLoading(false);
        }
      });
  }, [scheduleId, execPage]);

  const handleLifecycle = async (action: ScheduleLifecycleAction) => {
    if (!schedule) return;
    setActionBusy(true);
    setActionError(null);
    setActionSuccess(null);
    try {
      const updated = await triggerScheduleLifecycle(
        schedule.id,
        action,
        readAuthToken(),
      );
      setSchedule(updated);
      setActionSuccess(`Schedule ${action}d.`);
      try {
        const previewRes = await getScheduleNextFire(
          schedule.id,
          5,
          readAuthToken(),
        );
        setNextFire(previewRes);
      } catch {
        // Non-fatal: lifecycle mutation already succeeded
      }
    } catch (err) {
      setActionError(
        err instanceof Error ? err.message : `Failed to ${action} schedule.`,
      );
    } finally {
      setActionBusy(false);
    }
  };

  const openEditModal = () => {
    if (!schedule) return;
    setEditName(schedule.name);
    setEditCron(schedule.cronExpression);
    setEditTimezone(schedule.timezone);
    setEditVersionPolicy(schedule.versionPolicy);
    setEditPinnedVersion(String(schedule.pinnedVersionNumber ?? 1));
    setEditMissedPolicy(schedule.missedFirePolicy);
    setEditConcurrencyPolicy(schedule.concurrencyPolicy);
    setEditError(null);
    setEditOpen(true);
  };

  const handleSaveEdit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!schedule) return;
    setEditError(null);
    const pinnedNum =
      editVersionPolicy === "PINNED_VERSION" ? Number(editPinnedVersion) : null;
    if (
      editVersionPolicy === "PINNED_VERSION" &&
      (!pinnedNum || !Number.isInteger(pinnedNum) || pinnedNum < 1)
    ) {
      setEditError("Pinned version number must be a positive integer.");
      return;
    }

    setActionBusy(true);
    try {
      const updated = await updateSchedule(
        schedule.id,
        {
          name: editName.trim(),
          cronExpression: editCron.trim(),
          timezone: editTimezone.trim(),
          versionPolicy: editVersionPolicy,
          pinnedVersionNumber: pinnedNum,
          missedFirePolicy: editMissedPolicy,
          concurrencyPolicy: editConcurrencyPolicy,
          expectedVersion: schedule.version,
        },
        readAuthToken(),
      );
      setSchedule(updated);
      setEditOpen(false);
      setActionSuccess("Schedule configuration updated.");
      try {
        const previewRes = await getScheduleNextFire(
          schedule.id,
          5,
          readAuthToken(),
        );
        setNextFire(previewRes);
      } catch {
        // Non-fatal: schedule update already succeeded
      }
    } catch (err) {
      const status = (err as { status?: number })?.status;
      if (status === 409) {
        try {
          const fresh = await getScheduleById(schedule.id, readAuthToken());
          setSchedule(fresh);
        } catch {
          // Ignore secondary refresh error
        }
        setEditError(
          "Schedule was modified concurrently. Version refreshed — please review and submit again.",
        );
      } else {
        setEditError(
          err instanceof Error ? err.message : "Failed to update schedule.",
        );
      }
    } finally {
      setActionBusy(false);
    }
  };

  const handleDelete = async () => {
    if (!schedule) return;
    setActionBusy(true);
    try {
      await deleteSchedule(schedule.id, readAuthToken());
      router.push("/schedules");
    } catch (err) {
      setActionError(
        err instanceof Error ? err.message : "Failed to delete schedule.",
      );
      setConfirmDeleteOpen(false);
    } finally {
      setActionBusy(false);
    }
  };

  const statusText = !schedule
    ? "UNKNOWN"
    : !schedule.enabled
      ? "DISABLED"
      : schedule.paused
        ? "PAUSED"
        : "ACTIVE";

  return (
    <AppShell>
      <div className="space-y-6">
        <div className="flex items-center gap-3">
          <Link
            href="/schedules"
            className="inline-flex items-center gap-1.5 text-xs text-slate-400 hover:text-slate-200"
          >
            <ArrowLeft className="h-3.5 w-3.5" />
            Back to Schedules
          </Link>
        </div>

        {scheduleId === null ? (
          <ErrorState message="Invalid schedule ID." />
        ) : loading ? (
          <LoadingSkeleton rows={6} />
        ) : error || !schedule ? (
          <ErrorState
            message={error ?? "Schedule not found."}
            onRetry={() => void loadData()}
          />
        ) : (
          <>
            <PageHeader
              title={schedule.name}
              subtitle={`Schedule #${schedule.id} · Workflow #${schedule.workflowId} (${schedule.workflowName})`}
              actions={
                <div className="flex flex-wrap items-center gap-2">
                  <Button
                    size="small"
                    variant="outlined"
                    startIcon={<RefreshCw className="h-4 w-4" />}
                    onClick={() => void loadData()}
                    disabled={actionBusy}
                  >
                    Refresh
                  </Button>
                  <Button
                    size="small"
                    variant="outlined"
                    startIcon={<Edit3 className="h-4 w-4" />}
                    onClick={openEditModal}
                    disabled={actionBusy}
                  >
                    Edit
                  </Button>
                  {schedule.paused ? (
                    <Button
                      size="small"
                      variant="contained"
                      color="success"
                      startIcon={<Play className="h-4 w-4" />}
                      onClick={() => void handleLifecycle("resume")}
                      disabled={actionBusy}
                    >
                      Resume
                    </Button>
                  ) : (
                    <Button
                      size="small"
                      variant="outlined"
                      color="warning"
                      startIcon={<Pause className="h-4 w-4" />}
                      onClick={() => void handleLifecycle("pause")}
                      disabled={actionBusy}
                    >
                      Pause
                    </Button>
                  )}
                  <Button
                    size="small"
                    variant="outlined"
                    startIcon={<Power className="h-4 w-4" />}
                    onClick={() =>
                      void handleLifecycle(
                        schedule.enabled ? "disable" : "enable",
                      )
                    }
                    disabled={actionBusy}
                  >
                    {schedule.enabled ? "Disable" : "Enable"}
                  </Button>
                  <Button
                    size="small"
                    variant="outlined"
                    color="error"
                    startIcon={<Trash2 className="h-4 w-4" />}
                    onClick={() => setConfirmDeleteOpen(true)}
                    disabled={actionBusy}
                  >
                    Delete
                  </Button>
                </div>
              }
            />

            {actionError && (
              <div className="rounded-lg border border-red-500/30 bg-red-500/10 px-4 py-2.5 text-sm text-red-200">
                {actionError}
              </div>
            )}
            {actionSuccess && (
              <div className="rounded-lg border border-emerald-500/30 bg-emerald-500/10 px-4 py-2.5 text-sm text-emerald-200">
                {actionSuccess}
              </div>
            )}

            <StatStrip>
              <StatTile label="Status" value={statusText} />
              <StatTile
                label="Next Fire"
                value={formatEpochInZone(schedule.nextFireAt, schedule.timezone)}
              />
              <StatTile
                label="Last Fire"
                value={formatEpochInZone(schedule.lastFireAt, schedule.timezone)}
              />
              <StatTile
                label="Generation / Version"
                value={`gen ${schedule.scheduleGeneration} · v${schedule.version}`}
              />
            </StatStrip>

            <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
              <div className="rounded-xl border border-white/10 bg-white/[0.02] p-4">
                <h3 className="mb-3 flex items-center gap-2 text-sm font-semibold text-slate-200">
                  <CalendarClock className="h-4 w-4 text-cyan-400" />
                  Schedule Configuration
                </h3>
                <dl className="grid grid-cols-2 gap-y-2 text-xs">
                  <dt className="text-slate-400">Target Workflow</dt>
                  <dd>
                    <Link
                      href={`/workflows/${schedule.workflowId}`}
                      className="inline-flex items-center gap-1 text-cyan-300 hover:underline"
                    >
                      {schedule.workflowName} (#{schedule.workflowId})
                      <ExternalLink className="h-3 w-3" />
                    </Link>
                  </dd>
                  <dt className="text-slate-400">Cron Expression</dt>
                  <dd className="font-mono text-slate-200">
                    {schedule.cronExpression}
                  </dd>
                  <dt className="text-slate-400">IANA Timezone</dt>
                  <dd className="text-slate-200">{schedule.timezone}</dd>
                  <dt className="text-slate-400">Version Policy</dt>
                  <dd className="text-slate-200">
                    {schedule.versionPolicy === "PINNED_VERSION"
                      ? `PINNED_VERSION (v${schedule.pinnedVersionNumber ?? "?"})`
                      : "CURRENT_VERSION_AT_FIRE_TIME"}
                  </dd>
                  <dt className="text-slate-400">Missed-Fire Policy</dt>
                  <dd className="text-slate-200">{schedule.missedFirePolicy}</dd>
                  <dt className="text-slate-400">Concurrency Policy</dt>
                  <dd className="text-slate-200">{schedule.concurrencyPolicy}</dd>
                </dl>
              </div>

              <div className="rounded-xl border border-white/10 bg-white/[0.02] p-4">
                <h3 className="mb-3 text-sm font-semibold text-slate-200">
                  Upcoming Fire Times ({schedule.timezone})
                </h3>
                {nextFire && nextFire.upcomingFireTimes.length > 0 ? (
                  <ul className="space-y-1.5 font-mono text-xs text-slate-200">
                    {nextFire.upcomingFireTimes.map((ts, idx) => (
                      <li key={ts} className="flex items-center justify-between">
                        <span className="text-slate-400">#{idx + 1}</span>
                        <span>{formatEpochInZone(ts, schedule.timezone)}</span>
                      </li>
                    ))}
                  </ul>
                ) : (
                  <p className="text-xs text-slate-400">
                    No upcoming fire times (schedule may be paused or disabled).
                  </p>
                )}
              </div>
            </div>

            <div className="rounded-xl border border-white/10 bg-white/[0.02] p-4">
              <div className="mb-3 flex items-center justify-between">
                <h3 className="text-sm font-semibold text-slate-200">
                  Schedule Dispatch History ({execTotalElements})
                </h3>
              </div>

              {execError ? (
                <div className="rounded-lg border border-red-500/30 bg-red-500/10 px-3 py-2 text-xs text-red-200">
                  {execError}
                </div>
              ) : executions.length === 0 ? (
                <p className="text-xs text-slate-400">
                  No scheduled dispatches recorded yet.
                </p>
              ) : (
                <div className="overflow-x-auto">
                  <table className="w-full border-collapse text-left text-xs">
                    <thead>
                      <tr className="border-b border-white/10 uppercase tracking-wider text-slate-400">
                        <th className="py-2 pr-3">Scheduled Fire</th>
                        <th className="py-2 pr-3">Actual Dispatch</th>
                        <th className="py-2 pr-3">Lateness</th>
                        <th className="py-2 pr-3">Status</th>
                        <th className="py-2 pr-3">Version</th>
                        <th className="py-2 pr-3">Execution</th>
                        <th className="py-2">Notes</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-white/5">
                      {executions.map((ex) => (
                        <tr key={ex.id}>
                          <td className="py-2 pr-3 text-slate-200">
                            {formatEpochInZone(
                              ex.scheduledFireAt,
                              schedule.timezone,
                            )}
                          </td>
                          <td className="py-2 pr-3 text-slate-300">
                            {formatEpochInZone(
                              ex.actualDispatchAt,
                              schedule.timezone,
                            )}
                          </td>
                          <td className="py-2 pr-3 font-mono text-slate-300">
                            {ex.schedulerLatenessMs !== null
                              ? `${ex.schedulerLatenessMs} ms`
                              : "—"}
                          </td>
                          <td className="py-2 pr-3">
                            <StatusBadge
                              status={ex.dispatchStatus}
                              tone={getDispatchTone(ex.dispatchStatus)}
                            />
                          </td>
                          <td className="py-2 pr-3 text-slate-300">
                            {ex.resolvedVersionNumber !== null
                              ? `v${ex.resolvedVersionNumber}`
                              : "—"}
                          </td>
                          <td className="py-2 pr-3">
                            {ex.executionId ? (
                              <Link
                                href={`/workflows/${ex.workflowId}?executionId=${ex.executionId}`}
                                className="text-cyan-300 hover:underline"
                              >
                                Exec #{ex.executionId}
                              </Link>
                            ) : (
                              "—"
                            )}
                          </td>
                          <td className="py-2 text-slate-400">
                            {ex.missedFireHandled ? "[Catch-up] " : ""}
                            {ex.failureReason ?? "—"}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}

              {execTotalPages > 1 && (
                <div className="mt-3 flex items-center justify-end gap-2">
                  <Button
                    size="small"
                    variant="outlined"
                    disabled={execPage <= 0}
                    onClick={() => setExecPage((p) => Math.max(0, p - 1))}
                  >
                    Prev
                  </Button>
                  <span className="text-xs text-slate-400">
                    Page {execPage + 1} / {execTotalPages}
                  </span>
                  <Button
                    size="small"
                    variant="outlined"
                    disabled={execPage + 1 >= execTotalPages}
                    onClick={() => setExecPage((p) => p + 1)}
                  >
                    Next
                  </Button>
                </div>
              )}
            </div>
          </>
        )}

        <Dialog
          open={editOpen}
          onClose={() => !actionBusy && setEditOpen(false)}
          maxWidth="sm"
          fullWidth
        >
          <form
            onSubmit={(e) => void handleSaveEdit(e)}
            className="space-y-4 bg-[#0C1628] p-6 text-slate-100"
          >
            <h3 className="text-base font-semibold">Edit Schedule</h3>
            {editError && (
              <div className="rounded border border-red-500/40 bg-red-500/10 px-3 py-2 text-xs text-red-200">
                {editError}
              </div>
            )}
            <div className="space-y-3 text-xs">
              <label className="block">
                <span className="mb-1 block text-slate-300">Name</span>
                <input
                  type="text"
                  value={editName}
                  onChange={(e) => setEditName(e.target.value)}
                  className="w-full rounded border border-white/15 bg-black/40 px-3 py-2 text-slate-100"
                />
              </label>
              <label className="block">
                <span className="mb-1 block text-slate-300">Cron Expression</span>
                <input
                  type="text"
                  value={editCron}
                  onChange={(e) => setEditCron(e.target.value)}
                  className="w-full rounded border border-white/15 bg-black/40 px-3 py-2 font-mono text-slate-100"
                />
              </label>
              <label className="block">
                <span className="mb-1 block text-slate-300">IANA Timezone</span>
                <input
                  type="text"
                  value={editTimezone}
                  onChange={(e) => setEditTimezone(e.target.value)}
                  className="w-full rounded border border-white/15 bg-black/40 px-3 py-2 text-slate-100"
                />
              </label>
              <div className="grid grid-cols-2 gap-3">
                <label className="block">
                  <span className="mb-1 block text-slate-300">Version Policy</span>
                  <select
                    value={editVersionPolicy}
                    onChange={(e) =>
                      setEditVersionPolicy(
                        e.target.value as ScheduleVersionPolicy,
                      )
                    }
                    className="w-full rounded border border-white/15 bg-black/40 px-3 py-2 text-slate-100"
                  >
                    <option value="CURRENT_VERSION_AT_FIRE_TIME">
                      Current version
                    </option>
                    <option value="PINNED_VERSION">Pinned version</option>
                  </select>
                </label>
                {editVersionPolicy === "PINNED_VERSION" && (
                  <label className="block">
                    <span className="mb-1 block text-slate-300">
                      Pinned Version #
                    </span>
                    <input
                      type="number"
                      min={1}
                      value={editPinnedVersion}
                      onChange={(e) => setEditPinnedVersion(e.target.value)}
                      className="w-full rounded border border-white/15 bg-black/40 px-3 py-2 text-slate-100"
                    />
                  </label>
                )}
                <label className="block">
                  <span className="mb-1 block text-slate-300">
                    Missed-Fire Policy
                  </span>
                  <select
                    value={editMissedPolicy}
                    onChange={(e) =>
                      setEditMissedPolicy(e.target.value as MissedFirePolicy)
                    }
                    className="w-full rounded border border-white/15 bg-black/40 px-3 py-2 text-slate-100"
                  >
                    <option value="SKIP">SKIP</option>
                    <option value="CATCH_UP_ONCE">CATCH_UP_ONCE</option>
                    <option value="CATCH_UP_ALL">CATCH_UP_ALL</option>
                  </select>
                </label>
                <label className="block">
                  <span className="mb-1 block text-slate-300">
                    Concurrency Policy
                  </span>
                  <select
                    value={editConcurrencyPolicy}
                    onChange={(e) =>
                      setEditConcurrencyPolicy(
                        e.target.value as ScheduleConcurrencyPolicy,
                      )
                    }
                    className="w-full rounded border border-white/15 bg-black/40 px-3 py-2 text-slate-100"
                  >
                    <option value="FORBID_OVERLAPPING">
                      FORBID_OVERLAPPING
                    </option>
                    <option value="SKIP_IF_RUNNING">SKIP_IF_RUNNING</option>
                    <option value="ALLOW">ALLOW</option>
                  </select>
                </label>
              </div>
            </div>
            <div className="flex justify-end gap-2">
              <Button
                size="small"
                variant="outlined"
                onClick={() => setEditOpen(false)}
              >
                Cancel
              </Button>
              <Button
                size="small"
                type="submit"
                variant="contained"
                disabled={actionBusy}
              >
                Save Changes
              </Button>
            </div>
          </form>
        </Dialog>

        <Dialog
          open={confirmDeleteOpen}
          onClose={() => setConfirmDeleteOpen(false)}
          maxWidth="xs"
          fullWidth
        >
          <div className="space-y-4 bg-[#0C1628] p-5 text-slate-100">
            <h3 className="text-base font-semibold">Delete Schedule?</h3>
            <p className="text-sm text-slate-300">
              Delete this recurring schedule permanently?
            </p>
            <div className="flex justify-end gap-2">
              <Button
                size="small"
                variant="outlined"
                onClick={() => setConfirmDeleteOpen(false)}
              >
                Cancel
              </Button>
              <Button
                size="small"
                variant="contained"
                color="error"
                disabled={actionBusy}
                onClick={() => void handleDelete()}
              >
                Delete
              </Button>
            </div>
          </div>
        </Dialog>
      </div>
    </AppShell>
  );
}
