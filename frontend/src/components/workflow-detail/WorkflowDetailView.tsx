"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import Drawer from "@mui/material/Drawer";
import IconButton from "@mui/material/IconButton";
import Tab from "@mui/material/Tab";
import Tabs from "@mui/material/Tabs";
import Tooltip from "@mui/material/Tooltip";
import Link from "next/link";
import { useCallback, useEffect, useRef, useState } from "react";
import {
  Activity,
  ArrowLeft,
  GitBranch,
  PanelRight,
  Pause,
  Play,
  RefreshCw,
  RotateCcw,
  Square,
} from "lucide-react";

import AppShell from "@/components/shell/AppShell";
import WorkflowTimeline from "@/components/WorkflowTimeline";
import ExecutionGraphView from "@/components/workflow-detail/ExecutionGraphView";
import ExecutionHistoryPanel from "@/components/workflow-detail/ExecutionHistoryPanel";
import LogsAndErrorsPanel from "@/components/workflow-detail/LogsAndErrorsPanel";
import TaskDetailInspector from "@/components/workflow-detail/TaskDetailInspector";
import { PageHeader } from "@/components/ui/PageHeader";
import { StatStrip, StatTile } from "@/components/ui/StatTile";
import {
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  getTimelineEvents,
  getWorkflowAnalyticsById,
  getWorkflowById,
  getWorkflowExecutionsPage,
  getWorkflowTasks,
  triggerWorkflowAction,
} from "@/services/api";
import { connectWebSocket } from "@/services/websocket";
import { useUiStore } from "@/store/ui-store";
import type { WorkflowTaskNode } from "@/types/graph";
import type { TimelineEvent } from "@/types/timeline";
import type {
  Workflow,
  WorkflowExecution,
  WorkflowExecutionAnalytics,
  WorkflowLifecycleAction,
} from "@/types/workflow";
import {
  formatDurationMs,
  parseWorkflowIdParam,
} from "@/utils/workflowDetailHelpers";

type DetailTab = "graph" | "executions" | "timeline" | "logs";

const getStoredToken = (): string | undefined =>
  typeof window !== "undefined"
    ? (localStorage.getItem("orynx_token") ??
      localStorage.getItem("token") ??
      undefined)
    : undefined;

export interface WorkflowDetailViewProps {
  rawWorkflowId: string;
}

