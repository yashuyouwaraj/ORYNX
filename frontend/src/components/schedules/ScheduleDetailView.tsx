"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import Link from "next/link";
import { useCallback, useEffect, useRef, useState } from "react";
import {
  ArrowLeft,
  CalendarClock,
  ExternalLink,
  Pause,
  Play,
  RefreshCw,
  RotateCcw,
  Square,
  X,
} from "lucide-react";

import AppShell from "@/components/shell/AppShell";
import ExecutionHistoryPanel from "@/components/workflow-detail/ExecutionHistoryPanel";
import { PageHeader } from "@/components/ui/PageHeader";
import { StatStrip, StatTile } from "@/components/ui/StatTile";
import {
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  getWorkflowById,
  getWorkflowExecutionsPage,
  getWorkflowTasks,
  triggerWorkflowAction,
} from "@/services/api";
import type { WorkflowTaskNode } from "@/types/graph";
import type {
  Workflow,
  WorkflowExecution,
  WorkflowLifecycleAction,
} from "@/types/workflow";
import {
  getActionConfirmationSpec,
  getOperationalLifecycleActions,
} from "@/utils/operationalControlHelpers";
import {
  formatDurationMs,
  formatEpochTimestamp,
  parseWorkflowIdParam,
} from "@/utils/workflowDetailHelpers";
import {
  formatScheduledAtDisplay,
  getBrowserTimeZone,
  getScheduleTimingState,
} from "@/utils/schedulingHelpers";

function readAuthToken(): string | undefined {
  if (typeof window === "undefined") return undefined;
  return (
    localStorage.getItem("orynx_token") ??
    localStorage.getItem("token") ??
    undefined
  );
}

export interface ScheduleDetailViewProps {
  rawScheduleId: string;
}

