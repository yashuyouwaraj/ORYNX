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
  History,
  PanelRight,
  Pause,
  Pencil,
  Play,
  RefreshCw,
  RotateCcw,
  Square,
  X,
} from "lucide-react";

import AppShell from "@/components/shell/AppShell";
import WorkflowTimeline from "@/components/WorkflowTimeline";
import ExecutionGraphView from "@/components/workflow-detail/ExecutionGraphView";
import ExecutionHistoryPanel from "@/components/workflow-detail/ExecutionHistoryPanel";
import LiveHandoffFeedPanel from "@/components/workflow-detail/LiveHandoffFeedPanel";
import LogsAndErrorsPanel from "@/components/workflow-detail/LogsAndErrorsPanel";
import OperationalControlBar from "@/components/workflow-detail/OperationalControlBar";
import TaskDetailInspector from "@/components/workflow-detail/TaskDetailInspector";
import { PageHeader } from "@/components/ui/PageHeader";
import { StatStrip, StatTile } from "@/components/ui/StatTile";
import {
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  getConnectorSubscriptions,
  getExecutionAgentMessages,
  getTimelineEvents,
  getWorkflowAnalyticsById,
  getWorkflowById,
  getWorkflowExecutionChildren,
  getWorkflowExecutionTasks,
  getWorkflowExecutionsPage,
  getWorkflowTasks,
  getWorkflowVersion,
  getWorkflowVersions,
  startWorkflowExecution,
  triggerWorkflowAction,
} from "@/services/api";
import {
  formatExecutionInputForDisplay,
  validateAndParseExecutionInput,
} from "@/utils/executionInputHelpers";
import {
  getActiveAuthToken,
  getStoredAuthToken,
} from "@/lib/auth/session";
import { mergeHandoffMessages } from "@/lib/agents/helpers";
import { versionDefinitionToTasks } from "@/lib/designer/serialization";
import {
  connectWebSocket,
  type WebSocketConnectionState,
} from "@/services/websocket";
import { useUiStore } from "@/store/ui-store";
import type { AgentMessage } from "@/types/agent";
import type { ConnectorSubscription } from "@/types/connector";
import type { WorkflowTaskNode } from "@/types/graph";
import type { TimelineEvent } from "@/types/timeline";
import type {
  Workflow,
  WorkflowExecution,
  WorkflowExecutionAnalytics,
  WorkflowLifecycleAction,
  WorkflowVersionSummary,
} from "@/types/workflow";
import {
  formatDurationMs,
  formatEpochTimestamp,
  parseWorkflowIdParam,
} from "@/utils/workflowDetailHelpers";
import {
  buildFailedTaskDiagnostics,
  computeExecutionOperationalSummary,
  getActionConfirmationSpec,
  getOperationalLifecycleActions,
} from "@/utils/operationalControlHelpers";

type DetailTab =
  | "graph"
  | "executions"
  | "versions"
  | "timeline"
  | "handoffs"
  | "logs";

