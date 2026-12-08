"use client";

import Button from "@mui/material/Button";
import Tab from "@mui/material/Tab";
import Tabs from "@mui/material/Tabs";
import Link from "next/link";
import { useCallback, useEffect, useRef, useState, useSyncExternalStore } from "react";
import { Activity, RefreshCw } from "lucide-react";

import PublicLandingView from "@/components/landing/PublicLandingView";
import AppShell from "@/components/shell/AppShell";
import WorkflowGraph from "@/components/WorkflowGraph";
import WorkflowTimeline from "@/components/WorkflowTimeline";
import {
  AUTH_CHANGED_EVENT,
  clearStoredAuthToken,
  getStoredAuthToken,
  isTokenExpired,
} from "@/lib/auth/session";
import { extractHttpStatus } from "@/utils/organizationHelpers";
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
import {
  getAnalytics,
  getPerformance,
  getPerformanceSummary,
  getTimeline,
  getWorkflowHealth,
  getWorkflowTasks,
  getWorkflows,
} from "@/services/api";
import { connectWebSocket } from "@/services/websocket";
import { useTaskStore } from "@/store/task-store";
import { useUiStore } from "@/store/ui-store";
import type { Analytics } from "@/types/analytics";
import type { WorkflowTaskNode } from "@/types/graph";
import type { WorkflowPerformance } from "@/types/performance";
import type { PerformanceSummary } from "@/types/performance-summary";
import type { TimelineEvent } from "@/types/timeline";
import type { Workflow, WorkflowEvent } from "@/types/workflow";
import type { WorkflowHealth } from "@/types/workflow-health";
import {
  resolveWorkflowGraphView,
  type GraphViewMode,
} from "@/utils/graphMapper";
import { createWorkflowSelectionGuard } from "@/utils/workflowSelectionGuard";

type InspectorTab = "timeline" | "health" | "performance" | "activity";

const getStoredToken = (): string | undefined =>
  getStoredAuthToken() ?? undefined;