export default function ScheduleDetailView({
  rawScheduleId,
}: ScheduleDetailViewProps) {
  const scheduleId = parseWorkflowIdParam(rawScheduleId);

  const [workflow, setWorkflow] = useState<Workflow | null>(null);
  const [tasks, setTasks] = useState<WorkflowTaskNode[]>([]);
  const [executions, setExecutions] = useState<WorkflowExecution[]>([]);
  const [execTotalElements, setExecTotalElements] = useState(0);
  const [execPage, setExecPage] = useState(0);
  const [execTotalPages, setExecTotalPages] = useState(1);
  const [selectedExecId, setSelectedExecId] = useState<number | null>(null);

  const [loading, setLoading] = useState(scheduleId !== null);
  const [error, setError] = useState<string | null>(null);
  const [execError, setExecError] = useState<string | null>(null);

  const [actionInFlight, setActionInFlight] =
    useState<WorkflowLifecycleAction | null>(null);
  const [pendingConfirm, setPendingConfirm] =
    useState<WorkflowLifecycleAction | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [actionSuccess, setActionSuccess] = useState<string | null>(null);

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
    const gen = ++genRef.current;
    const token = readAuthToken();
    setLoading(true);
    setError(null);
    setExecError(null);

    const [wfRes, tasksRes, execRes] = await Promise.allSettled([
      getWorkflowById(scheduleId, token),
      getWorkflowTasks(scheduleId, token),
      getWorkflowExecutionsPage(scheduleId, token, execPage, 20),
    ]);

    if (!isMountedRef.current || genRef.current !== gen) return;

    if (wfRes.status === "fulfilled") {
      setWorkflow(wfRes.value);
    } else {
      setError(
        wfRes.reason instanceof Error
          ? wfRes.reason.message
          : "Failed to load schedule details.",
      );
    }

    if (tasksRes.status === "fulfilled") {
      setTasks(tasksRes.value);
    }

    if (execRes.status === "fulfilled") {
      setExecutions(execRes.value.content);
      setExecTotalPages(execRes.value.totalPages ?? 1);
      setExecTotalElements(
        execRes.value.totalElements ?? execRes.value.content.length,
      );
    } else {
      setExecError(
        execRes.reason instanceof Error
          ? execRes.reason.message
          : "Failed to load execution history.",
      );
    }

    setLoading(false);
  }, [scheduleId, execPage]);

  useEffect(() => {
    if (scheduleId === null) return;
    const gen = ++genRef.current;
    const token = readAuthToken();

    Promise.allSettled([
      getWorkflowById(scheduleId, token),
      getWorkflowTasks(scheduleId, token),
      getWorkflowExecutionsPage(scheduleId, token, execPage, 20),
    ])
      .then(([wfRes, tasksRes, execRes]) => {
        if (!isMountedRef.current || genRef.current !== gen) return;

        if (wfRes.status === "fulfilled") {
          setWorkflow(wfRes.value);
          setError(null);
        } else {
          setError(
            wfRes.reason instanceof Error
              ? wfRes.reason.message
              : "Failed to load schedule details.",
          );
        }

        if (tasksRes.status === "fulfilled") {
          setTasks(tasksRes.value);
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
              : "Failed to load execution history.",
          );
        }
      })
      .finally(() => {
        if (isMountedRef.current && genRef.current === gen) {
          setLoading(false);
        }
      });
  }, [scheduleId, execPage]);

  const handleLifecycleAction = async (action: WorkflowLifecycleAction) => {
    if (scheduleId === null || actionInFlight || !workflow) return;
    const token = readAuthToken();
    if (!token) {
      setActionError("Authentication required to control scheduled workflow.");
      return;
    }
    const actionGen = ++genRef.current;
    setActionInFlight(action);
    setActionError(null);
    setActionSuccess(null);
    try {
      const updated = await triggerWorkflowAction(scheduleId, action, token);
      if (!isMountedRef.current || genRef.current !== actionGen) return;
      setWorkflow(updated);
      setActionSuccess(
        `Action '${action}' succeeded. Schedule #${updated.id} is now ${updated.status}.`,
      );
      void loadData();
    } catch (err) {
      if (!isMountedRef.current) return;
      setActionError(
        err instanceof Error ? err.message : `Failed to ${action} schedule.`,
      );
    } finally {
      if (isMountedRef.current) setActionInFlight(null);
    }
  };

  if (scheduleId === null) {
    return (
      <AppShell>
        <div className="space-y-4">
          <PageHeader
            title="Invalid Schedule Identifier"
            subtitle="Schedule IDs must be positive integers."
            breadcrumbs={[
              { label: "Schedules", href: "/schedules" },
              { label: "Invalid ID" },
            ]}
            actions={
              <Button
                component={Link}
                href="/schedules"
                variant="outlined"
                startIcon={<ArrowLeft className="h-3.5 w-3.5" />}
              >
                Back to Schedules
              </Button>
            }
          />
          <ErrorState
            title="Invalid schedule route"
            message={`'${rawScheduleId}' is not a valid schedule identifier.`}
          />
        </div>
      </AppShell>
    );
  }

  const timing = workflow ? getScheduleTimingState(workflow) : null;
  const actions = getOperationalLifecycleActions(workflow?.status);
  const confirmSpec =
    pendingConfirm === "start"
      ? {
          requiresConfirm: true,
          title: `Trigger Scheduled Workflow #${scheduleId} Now?`,
          description: `Starts ${workflow?.name ?? `Workflow #${scheduleId}`} immediately instead of waiting for ${formatScheduledAtDisplay(workflow?.scheduledAt)}.`,
          confirmLabel: "Confirm Trigger",
          tone: "warning" as const,
        }
      : pendingConfirm
        ? getActionConfirmationSpec(pendingConfirm, workflow?.name, scheduleId)
        : null;

  return (
    <AppShell>
      <div className="space-y-5">
        <PageHeader
          title={workflow ? workflow.name : `Schedule #${scheduleId}`}
          subtitle={
            workflow?.goal ??
            "Inspect schedule timing, associated workflow configuration, and execution history."
          }
          breadcrumbs={[
            { label: "OrynX", href: "/" },
            { label: "Schedules", href: "/schedules" },
            { label: `Schedule #${scheduleId}` },
          ]}
          actions={
            <div className="flex flex-wrap items-center gap-2">
              {workflow && <StatusBadge status={workflow.status} size="md" />}
              {timing && (
                <StatusBadge status={timing.label} tone={timing.tone} size="md" />
              )}

              {actions.immediate.map((action) => (
                <Button
                  key={action}
                  variant={action === "start" || action === "resume" ? "contained" : "outlined"}
                  size="small"
                  disabled={actionInFlight !== null}
                  onClick={() => {
                    if (action === "start" || action === "retry") {
                      setPendingConfirm(action);
                    } else {
                      void handleLifecycleAction(action);
                    }
                  }}
                  startIcon={
                    action === "pause" ? (
                      <Pause className="h-3.5 w-3.5" />
                    ) : action === "retry" ? (
                      <RotateCcw className="h-3.5 w-3.5" />
                    ) : (
                      <Play className="h-3.5 w-3.5" />
                    )
                  }
                >
                  {action === "start"
                    ? "Trigger Now"
                    : action.charAt(0).toUpperCase() + action.slice(1)}
                </Button>
              ))}

              {actions.confirmRequired.map((action) => (
                <Button
                  key={action}
                  variant="outlined"
                  color="error"
                  size="small"
                  disabled={actionInFlight !== null}
                  onClick={() => setPendingConfirm(action)}
                  startIcon={<Square className="h-3.5 w-3.5" />}
                >
                  Cancel
                </Button>
              ))}

              <Button
                variant="outlined"
                size="small"
                disabled={actionInFlight !== null}
                onClick={() => void loadData()}
                startIcon={<RefreshCw className="h-3.5 w-3.5" />}
              >
                Refresh
              </Button>

              <Button
                component={Link}
                href={`/workflows/${scheduleId}`}
                variant="outlined"
                size="small"
                endIcon={<ExternalLink className="h-3.5 w-3.5" />}
              >
                Workflow Detail
              </Button>
            </div>
          }
        />

        {error && (
          <ErrorState
            compact
            title="Unable to load schedule"
            message={error}
            onRetry={() => void loadData()}
          />
        )}

        {actionError && (
          <ErrorState
            compact
            title="Schedule action failed"
            message={actionError}
          />
        )}

        {actionSuccess && (
          <div
            role="status"
            className="flex items-center justify-between gap-2 rounded-lg border border-[#3D9970]/40 bg-[#3D9970]/12 px-3.5 py-2 text-xs text-[#5CC293]"
          >
            <span>{actionSuccess}</span>
            <button
              type="button"
              onClick={() => setActionSuccess(null)}
              aria-label="Dismiss status message"
              className="rounded p-0.5 text-[#5CC293] hover:bg-[#3D9970]/20"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        )}

        {loading && !workflow ? (
          <LoadingSkeleton rows={2} height={60} />
        ) : (
          <>
            <StatStrip>
              <StatTile
                label="Schedule ID"
                value={`#${scheduleId}`}
                meta={workflow?.scheduled ? "One-time" : "On-demand"}
              />
              <StatTile
                label="Scheduled For"
                value={timing ? timing.relativeText : "-"}
                meta={formatScheduledAtDisplay(workflow?.scheduledAt)}
                tone="info"
              />
              <StatTile label="Task Nodes" value={tasks.length} />
              <StatTile
                label="Executions"
                value={execTotalElements}
              />
              <StatTile
                label="Started"
                value={
                  workflow?.startedAt
                    ? formatEpochTimestamp(workflow.startedAt)
                    : "Pending"
                }
              />
              <StatTile
                label="Duration"
                value={formatDurationMs(
                  workflow?.startedAt,
                  workflow?.completedAt,
                )}
              />
            </StatStrip>

            <div className="grid grid-cols-1 gap-5 lg:grid-cols-[360px_minmax(0,1fr)]">
              {/* Schedule Configuration Panel */}
              <div className="space-y-3 rounded-lg border border-[#30363D] bg-[#161A1F] p-4 text-xs">
                <div className="flex items-center gap-2 border-b border-[#30363D] pb-2.5">
                  <CalendarClock
                    className="h-4 w-4 text-[#4FB8A9]"
                    aria-hidden="true"
                  />
                  <h2 className="font-semibold text-[#E6E8EB]">
                    Schedule Configuration
                  </h2>
                </div>

                <dl className="space-y-2.5">
                  <div className="flex items-center justify-between gap-2">
                    <dt className="text-[#9AA3AD]">Recurrence</dt>
                    <dd className="font-mono text-[#E6E8EB]">
                      One-time execution
                    </dd>
                  </div>
                  <div className="flex items-center justify-between gap-2">
                    <dt className="text-[#9AA3AD]">Scheduled At</dt>
                    <dd className="font-mono text-[#E6E8EB]">
                      {formatScheduledAtDisplay(workflow?.scheduledAt)}
                    </dd>
                  </div>
                  <div className="flex items-center justify-between gap-2">
                    <dt className="text-[#9AA3AD]">Raw LocalDateTime</dt>
                    <dd className="font-mono text-[11px] text-[#9AA3AD]">
                      {workflow?.scheduledAt ?? "—"}
                    </dd>
                  </div>
                  <div className="flex items-center justify-between gap-2">
                    <dt className="text-[#9AA3AD]">Browser Timezone</dt>
                    <dd className="font-mono text-[11px] text-[#9AA3AD]">
                      {getBrowserTimeZone()}
                    </dd>
                  </div>
                  <div className="flex items-center justify-between gap-2">
                    <dt className="text-[#9AA3AD]">Associated Workflow</dt>
                    <dd>
                      <Link
                        href={`/workflows/${scheduleId}`}
                        className="font-mono text-[#4FB8A9] hover:underline"
                      >
                        Workflow #{scheduleId}
                      </Link>
                    </dd>
                  </div>
                  {workflow?.dependsOnWorkflow?.id && (
                    <div className="flex items-center justify-between gap-2">
                      <dt className="text-[#9AA3AD]">Depends On</dt>
                      <dd>
                        <Link
                          href={`/workflows/${workflow.dependsOnWorkflow.id}`}
                          className="font-mono text-[#4FB8A9] hover:underline"
                        >
                          Workflow #{workflow.dependsOnWorkflow.id}
                        </Link>
                      </dd>
                    </div>
                  )}
                </dl>
              </div>

              {/* Execution History Panel */}
              <div className="rounded-lg border border-[#30363D] bg-[#161A1F] p-4">
                <ExecutionHistoryPanel
                  executions={executions}
                  loading={loading}
                  error={execError}
                  page={execPage}
                  totalPages={execTotalPages}
                  totalElements={execTotalElements}
                  selectedExecutionId={selectedExecId}
                  onSelectExecution={(id) => setSelectedExecId(id)}
                  onPageChange={(next) => setExecPage(next)}
                  onRefresh={() => void loadData()}
                />
              </div>
            </div>
          </>
        )}
      </div>

      {/* Confirmation Dialog */}
      <Dialog
        open={Boolean(pendingConfirm && confirmSpec)}
        onClose={() => !actionInFlight && setPendingConfirm(null)}
        maxWidth="xs"
        fullWidth
        aria-labelledby="schedule-detail-confirm-title"
      >
        {confirmSpec && (
          <div className="border border-[#30363D] bg-[#161A1F] p-5">
            <h2
              id="schedule-detail-confirm-title"
              className="text-sm font-semibold text-[#E6E8EB]"
            >
              {confirmSpec.title}
            </h2>
            <p className="mt-1.5 text-xs leading-5 text-[#9AA3AD]">
              {confirmSpec.description}
            </p>
            <div className="mt-5 flex justify-end gap-2">
              <Button
                variant="outlined"
                size="small"
                disabled={actionInFlight !== null}
                onClick={() => setPendingConfirm(null)}
              >
                Keep Current State
              </Button>
              <Button
                variant="contained"
                color={confirmSpec.tone === "error" ? "error" : "primary"}
                size="small"
                disabled={actionInFlight !== null}
                onClick={() => {
                  if (!pendingConfirm) return;
                  const act = pendingConfirm;
                  setPendingConfirm(null);
                  void handleLifecycleAction(act);
                }}
              >
                {confirmSpec.confirmLabel}
              </Button>
            </div>
          </div>
        )}
      </Dialog>
    </AppShell>
  );
}