export default function WorkflowDetailView({
  rawWorkflowId,
}: WorkflowDetailViewProps) {
  const workflowId = parseWorkflowIdParam(rawWorkflowId);
  const setWsStatus = useUiStore((s) => s.setWsStatus);

  const [workflow, setWorkflow] = useState<Workflow | null>(null);
  const [workflowLoading, setWorkflowLoading] = useState<boolean>(
    workflowId !== null,
  );
  const [workflowError, setWorkflowError] = useState<string | null>(null);

  const [tasks, setTasks] = useState<WorkflowTaskNode[]>([]);
  const [tasksError, setTasksError] = useState<string | null>(null);

  const [executions, setExecutions] = useState<WorkflowExecution[]>([]);
  const [execLoading, setExecLoading] = useState<boolean>(false);
  const [execError, setExecError] = useState<string | null>(null);
  const [execPage, setExecPage] = useState<number>(0);
  const [execTotalPages, setExecTotalPages] = useState<number>(1);
  const [execTotalElements, setExecTotalElements] = useState<number>(0);
  const [selectedExecutionId, setSelectedExecutionId] = useState<number | null>(
    null,
  );

  const [analytics, setAnalytics] = useState<WorkflowExecutionAnalytics | null>(
    null,
  );
  const [timelineEvents, setTimelineEvents] = useState<TimelineEvent[]>([]);

  const [activeTab, setActiveTab] = useState<DetailTab>("graph");
  const [selectedTaskId, setSelectedTaskId] = useState<number | null>(null);
  const [inspectorDrawerOpen, setInspectorDrawerOpen] = useState(false);
  const [cancelConfirmOpen, setCancelConfirmOpen] = useState(false);
  const [actionInFlight, setActionInFlight] =
    useState<WorkflowLifecycleAction | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);

  const fetchGenerationRef = useRef(0);
  const execPageRef = useRef(0);
  useEffect(() => {
    execPageRef.current = execPage;
  }, [execPage]);

  const loadExecutions = useCallback(
    async (id: number, page: number, token?: string) => {
      setExecLoading(true);
      setExecError(null);
      try {
        const envelope = await getWorkflowExecutionsPage(id, token, page, 10);
        setExecutions(envelope.content);
        setExecPage(envelope.number ?? page);
        setExecTotalPages(envelope.totalPages ?? 1);
        setExecTotalElements(
          envelope.totalElements ?? envelope.content.length,
        );
      } catch (err) {
        setExecError(
          err instanceof Error
            ? err.message
            : "Failed to load execution history",
        );
      } finally {
        setExecLoading(false);
      }
    },
    [],
  );

  const loadAll = useCallback(async () => {
    if (workflowId === null) return;
    const gen = ++fetchGenerationRef.current;
    const token = getStoredToken();

    setWorkflowLoading(true);
    setWorkflowError(null);
    setTasksError(null);

    const [wfRes, tasksRes, analyticsRes, timelineRes] =
      await Promise.allSettled([
        getWorkflowById(workflowId, token),
        getWorkflowTasks(workflowId, token),
        getWorkflowAnalyticsById(workflowId, token),
        getTimelineEvents(workflowId, { size: 30 }, token),
      ]);

    if (fetchGenerationRef.current !== gen) return;

    if (wfRes.status === "fulfilled") {
      setWorkflow(wfRes.value);
    } else {
      setWorkflowError(
        wfRes.reason instanceof Error
          ? wfRes.reason.message
          : "Failed to load workflow",
      );
    }

    if (tasksRes.status === "fulfilled") {
      setTasks(tasksRes.value);
    } else {
      setTasksError(
        tasksRes.reason instanceof Error
          ? tasksRes.reason.message
          : "Failed to load workflow tasks",
      );
    }

    if (analyticsRes.status === "fulfilled") {
      setAnalytics(analyticsRes.value);
    }

    if (timelineRes.status === "fulfilled") {
      setTimelineEvents(timelineRes.value.content);
    }

    setWorkflowLoading(false);
    void loadExecutions(workflowId, execPageRef.current, token);
  }, [workflowId, loadExecutions]);

  const loadAllRef = useRef(loadAll);
  useEffect(() => {
    loadAllRef.current = loadAll;
  }, [loadAll]);

  useEffect(() => {
    if (workflowId === null) return;
    const timer = window.setTimeout(() => {
      setWorkflow(null);
      setTasks([]);
      setExecutions([]);
      setAnalytics(null);
      setTimelineEvents([]);
      setExecPage(0);
      execPageRef.current = 0;
      setSelectedTaskId(null);
      setSelectedExecutionId(null);
      setActionError(null);
      void loadAllRef.current();
    }, 0);

    const token = getStoredToken();
    if (!token) {
      setWsStatus("unauthenticated");
      return () => window.clearTimeout(timer);
    }

    setWsStatus("connecting");
    const disconnect = connectWebSocket(
      (event) => {
        setWsStatus("connected");
        if (event.workflowId === workflowId) {
          setWorkflow((prev) =>
            prev ? { ...prev, status: event.status } : prev,
          );
          if (
            event.status === "COMPLETED" ||
            event.status === "FAILED" ||
            event.status === "CANCELLED"
          ) {
            void loadAllRef.current();
          }
        }
      },
      (taskEvent) => {
        setWsStatus("connected");
        setTasks((prev) =>
          prev.map((t) =>
            t.id === taskEvent.taskId ? { ...t, status: taskEvent.status } : t,
          ),
        );
      },
      {
        token,
        onReconnect: () => {
          setWsStatus("reconnecting");
          void loadAllRef.current();
        },
      },
    );

    return () => {
      window.clearTimeout(timer);
      setWsStatus("idle");
      disconnect();
    };
  }, [workflowId, setWsStatus]);

  const handleLifecycleAction = async (action: WorkflowLifecycleAction) => {
    if (workflowId === null || actionInFlight) return;
    const token = getStoredToken();
    if (!token) {
      setActionError("Authentication required to control workflow lifecycle.");
      return;
    }
    setActionInFlight(action);
    setActionError(null);
    try {
      const updated = await triggerWorkflowAction(workflowId, action, token);
      setWorkflow(updated);
      void loadAll();
    } catch (err) {
      setActionError(
        err instanceof Error
          ? err.message
          : `Failed to ${action} workflow`,
      );
    } finally {
      setActionInFlight(null);
    }
  };

  if (workflowId === null) {
    return (
      <AppShell>
        <div className="space-y-4">
          <PageHeader
            title="Invalid Workflow Identifier"
            subtitle="Workflow IDs must be positive integers."
            breadcrumbs={[
              { label: "Workspace", href: "/" },
              { label: "Invalid ID" },
            ]}
            actions={
              <Button
                component={Link}
                href="/"
                variant="outlined"
                startIcon={<ArrowLeft className="h-3.5 w-3.5" />}
              >
                Back to Workspace
              </Button>
            }
          />
          <ErrorState
            title="Invalid workflow route"
            message={`'${rawWorkflowId}' is not a valid workflow identifier.`}
          />
        </div>
      </AppShell>
    );
  }

  const selectedTask =
    tasks.find((t) => t.id === selectedTaskId) ?? null;

  const handleSelectTaskByKey = (taskKey: string) => {
    const target = tasks.find((t) => t.taskKey === taskKey);
    if (target) {
      setSelectedTaskId(target.id);
    }
  };

  const traceIds = Array.from(
    new Set(
      timelineEvents
        .map((e) => e.traceId)
        .filter((t): t is string => Boolean(t && t.trim() !== "")),
    ),
  );

  const statusUpper = (workflow?.status ?? "").toUpperCase();

  return (
    <AppShell>
      <div className="flex flex-col gap-5">
        <PageHeader
          title={
            workflow ? workflow.name : `Workflow #${workflowId}`
          }
          subtitle={
            workflow?.goal ??
            "Inspect workflow definition, execution history, task DAG state, and correlated traces."
          }
          breadcrumbs={[
            { label: "Workspace", href: "/" },
            { label: `Workflow #${workflowId}` },
          ]}
          actions={
            <div className="flex flex-wrap items-center gap-2">
              {workflow && <StatusBadge status={workflow.status} size="md" />}

              {statusUpper === "CREATED" && (
                <Button
                  variant="contained"
                  size="small"
                  disabled={actionInFlight !== null}
                  onClick={() => void handleLifecycleAction("start")}
                  startIcon={<Play className="h-3.5 w-3.5" />}
                >
                  Start
                </Button>
              )}
              {statusUpper === "RUNNING" && (
                <>
                  <Button
                    variant="outlined"
                    size="small"
                    disabled={actionInFlight !== null}
                    onClick={() => void handleLifecycleAction("pause")}
                    startIcon={<Pause className="h-3.5 w-3.5" />}
                  >
                    Pause
                  </Button>
                  <Button
                    variant="outlined"
                    color="error"
                    size="small"
                    disabled={actionInFlight !== null}
                    onClick={() => setCancelConfirmOpen(true)}
                    startIcon={<Square className="h-3.5 w-3.5" />}
                  >
                    Cancel
                  </Button>
                </>
              )}
              {statusUpper === "PAUSED" && (
                <>
                  <Button
                    variant="contained"
                    size="small"
                    disabled={actionInFlight !== null}
                    onClick={() => void handleLifecycleAction("resume")}
                    startIcon={<Play className="h-3.5 w-3.5" />}
                  >
                    Resume
                  </Button>
                  <Button
                    variant="outlined"
                    color="error"
                    size="small"
                    disabled={actionInFlight !== null}
                    onClick={() => setCancelConfirmOpen(true)}
                    startIcon={<Square className="h-3.5 w-3.5" />}
                  >
                    Cancel
                  </Button>
                </>
              )}
              {statusUpper === "FAILED" && (
                <Button
                  variant="outlined"
                  size="small"
                  disabled={actionInFlight !== null}
                  onClick={() => void handleLifecycleAction("retry")}
                  startIcon={<RotateCcw className="h-3.5 w-3.5" />}
                >
                  Retry
                </Button>
              )}

              <Button
                variant="outlined"
                size="small"
                onClick={() => void loadAll()}
                startIcon={<RefreshCw className="h-3.5 w-3.5" />}
              >
                Refresh
              </Button>
              <Button
                component={Link}
                href="/designer"
                variant="outlined"
                size="small"
                startIcon={<GitBranch className="h-3.5 w-3.5" />}
              >
                Designer
              </Button>
              {traceIds[0] && (
                <Button
                  component={Link}
                  href={`/observability?traceId=${encodeURIComponent(traceIds[0])}`}
                  variant="outlined"
                  size="small"
                  startIcon={<Activity className="h-3.5 w-3.5" />}
                >
                  Trace
                </Button>
              )}
              <Tooltip title="Open inspector">
                <IconButton
                  aria-label="Open task inspector"
                  onClick={() => setInspectorDrawerOpen(true)}
                  sx={{ display: { xs: "inline-flex", lg: "none" } }}
                >
                  <PanelRight className="h-4 w-4" />
                </IconButton>
              </Tooltip>
            </div>
          }
        />

        {workflowError && (
          <ErrorState
            title="Unable to load workflow details"
            message={workflowError}
            onRetry={() => void loadAll()}
            compact
          />
        )}

        {actionError && (
          <ErrorState
            title="Lifecycle action failed"
            message={actionError}
            compact
          />
        )}

        {/* Summary Strip */}
        {workflowLoading && !workflow ? (
          <LoadingSkeleton rows={1} height={60} />
        ) : (
          <StatStrip>
            <StatTile
              label="Workflow ID"
              value={`#${workflowId}`}
              meta={workflow?.status ?? "UNKNOWN"}
            />
            <StatTile
              label="Tasks"
              value={tasks.length}
              meta={`${tasks.filter((t) => t.status === "FAILED").length} failed`}
            />
            <StatTile
              label="Executions"
              value={analytics?.totalExecutions ?? execTotalElements}
              meta={
                analytics
                  ? `${analytics.successfulExecutions} ok`
                  : undefined
              }
            />
            <StatTile
              label="Success Rate"
              value={
                analytics
                  ? `${analytics.successRate.toFixed(1)}%`
                  : "-"
              }
              tone={
                analytics && analytics.successRate >= 90
                  ? "success"
                  : analytics && analytics.failedExecutions > 0
                    ? "warning"
                    : "default"
              }
            />
            <StatTile
              label="Avg Duration"
              value={
                analytics && analytics.averageDurationMs > 0
                  ? `${(analytics.averageDurationMs / 1000).toFixed(2)}s`
                  : formatDurationMs(workflow?.startedAt, workflow?.completedAt)
              }
              tone="info"
            />
            <StatTile
              label="Traces"
              value={traceIds.length}
              meta="in timeline"
            />
          </StatStrip>
        )}

        {/* Split Workspace + Inspector */}
        <div className="grid grid-cols-1 gap-5 lg:grid-cols-[minmax(0,1fr)_350px]">
          <div className="min-w-0 space-y-4">
            <div className="rounded-lg border border-white/[0.08] bg-[#0F1116]">
              <Tabs
                value={activeTab}
                onChange={(_e, val: DetailTab) => setActiveTab(val)}
                variant="scrollable"
                scrollButtons="auto"
                aria-label="Workflow detail sections"
              >
                <Tab value="graph" label={`Execution Graph (${tasks.length})`} />
                <Tab
                  value="executions"
                  label={`Executions (${execTotalElements})`}
                />
                <Tab value="timeline" label="Event Timeline" />
                <Tab value="logs" label="Errors & Diagnostics" />
              </Tabs>

              <div className="p-4">
                {activeTab === "graph" && (
                  <>
                    {tasksError ? (
                      <ErrorState
                        compact
                        title="Unable to load workflow tasks"
                        message={tasksError}
                        onRetry={() => void loadAll()}
                      />
                    ) : workflowLoading && tasks.length === 0 ? (
                      <LoadingSkeleton rows={5} height={70} />
                    ) : (
                      <ExecutionGraphView
                        tasks={tasks}
                        selectedTaskId={selectedTaskId}
                        onSelectTask={(id) => {
                          setSelectedTaskId(id);
                          if (id !== null && window.innerWidth < 1024) {
                            setInspectorDrawerOpen(true);
                          }
                        }}
                        workflowStatus={workflow?.status}
                      />
                    )}
                  </>
                )}

                {activeTab === "executions" && (
                  <ExecutionHistoryPanel
                    executions={executions}
                    loading={execLoading}
                    error={execError}
                    page={execPage}
                    totalPages={execTotalPages}
                    totalElements={execTotalElements}
                    selectedExecutionId={selectedExecutionId}
                    onSelectExecution={setSelectedExecutionId}
                    onPageChange={(nextPage) => {
                      setExecPage(nextPage);
                      void loadExecutions(
                        workflowId,
                        nextPage,
                        getStoredToken(),
                      );
                    }}
                    onRefresh={() =>
                      void loadExecutions(
                        workflowId,
                        execPage,
                        getStoredToken(),
                      )
                    }
                  />
                )}

                {activeTab === "timeline" && (
                  <WorkflowTimeline
                    workflowId={workflowId}
                    tasks={tasks}
                    initialEvents={timelineEvents}
                    token={getStoredToken()}
                  />
                )}

                {activeTab === "logs" && (
                  <LogsAndErrorsPanel
                    tasks={tasks}
                    timelineEvents={timelineEvents}
                    onRefresh={() => void loadAll()}
                    onSelectTask={(id) => {
                      setSelectedTaskId(id);
                      setActiveTab("graph");
                    }}
                  />
                )}
              </div>
            </div>
          </div>

          {/* Desktop Right Inspector */}
          <aside
            aria-label="Task execution inspector"
            className="hidden overflow-hidden rounded-lg border border-white/[0.08] bg-[#0F1116] lg:block lg:max-h-[680px]"
          >
            <TaskDetailInspector
              workflow={workflow}
              task={selectedTask}
              allTasks={tasks}
              timelineEvents={timelineEvents}
              onSelectTaskByKey={handleSelectTaskByKey}
            />
          </aside>
        </div>
      </div>

      {/* Mobile Inspector Drawer */}
      <Drawer
        anchor="right"
        open={inspectorDrawerOpen}
        onClose={() => setInspectorDrawerOpen(false)}
        sx={{
          display: { xs: "block", lg: "none" },
          "& .MuiDrawer-paper": { width: 320 },
        }}
      >
        <TaskDetailInspector
          workflow={workflow}
          task={selectedTask}
          allTasks={tasks}
          timelineEvents={timelineEvents}
          onSelectTaskByKey={handleSelectTaskByKey}
        />
      </Drawer>

      {/* Cancel Confirmation Dialog */}
      <Dialog
        open={cancelConfirmOpen}
        onClose={() => setCancelConfirmOpen(false)}
        maxWidth="xs"
        fullWidth
        aria-labelledby="cancel-workflow-dialog-title"
      >
        <div className="bg-[#0F1116] p-4">
          <h2
            id="cancel-workflow-dialog-title"
            className="text-sm font-semibold text-[#EDEDEF]"
          >
            Cancel workflow #{workflowId}?
          </h2>
          <p className="mt-1.5 text-xs leading-5 text-zinc-400">
            Cancelling is terminal in orchestrator-service; cancelled workflows
            cannot be resumed or retried.
          </p>
          <div className="mt-4 flex justify-end gap-2">
            <Button
              variant="outlined"
              onClick={() => setCancelConfirmOpen(false)}
            >
              Keep Running
            </Button>
            <Button
              variant="contained"
              color="error"
              onClick={() => {
                setCancelConfirmOpen(false);
                void handleLifecycleAction("cancel");
              }}
            >
              Confirm Cancel
            </Button>
          </div>
        </div>
      </Dialog>
    </AppShell>
  );
}