const getStoredToken = (): string | undefined =>
  getActiveAuthToken(getStoredAuthToken()) ?? undefined;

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
  const [executionTasks, setExecutionTasks] = useState<WorkflowTaskNode[] | null>(
    null,
  );
  const [executionTasksLoading, setExecutionTasksLoading] =
    useState<boolean>(false);
  const [executionTasksError, setExecutionTasksError] = useState<string | null>(
    null,
  );
  const [childExecutions, setChildExecutions] = useState<WorkflowExecution[]>([]);
  const [childExecLoading, setChildExecLoading] = useState<boolean>(false);
  const [childExecError, setChildExecError] = useState<string | null>(null);
  const [runModalOpen, setRunModalOpen] = useState(false);
  const [runVersionInput, setRunVersionInput] = useState<string>("");
  const [runJsonInput, setRunJsonInput] = useState<string>("{}");
  const [runIdempotencyKey, setRunIdempotencyKey] = useState<string>("");
  const [runError, setRunError] = useState<string | null>(null);
  const [runSubmitting, setRunSubmitting] = useState(false);

  const [analytics, setAnalytics] = useState<WorkflowExecutionAnalytics | null>(
    null,
  );
  const [timelineEvents, setTimelineEvents] = useState<TimelineEvent[]>([]);
  const [versions, setVersions] = useState<WorkflowVersionSummary[]>([]);
  const [inspectedVersionNumber, setInspectedVersionNumber] = useState<
    number | null
  >(null);
  const [historicalTasks, setHistoricalTasks] = useState<
    WorkflowTaskNode[] | null
  >(null);

  const [activeTab, setActiveTab] = useState<DetailTab>("graph");
  const [selectedTaskId, setSelectedTaskId] = useState<number | null>(null);
  const [inspectorDrawerOpen, setInspectorDrawerOpen] = useState(false);
  const [pendingConfirmAction, setPendingConfirmAction] =
    useState<WorkflowLifecycleAction | null>(null);
  const [actionInFlight, setActionInFlight] =
    useState<WorkflowLifecycleAction | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [actionSuccess, setActionSuccess] = useState<string | null>(null);
  const [handoffMessages, setHandoffMessages] = useState<AgentMessage[]>([]);
  const [handoffsLoading, setHandoffsLoading] = useState<boolean>(false);
  const [handoffsError, setHandoffsError] = useState<string | null>(null);
  const [wsConnState, setWsConnState] =
    useState<WebSocketConnectionState>("disconnected");
  const [connectorSubs, setConnectorSubs] = useState<ConnectorSubscription[]>([]);

  const fetchGenerationRef = useRef(0);
  const isMountedRef = useRef(true);
  useEffect(() => {
    isMountedRef.current = true;
    return () => {
      isMountedRef.current = false;
    };
  }, []);
  const execPageRef = useRef(0);
  useEffect(() => {
    execPageRef.current = execPage;
  }, [execPage]);
  const selectedExecutionIdRef = useRef<number | null>(null);
  useEffect(() => {
    selectedExecutionIdRef.current = selectedExecutionId;
  }, [selectedExecutionId]);
  const execTasksReqGenRef = useRef(0);
  const pinnedVersionReqGenRef = useRef(0);
  const execListReqGenRef = useRef(0);
  const handoffsReqGenRef = useRef(0);
  const activeHandoffExecutionId =
    selectedExecutionId ?? executions[0]?.id ?? null;
  const activeHandoffExecutionIdRef = useRef<number | null>(null);
  useEffect(() => {
    activeHandoffExecutionIdRef.current = activeHandoffExecutionId;
  }, [activeHandoffExecutionId]);

  const loadHandoffs = useCallback(
    async (wfId: number, execId: number | null, token?: string) => {
      const reqGen = ++handoffsReqGenRef.current;
      if (execId === null || !token) {
        setHandoffMessages([]);
        setHandoffsLoading(false);
        setHandoffsError(null);
        return;
      }
      setHandoffsLoading(true);
      setHandoffsError(null);
      try {
        const list = await getExecutionAgentMessages(wfId, execId, token);
        if (reqGen !== handoffsReqGenRef.current || !isMountedRef.current) return;
        setHandoffMessages((prev) =>
          mergeHandoffMessages(
            prev.filter((m) => m.executionId === execId),
            list,
            wfId,
            execId,
          ),
        );
      } catch (err) {
        if (reqGen !== handoffsReqGenRef.current || !isMountedRef.current) return;
        setHandoffsError(
          err instanceof Error
            ? err.message
            : "Failed to load agent handoff messages.",
        );
      } finally {
        if (reqGen === handoffsReqGenRef.current && isMountedRef.current) {
          setHandoffsLoading(false);
        }
      }
    },
    [],
  );

  useEffect(() => {
    if (workflowId === null) return;
    let cancelled = false;
    void Promise.resolve().then(() => {
      if (cancelled) return;
      setHandoffMessages([]);
      return loadHandoffs(workflowId, activeHandoffExecutionId, getStoredToken());
    });
    return () => {
      cancelled = true;
    };
  }, [workflowId, activeHandoffExecutionId, loadHandoffs]);

  const loadExecutions = useCallback(
    async (id: number, page: number, token?: string) => {
      const reqGen = ++execListReqGenRef.current;
      setExecLoading(true);
      setExecError(null);
      try {
        const envelope = await getWorkflowExecutionsPage(id, token, page, 10);
        if (reqGen !== execListReqGenRef.current) return;
        setExecutions(envelope.content);
        setExecPage(envelope.number ?? page);
        setExecTotalPages(envelope.totalPages ?? 1);
        setExecTotalElements(
          envelope.totalElements ?? envelope.content.length,
        );
      } catch (err) {
        if (reqGen !== execListReqGenRef.current) return;
        setExecError(
          err instanceof Error
            ? err.message
            : "Failed to load execution history",
        );
      } finally {
        if (reqGen === execListReqGenRef.current) {
          setExecLoading(false);
        }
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
    setInspectedVersionNumber(null);
    setHistoricalTasks(null);

    const [wfRes, tasksRes, analyticsRes, timelineRes, versionsRes, connSubsRes] =
      await Promise.allSettled([
        getWorkflowById(workflowId, token),
        getWorkflowTasks(workflowId, token),
        getWorkflowAnalyticsById(workflowId, token),
        getTimelineEvents(workflowId, { size: 30 }, token),
        getWorkflowVersions(workflowId, token),
        getConnectorSubscriptions(token, { workflowId }),
      ]);

    if (fetchGenerationRef.current !== gen) return;

    if (connSubsRes.status === "fulfilled") {
      setConnectorSubs(connSubsRes.value);
    }

    if (versionsRes.status === "fulfilled") {
      setVersions(versionsRes.value);
    }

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
    const activeSelExecId = selectedExecutionIdRef.current;
    if (activeSelExecId !== null) {
      const execReqGen = ++execTasksReqGenRef.current;
      void getWorkflowExecutionTasks(workflowId, activeSelExecId, token)
        .then((execTaskList) => {
          if (
            fetchGenerationRef.current === gen &&
            execReqGen === execTasksReqGenRef.current &&
            selectedExecutionIdRef.current === activeSelExecId
          ) {
            setExecutionTasks(execTaskList);
          }
        })
        .catch(() => {});
    }

    if (analyticsRes.status === "fulfilled") {
      setAnalytics(analyticsRes.value);
    }

    if (timelineRes.status === "fulfilled") {
      setTimelineEvents(
        Array.isArray(timelineRes.value?.content)
          ? timelineRes.value.content
          : [],
      );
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
    const token = getStoredToken();
    if (!token) {
      setWsStatus("unauthenticated");
      const idleTimer = window.setTimeout(() => {
        setWorkflowLoading(false);
      }, 0);
      return () => window.clearTimeout(idleTimer);
    }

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
      setExecutionTasks(null);
      setActionError(null);
      void loadAllRef.current();
    }, 0);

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
        if (taskEvent.workflowId !== workflowId) return;
        setTasks((prev) =>
          prev.map((t) =>
            t.id === taskEvent.taskId ? { ...t, status: taskEvent.status } : t,
          ),
        );
      },
      {
        token,
        workflowId,
        onAgentMessage: (agentMsg) => {
          if (agentMsg.workflowId !== workflowId) return;
          setWsStatus("connected");
          const targetExec = activeHandoffExecutionIdRef.current;
          setHandoffMessages((prev) =>
            mergeHandoffMessages(prev, [agentMsg], workflowId, targetExec),
          );
        },
        onConnectionStateChange: (state) => {
          setWsConnState(state);
          if (state === "connected") {
            setWsStatus("connected");
          } else if (state === "reconnecting") {
            setWsStatus("reconnecting");
          } else if (state === "connecting") {
            setWsStatus("connecting");
          }
        },
        onReconnect: () => {
          setWsStatus("reconnecting");
          void loadAllRef.current();
          void loadHandoffs(
            workflowId,
            activeHandoffExecutionIdRef.current,
            getStoredToken(),
          );
        },
      },
    );

    return () => {
      window.clearTimeout(timer);
      setWsStatus("idle");
      setWsConnState("disconnected");
      disconnect();
    };
  }, [workflowId, setWsStatus, loadHandoffs]);

  const handleLifecycleAction = async (action: WorkflowLifecycleAction) => {
    if (workflowId === null || actionInFlight || !workflow) return;
    const token = getStoredToken();
    if (!token) {
      setActionError("Authentication required to control workflow lifecycle.");
      return;
    }
    const actionGen = ++fetchGenerationRef.current;
    setActionInFlight(action);
    setActionError(null);
    setActionSuccess(null);
    try {
      const updated = await triggerWorkflowAction(workflowId, action, token);
      if (!isMountedRef.current || fetchGenerationRef.current !== actionGen) {
        return;
      }
      setWorkflow(updated);
      setActionSuccess(
        `Action '${action}' succeeded. Workflow #${updated.id} is now ${updated.status}.`,
      );
      void loadAll();
    } catch (err) {
      if (!isMountedRef.current) return;
      setActionError(
        err instanceof Error
          ? err.message
          : `Failed to ${action} workflow`,
      );
    } finally {
      if (isMountedRef.current) {
        setActionInFlight(null);
      }
    }
  };

  const loadPinnedVersionTasks = useCallback(
    async (versionNum: number | null) => {
      const reqGen = ++pinnedVersionReqGenRef.current;
      if (workflowId === null || versionNum === null) {
        setInspectedVersionNumber(null);
        setHistoricalTasks(null);
        return;
      }
      const token = getStoredToken();
      if (!token) return;
      try {
        const detail = await getWorkflowVersion(workflowId, versionNum, token);
        if (reqGen !== pinnedVersionReqGenRef.current) return;
        setInspectedVersionNumber(versionNum);
        setHistoricalTasks(versionDefinitionToTasks(detail.definition));
      } catch {
        if (reqGen !== pinnedVersionReqGenRef.current) return;
        setInspectedVersionNumber(null);
        setHistoricalTasks(null);
      }
    },
    [workflowId],
  );

  const handleSelectExecution = useCallback(
    (execId: number | null) => {
      if (workflowId === null) return;
      const reqGen = ++execTasksReqGenRef.current;
      setSelectedTaskId(null);
      setSelectedExecutionId(execId);
      setExecutionTasksError(null);
      setChildExecError(null);
      if (execId === null) {
        setExecutionTasks(null);
        setExecutionTasksLoading(false);
        setChildExecutions([]);
        setChildExecLoading(false);
        void loadPinnedVersionTasks(null);
        return;
      }
      setExecutionTasksLoading(true);
      setChildExecLoading(true);
      const token = getStoredToken();
      void getWorkflowExecutionTasks(workflowId, execId, token)
        .then((execTaskList) => {
          if (reqGen !== execTasksReqGenRef.current) return;
          setExecutionTasks(execTaskList);
        })
        .catch((err) => {
          if (reqGen !== execTasksReqGenRef.current) return;
          setExecutionTasks(null);
          setExecutionTasksError(
            err instanceof Error
              ? err.message
              : `Failed to load tasks for execution #${execId}`,
          );
        })
        .finally(() => {
          if (reqGen === execTasksReqGenRef.current) {
            setExecutionTasksLoading(false);
          }
        });
      void getWorkflowExecutionChildren(workflowId, execId, token)
        .then((children) => {
          if (reqGen !== execTasksReqGenRef.current) return;
          setChildExecutions(Array.isArray(children) ? children : []);
        })
        .catch((err) => {
          if (reqGen !== execTasksReqGenRef.current) return;
          setChildExecutions([]);
          setChildExecError(err instanceof Error ? err.message : "Failed to load child executions");
        })
        .finally(() => {
          if (reqGen === execTasksReqGenRef.current) {
            setChildExecLoading(false);
          }
        });
      const matched = executions.find((e) => e.id === execId);
      if (
        matched?.versionNumber &&
        matched.versionNumber !== workflow?.currentVersion
      ) {
        void loadPinnedVersionTasks(matched.versionNumber);
      } else {
        void loadPinnedVersionTasks(null);
      }
    },
    [workflowId, executions, workflow?.currentVersion, loadPinnedVersionTasks],
  );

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

  const selectedExecution =
    selectedExecutionId !== null
      ? executions.find((e) => e.id === selectedExecutionId) ??
        childExecutions.find((e) => e.id === selectedExecutionId) ??
        null
      : null;
  const displayedTasks =
    selectedExecutionId !== null && executionTasks
      ? executionTasks
      : (historicalTasks ?? tasks);
  const effectiveWorkflowStatus = selectedExecution?.status ?? workflow?.status;
  const selectedTask =
    displayedTasks.find((t) => t.id === selectedTaskId) ?? null;

  const handleSelectTaskByKey = (taskKey: string) => {
    const target = displayedTasks.find((t) => t.taskKey === taskKey);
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

  const lifecycleActions = getOperationalLifecycleActions(workflow?.status);
  const operationalSummary = computeExecutionOperationalSummary(
    workflow,
    displayedTasks,
    executions,
    selectedExecutionId,
  );
  const failedDiagnostics = buildFailedTaskDiagnostics(displayedTasks);
  const confirmSpec = pendingConfirmAction
    ? getActionConfirmationSpec(pendingConfirmAction, workflow?.name, workflowId)
    : null;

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
            { label: "Workflows", href: "/workflows" },
            { label: `Workflow #${workflowId}` },
          ]}
          actions={
            <div className="flex flex-wrap items-center gap-2">
              {workflow && (
                <>
                  <span className="rounded border border-[#243656] bg-[#0C1628] px-2 py-0.5 font-mono text-xs text-zinc-200">
                    v{workflow.currentVersion ?? 1}
                  </span>
                  <StatusBadge status={workflow.status} size="md" />
                  <Button
                    component={Link}
                    href={`/designer?workflowId=${workflow.id}`}
                    variant="outlined"
                    size="small"
                    startIcon={<Pencil className="h-3.5 w-3.5" />}
                  >
                    Edit in Designer
                  </Button>
                </>
              )}

              {lifecycleActions.immediate.map((action) => (
                <Button
                  key={action}
                  variant={
                    action === "start" || action === "resume"
                      ? "contained"
                      : "outlined"
                  }
                  size="small"
                  disabled={actionInFlight !== null}
                  onClick={() => {
                    const spec = getActionConfirmationSpec(
                      action,
                      workflow?.name,
                      workflowId,
                    );
                    if (spec.requiresConfirm) {
                      setPendingConfirmAction(action);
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
                  {actionInFlight === action
                    ? `${action.charAt(0).toUpperCase() + action.slice(1)}...`
                    : action.charAt(0).toUpperCase() + action.slice(1)}
                </Button>
              ))}

              {lifecycleActions.confirmRequired.map((action) => (
                <Button
                  key={action}
                  variant="outlined"
                  color="error"
                  size="small"
                  disabled={actionInFlight !== null}
                  onClick={() => setPendingConfirmAction(action)}
                  startIcon={<Square className="h-3.5 w-3.5" />}
                >
                  {actionInFlight === action
                    ? `${action.charAt(0).toUpperCase() + action.slice(1)}...`
                    : action.charAt(0).toUpperCase() + action.slice(1)}
                </Button>
              ))}

              <Button
                variant="contained"
                size="small"
                disabled={actionInFlight !== null}
                onClick={() => {
                  setRunError(null);
                  setRunVersionInput(
                    workflow?.currentVersion ? String(workflow.currentVersion) : "",
                  );
                  setRunModalOpen(true);
                }}
                startIcon={<Play className="h-3.5 w-3.5" />}
              >
                Run Execution
              </Button>
              <Button
                variant="outlined"
                size="small"
                disabled={actionInFlight !== null}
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

        {workflow && (
          <OperationalControlBar
            summary={operationalSummary}
            failedDiagnostics={failedDiagnostics}
            actionInFlight={actionInFlight}
            onRequestRetry={() => setPendingConfirmAction("retry")}
            onInspectFailures={() => setActiveTab("logs")}
            onSelectTask={(id) => {
              setSelectedTaskId(id);
              setActiveTab("graph");
            }}
          />
        )}

        {workflow && (
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-[#243656] bg-[#0B1120] px-4 py-2.5 text-xs">
            <div className="flex flex-wrap items-center gap-2 text-[#9FB1CA]">
              <span className="font-semibold text-[#F1F5FA]">Connected App Triggers:</span>
              {connectorSubs.length === 0 ? (
                <span>None configured</span>
              ) : (
                connectorSubs.map((sub) => (
                  <span
                    key={sub.id}
                    className="rounded border border-[#243656] bg-[#070E1B] px-2 py-0.5 font-mono text-[11px] text-[#F7B267]"
                  >
                    {sub.provider}:{sub.eventType} ({sub.enabled ? "ACTIVE" : "DISABLED"})
                  </span>
                ))
              )}
            </div>
            <Link href="/integrations" className="text-[#F7B267] hover:underline">
              Configure Connectors
            </Link>
          </div>
        )}

        {/* Split Workspace + Inspector */}
        <div className="grid grid-cols-1 gap-5 lg:grid-cols-[minmax(0,1fr)_350px]">
          <div className="min-w-0 space-y-4">
            <div className="rounded-lg border border-[#243656] bg-[#0C1628]">
              <Tabs
                value={activeTab}
                onChange={(_e, val: DetailTab) => setActiveTab(val)}
                variant="scrollable"
                scrollButtons="auto"
                aria-label="Workflow detail sections"
              >
                <Tab
                  value="graph"
                  label={`Orchestration Graph (${displayedTasks.length})`}
                />
                <Tab
                  value="executions"
                  label={`Executions (${execTotalElements})`}
                />
                <Tab
                  value="versions"
                  label={`Versions (${versions.length})`}
                />
                <Tab value="timeline" label="Event Timeline" />
                <Tab
                  value="handoffs"
                  label={`Agent Handoffs (${handoffMessages.length})`}
                />
                <Tab value="logs" label="Errors & Diagnostics" />
              </Tabs>

              <div className="p-4">
                {activeTab === "graph" && (
                  <>
                    {inspectedVersionNumber !== null && (
                      <div className="mb-3 flex flex-wrap items-center justify-between gap-2 rounded-md border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-xs text-amber-200">
                        <span>
                          Inspecting pinned historical definition{" "}
                          <span className="font-mono font-semibold">
                            v{inspectedVersionNumber}
                          </span>
                          {workflow?.currentVersion
                            ? ` (workflow is currently v${workflow.currentVersion})`
                            : ""}
                          .
                        </span>
                        <Button
                          variant="text"
                          size="small"
                          onClick={() => void loadPinnedVersionTasks(null)}
                        >
                          Return to Live
                        </Button>
                      </div>
                    )}
                    <ExecutionGraphView
                      tasks={displayedTasks}
                      selectedTaskId={selectedTaskId}
                      onSelectTask={(id) => {
                        setSelectedTaskId(id);
                        if (id !== null && window.innerWidth < 1024) {
                          setInspectorDrawerOpen(true);
                        }
                      }}
                      workflowStatus={effectiveWorkflowStatus}
                      executions={executions}
                      selectedExecutionId={selectedExecutionId}
                      onSelectExecution={handleSelectExecution}
                      inspectedVersionNumber={inspectedVersionNumber}
                      currentVersionNumber={workflow?.currentVersion ?? null}
                      handoffMessages={
                        inspectedVersionNumber !== null &&
                        selectedExecutionId === null
                          ? []
                          : handoffMessages
                      }
                      loading={
                        (workflowLoading && displayedTasks.length === 0) ||
                        executionTasksLoading
                      }
                      error={executionTasksError ?? tasksError}
                      onRetry={() => {
                        if (selectedExecutionId !== null) {
                          handleSelectExecution(selectedExecutionId);
                        } else {
                          void loadAll();
                        }
                      }}
                    />
                  </>
                )}

                {activeTab === "executions" && (
                  <div className="space-y-3">
                    {selectedExecutionId !== null && (() => {
                      const selExec = selectedExecution;
                      const formattedInput = formatExecutionInputForDisplay(
                        selExec?.inputJson,
                      );
                      const formattedOutput = formatExecutionInputForDisplay(
                        selExec?.outputJson,
                      );
                      return selExec ? (
                        <div className="rounded-lg border border-cyan-500/30 bg-cyan-500/5 p-3 text-xs text-slate-200">
                          <div className="flex flex-wrap items-center justify-between gap-2">
                            <span className="font-medium text-cyan-200">
                              Selected Execution #{selExec.id} · v
                              {selExec.versionNumber ?? "?"} · {selExec.status}
                            </span>
                            {executionTasks && (
                              <span className="text-slate-400">
                                {executionTasks.length} execution-scoped tasks loaded
                              </span>
                            )}
                          </div>
                          {formattedInput && (
                            <div className="mt-2">
                              <div className="mb-1 text-[10px] uppercase tracking-wide text-slate-400">
                                Execution Input (redacted)
                              </div>
                              <pre className="max-h-36 overflow-auto rounded bg-black/40 p-2 font-mono text-[11px] text-slate-300">
                                {formattedInput}
                              </pre>
                            </div>
                          )}
                          {formattedOutput && (
                            <div className="mt-2">
                              <div className="mb-1 text-[10px] uppercase tracking-wide text-slate-400">
                                Execution Output
                              </div>
                              <pre className="max-h-36 overflow-auto rounded bg-black/40 p-2 font-mono text-[11px] text-slate-300">
                                {formattedOutput}
                              </pre>
                            </div>
                          )}
                          {(selExec.parentExecutionId != null || selExec.triggerSource) && (
                            <div className="mt-2 rounded border border-[#243656] bg-[#0B1324] p-2 text-[11px] text-slate-300">
                              <div className="font-medium text-slate-200 mb-1">Chain</div>
                              <div>Trigger: {selExec.triggerSource || "MANUAL"}</div>
                              {typeof selExec.chainDepth === "number" && <div>Depth: {selExec.chainDepth}</div>}
                              {selExec.parentExecutionId != null && (
                                <div className="mt-1 flex flex-wrap items-center gap-1">
                                  <span>Parent execution: #{selExec.parentExecutionId}</span>
                                  {selExec.parentWorkflowId ? (
                                    <Link
                                      href={`/workflows/${selExec.parentWorkflowId}`}
                                      className="text-[#F7B267] hover:underline"
                                    >
                                      (open parent workflow)
                                    </Link>
                                  ) : (
                                    <span className="text-slate-500 ml-1">(parent workflow unknown)</span>
                                  )}
                                </div>
                              )}
                            </div>
                          )}
                          <div className="mt-2 rounded border border-[#243656] bg-[#0B1324] p-2 text-[11px] text-slate-300">
                            <div className="font-medium text-slate-200 mb-1">Child executions (triggered by this run)</div>
                            {childExecLoading ? <div className="text-slate-400">Loading children…</div> : null}
                            {childExecError ? <div className="text-red-300">{childExecError}</div> : null}
                            {!childExecLoading && !childExecError && childExecutions.length === 0 ? (
                              <div className="text-slate-400">No child executions recorded.</div>
                            ) : null}
                            {!childExecLoading && !childExecError && childExecutions.length > 0 ? (
                              <ul className="space-y-1">
                                {childExecutions.map((ch) => (
                                  <li key={ch.id} className="flex flex-wrap items-center gap-2">
                                    <span className="font-mono">#{ch.id}</span>
                                    <StatusBadge status={ch.status} label={ch.status} size="sm" />
                                    <span className="text-slate-400">{formatEpochTimestamp(ch.startedAt)}</span>
                                    {ch.workflowId && ch.workflowId !== workflowId ? (
                                      <Link href={`/workflows/${ch.workflowId}`} className="text-[#F7B267] hover:underline text-[10px]">
                                        open workflow
                                      </Link>
                                    ) : ch.workflowId === workflowId ? (
                                      <button
                                        type="button"
                                        className="text-[#F7B267] hover:underline text-[10px]"
                                        // eslint-disable-next-line react-hooks/refs
                                        onClick={() => handleSelectExecution(ch.id)}
                                      >
                                        select here
                                      </button>
                                    ) : null}
                                  </li>
                                ))}
                              </ul>
                            ) : null}
                          </div>
                        </div>
                      ) : null;
                    })()}
                    <ExecutionHistoryPanel
                      executions={executions}
                      loading={execLoading}
                      error={execError}
                      page={execPage}
                      totalPages={execTotalPages}
                      totalElements={execTotalElements}
                      selectedExecutionId={selectedExecutionId}
                      onSelectExecution={handleSelectExecution}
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
                  </div>
                )}

                {activeTab === "versions" && (
                  <div className="space-y-2.5">
                    {versions.length === 0 ? (
                      <p className="text-xs text-zinc-400">
                        No version records returned for this workflow.
                      </p>
                    ) : (
                      versions.map((ver) => (
                        <div
                          key={ver.id}
                          className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2.5"
                        >
                          <div className="min-w-0 space-y-0.5">
                            <div className="flex items-center gap-2">
                              <History className="h-3.5 w-3.5 text-[#FFA94D]" />
                              <span className="font-mono text-xs font-semibold text-[#F1F5FA]">
                                v{ver.versionNumber}
                              </span>
                              {ver.current && (
                                <StatusBadge status="COMPLETED" label="Current" />
                              )}
                              <span className="text-xs text-zinc-300">
                                {ver.name}
                              </span>
                            </div>
                            <p className="text-[11px] text-zinc-400">
                              {ver.taskCount} tasks · {ver.goal}
                            </p>
                          </div>
                          <div className="flex items-center gap-2">
                            <Button
                              variant="outlined"
                              size="small"
                              onClick={() => {
                                void loadPinnedVersionTasks(ver.versionNumber);
                                setActiveTab("graph");
                              }}
                            >
                              Inspect Graph
                            </Button>
                            <Button
                              component={Link}
                              href={`/designer?workflowId=${workflowId}&version=${ver.versionNumber}`}
                              variant="outlined"
                              size="small"
                            >
                              Open in Designer
                            </Button>
                          </div>
                        </div>
                      ))
                    )}
                  </div>
                )}

                {activeTab === "timeline" && (
                  <WorkflowTimeline
                    workflowId={workflowId}
                    tasks={displayedTasks}
                    initialEvents={timelineEvents}
                    token={getStoredToken()}
                  />
                )}

                {activeTab === "handoffs" && (
                  <LiveHandoffFeedPanel
                    messages={handoffMessages}
                    loading={handoffsLoading}
                    error={handoffsError}
                    connectionState={wsConnState}
                    executionId={activeHandoffExecutionId}
                    onRefresh={() =>
                      void loadHandoffs(
                        workflowId,
                        activeHandoffExecutionId,
                        getStoredToken(),
                      )
                    }
                  />
                )}

                {activeTab === "logs" && (
                  <LogsAndErrorsPanel
                    workflowStatus={effectiveWorkflowStatus}
                    tasks={displayedTasks}
                    timelineEvents={timelineEvents}
                    actionInFlight={actionInFlight}
                    onRefresh={() => void loadAll()}
                    onSelectTask={(id) => {
                      setSelectedTaskId(id);
                      setActiveTab("graph");
                    }}
                    onRequestRetry={() => setPendingConfirmAction("retry")}
                  />
                )}
              </div>
            </div>
          </div>

          {/* Desktop Right Inspector */}
          <aside
            aria-label="Task execution inspector"
            className="hidden overflow-hidden rounded-lg border border-[#243656] bg-[#0C1628] lg:block lg:max-h-[680px]"
          >
            <TaskDetailInspector
              workflow={workflow}
              task={selectedTask}
              allTasks={displayedTasks}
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
          allTasks={displayedTasks}
          timelineEvents={timelineEvents}
          onSelectTaskByKey={handleSelectTaskByKey}
        />
      </Drawer>

      {/* Operational Action Confirmation Dialog */}
      <Dialog
        open={Boolean(pendingConfirmAction && confirmSpec)}
        onClose={() => !actionInFlight && setPendingConfirmAction(null)}
        maxWidth="xs"
        fullWidth
        aria-labelledby="operational-confirm-dialog-title"
      >
        {confirmSpec && (
          <div className="border border-[#243656] bg-[#0C1628] p-5">
            <h2
              id="operational-confirm-dialog-title"
              className="text-sm font-semibold text-[#F1F5FA]"
            >
              {confirmSpec.title}
            </h2>
            <p className="mt-1.5 text-xs leading-5 text-[#9FB1CA]">
              {confirmSpec.description}
            </p>
            <div className="mt-5 flex justify-end gap-2">
              <Button
                variant="outlined"
                size="small"
                disabled={actionInFlight !== null}
                onClick={() => setPendingConfirmAction(null)}
              >
                Keep Current State
              </Button>
              <Button
                variant="contained"
                color={confirmSpec.tone === "error" ? "error" : "primary"}
                size="small"
                disabled={actionInFlight !== null}
                onClick={() => {
                  if (!pendingConfirmAction) return;
                  const act = pendingConfirmAction;
                  setPendingConfirmAction(null);
                  void handleLifecycleAction(act);
                }}
              >
                {confirmSpec.confirmLabel}
              </Button>
            </div>
          </div>
        )}
      </Dialog>

      <Dialog
        open={runModalOpen}
        onClose={() => !runSubmitting && setRunModalOpen(false)}
        maxWidth="sm"
        fullWidth
      >
        <form
          onSubmit={(e) => {
            e.preventDefault();
            const parsed = validateAndParseExecutionInput(runJsonInput);
            if (!parsed.valid) {
              setRunError(parsed.error ?? "Invalid execution input.");
              return;
            }
            const verNum = runVersionInput.trim()
              ? Number(runVersionInput.trim())
              : undefined;
            setRunError(null);
            setRunSubmitting(true);
            void startWorkflowExecution(
              workflowId,
              verNum,
              getStoredToken(),
              parsed.input,
              runIdempotencyKey.trim() || undefined,
            )
              .then((exec) => {
                setRunModalOpen(false);
                setSelectedExecutionId(exec.id);
                // Check if this was a duplicate/reused execution
                if (exec.idempotencyKey !== undefined && exec.idempotencyKey !== null) {
                  setActionSuccess(
                    `Execution #${exec.id} loaded (reused idempotency key: ${exec.idempotencyKey}).`,
                  );
                } else {
                  setActionSuccess(`Started execution #${exec.id}.`);
                }
                void loadAll();
              })
              .catch((err) => {
                setRunError(
                  err instanceof Error
                    ? err.message
                    : "Failed to start execution.",
                );
              })
              .finally(() => {
                setRunSubmitting(false);
              });
          }}
          className="space-y-4 bg-[#11151B] p-6 text-[#F1F5FA]"
        >
          <div className="flex items-center justify-between border-b border-white/10 pb-3">
            <h2 className="text-sm font-semibold">
              Run Execution with Runtime Input
            </h2>
            <IconButton
              size="small"
              onClick={() => !runSubmitting && setRunModalOpen(false)}
            >
              <X className="h-4 w-4 text-slate-300" />
            </IconButton>
          </div>
          {runError && (
            <div className="rounded border border-red-500/40 bg-red-500/10 px-3 py-2 text-xs text-red-200">
              {runError}
            </div>
          )}
          <label className="block text-xs">
            <span className="mb-1 block text-[#9FB1CA]">
              Workflow Version (optional)
            </span>
            <select
              value={runVersionInput}
              onChange={(e) => setRunVersionInput(e.target.value)}
              className="w-full rounded border border-white/15 bg-black/40 px-3 py-2 text-xs text-[#F1F5FA]"
            >
              <option value="">Latest Version</option>
              {versions.map((v) => (
                <option key={v.id} value={v.versionNumber}>
                  v{v.versionNumber} — {v.name}
                </option>
              ))}
            </select>
          </label>
          <label className="block text-xs">
            <span className="mb-1 block text-[#9FB1CA]">
              Runtime Input JSON (max 32 KB, accessible via{" "}
              <code>{"{{input.<path>}}"}</code>)
            </span>
            <textarea
              rows={6}
              value={runJsonInput}
              onChange={(e) => setRunJsonInput(e.target.value)}
              className="w-full rounded border border-white/15 bg-black/40 p-3 font-mono text-xs text-[#F1F5FA]"
              placeholder='{"customerId": 42, "region": "APAC"}'
            />
          </label>
          <label className="block text-xs">
            <span className="mb-1 block text-[#9FB1CA]">
              Idempotency-Key (optional)
            </span>
            <p className="text-[10px] text-zinc-500 mt-1">
              A unique key to deduplicate/reuse this execution. If provided, the backend will
              return the existing execution if the same key was used before. If omitted, a new
              execution is always created. Keys are trimmed and validated (non-blank, max 128 chars,
              no invalid characters). <a
                href="javascript:void(0)"
                className="underline text-zinc-400 hover:text-white"
                onClick={() => {
                  setRunIdempotencyKey(
                    Math.random().toString(36).slice(2, 20) + "-" + Date.now()
                  );
                }}
              >
                generate key
              </a>
            </p>
            <input
              value={runIdempotencyKey}
              onChange={(e) => setRunIdempotencyKey(e.target.value)}
              placeholder="e.g. my-workflow-run-001"
              className="w-full rounded border border-white/15 bg-black/40 px-3 py-2 text-xs text-[#F1F5FA] mt-1"
            />
          </label>
          <div className="flex justify-end gap-2">
            <Button
              size="small"
              variant="outlined"
              disabled={runSubmitting}
              onClick={() => setRunModalOpen(false)}
            >
              Cancel
            </Button>
            <Button
              size="small"
              type="submit"
              variant="contained"
              disabled={runSubmitting}
            >
              {runSubmitting ? "Starting..." : "Start Execution"}
            </Button>
          </div>
        </form>
      </Dialog>
    </AppShell>
  );
}