export default function Home() {
  const [workflows, setWorkflows] = useState<Workflow[]>([]);
  const [activityFeed, setActivityFeed] = useState<WorkflowEvent[]>([]);
  const [analytics, setAnalytics] = useState<Analytics | null>(null);
  const [timeline, setTimeline] = useState<TimelineEvent[]>([]);
  const [performance, setPerformance] = useState<WorkflowPerformance[]>([]);
  const [performanceSummary, setPerformanceSummary] =
    useState<PerformanceSummary | null>(null);
  const [workflowHealth, setWorkflowHealth] = useState<WorkflowHealth[]>([]);
  const [selectedWorkflowId, setSelectedWorkflowId] = useState<number | null>(
    null,
  );
  const [workflowTasks, setWorkflowTasks] = useState<WorkflowTaskNode[]>([]);
  const [graphViewMode, setGraphViewMode] = useState<GraphViewMode>("overview");
  const [inspectorTab, setInspectorTab] = useState<InspectorTab>("timeline");
  const [loading, setLoading] = useState<boolean>(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const authToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      };
    },
    () => getStoredToken(),
    () => undefined,
  );

  const selectionGuardRef = useRef(createWorkflowSelectionGuard());
  const containerRef = useRef<HTMLDivElement | null>(null);

  const updateTaskStatus = useTaskStore((state) => state.updateTaskStatus);
  const taskStatuses = useTaskStore((state) => state.taskStatuses);
  const setWsStatus = useUiStore((state) => state.setWsStatus);
  const setWorkspaceWorkflows = useUiStore(
    (state) => state.setWorkspaceWorkflows,
  );

  useEffect(() => {
    return animateEntranceStagger(containerRef.current);
  }, []);

  const loadData = useCallback(async () => {
    const token = getStoredToken();
    if (!token) {
      setLoading(false);
      setLoadError(null);
      return;
    }
    setLoading(true);
    setLoadError(null);

    try {
      const [
        workflowData,
        analyticsData,
        performanceData,
        summary,
        healthData,
      ] = await Promise.all([
        getWorkflows(token),
        getAnalytics(token),
        getPerformance(token),
        getPerformanceSummary(token),
        getWorkflowHealth(token),
      ]);

      setWorkflowHealth(healthData);
      setWorkflows(workflowData);
      setWorkspaceWorkflows(workflowData);
      setPerformance(performanceData);
      setAnalytics(analyticsData);
      setPerformanceSummary(summary);

      if (workflowData.length > 0) {
        const activeId =
          selectionGuardRef.current.getSelectedWorkflowId() ??
          workflowData[0].id;
        const fetchToken =
          selectionGuardRef.current.getSelectedWorkflowId() === null
            ? selectionGuardRef.current.selectWorkflow(activeId)
            : selectionGuardRef.current.beginFetchForCurrentSelection(activeId);

        if (fetchToken) {
          setSelectedWorkflowId(activeId);
          const [timelineData, tasksData] = await Promise.all([
            getTimeline(activeId, token),
            getWorkflowTasks(activeId, token).catch(() => []),
          ]);

          if (selectionGuardRef.current.shouldApplyFetchResult(fetchToken)) {
            setTimeline(timelineData);
            setWorkflowTasks(tasksData);
            if (
              tasksData.some(
                (t) => Array.isArray(t.dependsOn) && t.dependsOn.length > 0,
              )
            ) {
              setGraphViewMode("dag");
            }
          }
        }
      }
    } catch (error) {
      if (extractHttpStatus(error) === 401) {
        clearStoredAuthToken();
        setLoadError(null);
        return;
      }
      setLoadError(
        error instanceof Error
          ? error.message
          : "Failed to load orchestration workspace data",
      );
    } finally {
      setLoading(false);
    }
  }, [setWorkspaceWorkflows]);

  useEffect(() => {
    if (!authToken || isTokenExpired(authToken)) {
      if (authToken) {
        clearStoredAuthToken();
      }
      setWsStatus("unauthenticated");
      const idleTimer = window.setTimeout(() => {
        setLoading(false);
      }, 0);
      return () => window.clearTimeout(idleTimer);
    }

    const timer = window.setTimeout(() => {
      void loadData();
    }, 0);

    setWsStatus("connecting");
    const disconnect = connectWebSocket(
      (event) => {
        setWsStatus("connected");
        setActivityFeed((prev) => [event, ...prev.slice(0, 19)]);
        setWorkflows((prev) => {
          const updated = prev.map((wf) =>
            wf.id === event.workflowId
              ? { ...wf, status: event.status }
              : wf,
          );
          setWorkspaceWorkflows(updated);
          return updated;
        });

        try {
          if (event.status === "COMPLETED" || event.status === "FAILED") {
            void getAnalytics(authToken).then(setAnalytics).catch(() => {});
            void getPerformance(authToken).then(setPerformance).catch(() => {});
            void getPerformanceSummary(authToken)
              .then(setPerformanceSummary)
              .catch(() => {});
            void getWorkflowHealth(authToken)
              .then(setWorkflowHealth)
              .catch(() => {});

            const activeSelectedId =
              selectionGuardRef.current.getSelectedWorkflowId();
            const fetchToken =
              activeSelectedId === event.workflowId
                ? selectionGuardRef.current.beginFetchForCurrentSelection(
                    event.workflowId,
                  )
                : null;
            if (fetchToken) {
              void Promise.all([
                getTimeline(event.workflowId, authToken),
                getWorkflowTasks(event.workflowId, authToken).catch(() => []),
              ])
                .then(([timelineData, tasksData]) => {
                  if (
                    selectionGuardRef.current.shouldApplyFetchResult(fetchToken)
                  ) {
                    setTimeline(timelineData);
                    setWorkflowTasks(tasksData);
                  }
                })
                .catch(() => {});
            }
          }
        } catch {
          // Handled silently on background telemetry refresh
        }
      },
      (taskEvent) => {
        setWsStatus("connected");
        updateTaskStatus(taskEvent.taskId, taskEvent.status);
      },
      {
        token: authToken,
        onReconnect: () => {
          setWsStatus("reconnecting");
          void loadData();
        },
      },
    );

    return () => {
      window.clearTimeout(timer);
      setWsStatus("idle");
      disconnect();
    };
  }, [authToken, loadData, updateTaskStatus, setWsStatus, setWorkspaceWorkflows]);

  const handleSelectWorkflow = useCallback(async (workflowId: number) => {
    const fetchToken = selectionGuardRef.current.selectWorkflow(workflowId);
    setSelectedWorkflowId(workflowId);
    const token = getStoredToken();
    try {
      const [tasksData, timelineData] = await Promise.all([
        getWorkflowTasks(workflowId, token),
        getTimeline(workflowId, token),
      ]);
      if (selectionGuardRef.current.shouldApplyFetchResult(fetchToken)) {
        setWorkflowTasks(tasksData);
        setTimeline(timelineData);
        setGraphViewMode("dag");
      }
    } catch {
      // Keep current view if workflow fetch fails
    }
  }, []);

  const resolvedGraph = resolveWorkflowGraphView(
    graphViewMode,
    workflows,
    workflowTasks,
    taskStatuses,
  );
  const { nodes, connections } = resolvedGraph;

  if (!authToken || isTokenExpired(authToken)) {
    return <PublicLandingView />;
  }

  return (
    <AppShell onSelectWorkflow={(id) => void handleSelectWorkflow(id)}>
      <div ref={containerRef} className="flex flex-col gap-5">
        <div data-animate="stagger">
          <PageHeader
            title="Orchestration Control Plane"
            subtitle="Real-time workflow topology, DAG task state, and lifecycle event auditability."
            breadcrumbs={[{ label: "OrynX" }, { label: "Workspace" }]}
            actions={
              <div className="flex items-center gap-2">
                <Button
                  variant="outlined"
                  onClick={() => void loadData()}
                  startIcon={<RefreshCw className="h-3.5 w-3.5" />}
                >
                  Refresh
                </Button>
                <Button
                  component={Link}
                  href="/observability"
                  variant="contained"
                  startIcon={<Activity className="h-3.5 w-3.5" />}
                >
                  Observability
                </Button>
              </div>
            }
          />
        </div>

        {loadError && (
          <div data-animate="stagger">
            <ErrorState
              title="Control plane data unavailable"
              message={loadError}
              onRetry={() => void loadData()}
              compact
            />
          </div>
        )}

        {/* Cohesive Operational Metrics Strip */}
        <section data-animate="stagger" aria-label="Operational summary">
          {loading && !analytics ? (
            <LoadingSkeleton rows={1} height={64} />
          ) : (
            <StatStrip>
              <StatTile
                label="Workflows"
                value={analytics?.totalWorkflows ?? 0}
                meta={`${analytics?.runningWorkflows ?? 0} active`}
              />
              <StatTile
                label="Completed"
                value={analytics?.completedWorkflows ?? 0}
                tone="success"
              />
              <StatTile
                label="Success Rate"
                value={`${(analytics?.workflowSuccessRate ?? 0).toFixed(1)}%`}
                tone="success"
                meta={`${(analytics?.workflowFailureRate ?? 0).toFixed(1)}% fail`}
              />
              <StatTile
                label="Avg Duration"
                value={
                  performanceSummary
                    ? `${(performanceSummary.averageDuration / 1000).toFixed(2)}s`
                    : `${Math.floor((analytics?.averageExecutionTime ?? 0) / 1000)}s`
                }
                tone="info"
              />
              <StatTile
                label="Executed Tasks"
                value={analytics?.executedTaskCount ?? 0}
              />
              <StatTile
                label="Event Volume"
                value={analytics?.eventCount ?? 0}
                meta={`${activityFeed.length} live`}
              />
            </StatStrip>
          )}
        </section>

        {/* Main Operational Split View */}
        <div
          data-animate="stagger"
          className="grid grid-cols-1 gap-5 xl:grid-cols-[minmax(0,1fr)_400px]"
        >
          {/* Topology / DAG Graph */}
          <section className="min-w-0 space-y-3">
            <SectionHeader
              title={
                resolvedGraph.mode === "dag"
                  ? "Task DAG Topology"
                  : "Orchestration Graph"
              }
              count={nodes.length}
              subtitle={
                resolvedGraph.mode === "dag"
                  ? `${connections.length} dependencies · ${resolvedGraph.isDagStructure ? "DAG" : "Linear"}`
                  : `${connections.length} workflow dependencies`
              }
              actions={
                <div className="flex flex-wrap items-center gap-2">
                  {workflows.length > 0 && (
                    <select
                      aria-label="Select workflow for DAG view"
                      className="h-[30px] rounded-md border border-[#30363D] bg-[#161A1F] px-2.5 text-xs text-zinc-200 focus:border-[#2F8F83] focus:outline-none"
                      value={selectedWorkflowId ?? ""}
                      onChange={(e) => {
                        const id = Number(e.target.value);
                        if (!Number.isNaN(id)) {
                          void handleSelectWorkflow(id);
                        }
                      }}
                    >
                      {workflows.map((wf) => (
                        <option key={wf.id} value={wf.id}>
                          #{wf.id} {wf.name}
                        </option>
                      ))}
                    </select>
                  )}

                  {selectedWorkflowId !== null && (
                    <Button
                      component={Link}
                      href={`/workflows/${selectedWorkflowId}`}
                      variant="outlined"
                      size="small"
                    >
                      Inspect #{selectedWorkflowId}
                    </Button>
                  )}

                  <div
                    role="group"
                    aria-label="Graph view mode"
                    className="inline-flex overflow-hidden rounded-md border border-[#30363D] bg-[#161A1F] p-0.5 text-xs"
                  >
                    <button
                      type="button"
                      onClick={() => setGraphViewMode("overview")}
                      className={`rounded px-2.5 py-1 text-xs font-medium transition-colors ${
                        graphViewMode === "overview"
                          ? "bg-[#272D34] text-[#E6E8EB]"
                          : "text-zinc-400 hover:text-zinc-200"
                      }`}
                    >
                      Overview
                    </button>
                    <button
                      type="button"
                      onClick={() => setGraphViewMode("dag")}
                      disabled={workflowTasks.length === 0}
                      className={`rounded px-2.5 py-1 text-xs font-medium transition-colors disabled:opacity-40 ${
                        graphViewMode === "dag"
                          ? "bg-[#272D34] text-[#E6E8EB]"
                          : "text-zinc-400 hover:text-zinc-200"
                      }`}
                    >
                      Task DAG
                    </button>
                  </div>
                </div>
              }
            />

            {loading && workflows.length === 0 ? (
              <LoadingSkeleton rows={6} height={74} />
            ) : (
              <WorkflowGraph nodes={nodes} connections={connections} />
            )}
          </section>

          {/* Right Rail: Tabbed Inspector */}
          <aside className="min-w-0">
            <div className="overflow-hidden rounded-lg border border-[#30363D] bg-[#161A1F]">
              <Tabs
                value={inspectorTab}
                onChange={(_e, val: InspectorTab) => setInspectorTab(val)}
                variant="scrollable"
                scrollButtons="auto"
                aria-label="Workspace inspector tabs"
              >
                <Tab value="timeline" label="Timeline" />
                <Tab
                  value="health"
                  label={`Health (${workflowHealth.length})`}
                />
                <Tab
                  value="performance"
                  label={`Latency (${performance.length})`}
                />
                <Tab
                  value="activity"
                  label={`Activity (${activityFeed.length})`}
                />
              </Tabs>

              <div className="p-3">
                {inspectorTab === "timeline" && (
                  <WorkflowTimeline
                    key={selectedWorkflowId ?? "none"}
                    workflowId={selectedWorkflowId}
                    tasks={workflowTasks}
                    initialEvents={timeline}
                    token={authToken}
                  />
                )}

                {inspectorTab === "health" && (
                  <div className="space-y-2">
                    {workflowHealth.length === 0 ? (
                      <EmptyState
                        compact
                        title="No health records"
                        description="Workflow health classifications appear once executions run."
                      />
                    ) : (
                      <div className="max-h-[460px] space-y-2 overflow-y-auto">
                        {workflowHealth.map((wf, index) => (
                          <div
                            key={`${wf.workflowName}-${index}`}
                            className="rounded-md border border-[#30363D] bg-[#111418] p-3"
                          >
                            <div className="flex items-center justify-between gap-2">
                              <p className="truncate text-xs font-medium text-[#E6E8EB]">
                                {wf.workflowName}
                              </p>
                              <StatusBadge status={wf.health} />
                            </div>
                            <p className="mt-1.5 text-[11px] text-zinc-500">
                              {wf.reason}
                            </p>
                            <p className="mt-1 font-mono text-[11px] tabular-nums text-cyan-400">
                              {(wf.durationMs / 1000).toFixed(2)}s
                            </p>
                          </div>
                        ))}
                      </div>
                    )}
                  </div>
                )}

                {inspectorTab === "performance" && (
                  <div className="space-y-3">
                    {performanceSummary && (
                      <div className="grid grid-cols-2 gap-2 rounded-md border border-[#30363D] bg-[#111418] p-3 text-xs">
                        <div>
                          <p className="text-[11px] text-zinc-500">Fastest</p>
                          <p className="mt-0.5 truncate font-medium text-emerald-400">
                            {performanceSummary.fastestWorkflow ?? "-"}
                          </p>
                          <p className="font-mono text-[11px] tabular-nums text-zinc-400">
                            {(performanceSummary.fastestDuration / 1000).toFixed(
                              2,
                            )}
                            s
                          </p>
                        </div>
                        <div>
                          <p className="text-[11px] text-zinc-500">Slowest</p>
                          <p className="mt-0.5 truncate font-medium text-rose-400">
                            {performanceSummary.slowestWorkflow ?? "-"}
                          </p>
                          <p className="font-mono text-[11px] tabular-nums text-zinc-400">
                            {(performanceSummary.slowestDuration / 1000).toFixed(
                              2,
                            )}
                            s
                          </p>
                        </div>
                      </div>
                    )}

                    {performance.length === 0 ? (
                      <EmptyState
                        compact
                        title="No completed runs"
                        description="Duration benchmarks populate after workflows finish."
                      />
                    ) : (
                      <div className="max-h-[380px] divide-y divide-white/[0.06] overflow-y-auto rounded-md border border-[#30363D] bg-[#111418]">
                        {performance.map((wf, index) => (
                          <div
                            key={`${wf.workflowName}-${index}`}
                            className="flex items-center justify-between gap-2 px-3 py-2 text-xs"
                          >
                            <span className="truncate text-zinc-200">
                              {wf.workflowName}
                            </span>
                            <span className="shrink-0 font-mono text-[11px] font-medium tabular-nums text-cyan-400">
                              {(wf.durationMs / 1000).toFixed(2)}s
                            </span>
                          </div>
                        ))}
                      </div>
                    )}
                  </div>
                )}

                {inspectorTab === "activity" && (
                  <div className="space-y-2">
                    {activityFeed.length === 0 ? (
                      <EmptyState
                        compact
                        title="Waiting for live events"
                        description="Real-time WebSocket workflow updates will stream here."
                      />
                    ) : (
                      <div className="max-h-[460px] space-y-2 overflow-y-auto">
                        {activityFeed.map((event, index) => (
                          <div
                            key={`${event.workflowId}-${index}`}
                            className="rounded-md border border-[#30363D] bg-[#111418] p-3"
                          >
                            <div className="flex items-start justify-between gap-2">
                              <p className="min-w-0 truncate text-xs font-medium text-[#E6E8EB]">
                                {event.workflowName}
                              </p>
                              <StatusBadge status={event.status} />
                            </div>
                            <p className="mt-1.5 font-mono text-[11px] text-zinc-500">
                              Workflow #{event.workflowId}
                            </p>
                          </div>
                        ))}
                      </div>
                    )}
                  </div>
                )}
              </div>
            </div>
          </aside>
        </div>
      </div>
    </AppShell>
  );
}
