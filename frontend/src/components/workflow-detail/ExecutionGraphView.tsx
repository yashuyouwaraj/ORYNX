"use client";

import "@xyflow/react/dist/style.css";

import {
  Background,
  BackgroundVariant,
  Controls,
  Handle,
  MarkerType,
  MiniMap,
  Position,
  ReactFlow,
  ReactFlowProvider,
  type Edge,
  type Node,
  type NodeProps,
  type NodeTypes,
} from "@xyflow/react";
import { memo, useMemo, useState } from "react";
import {
  AlertCircle,
  ArrowDownUp,
  ArrowLeftRight,
  Bot,
  GitBranch,
  Globe,
  Layers,
  Minimize2,
  Maximize2,
  Play,
  Search,
  Terminal,
  UserCheck,
  X,
  Zap,
} from "lucide-react";

import {
  EmptyState,
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  BACKEND_TASK_STATUSES,
  buildOrchestrationGraph,
  computeDependencyLineage,
  describeExecutionContext,
  filterHandoffsForExecution,
  filterOrchestrationNodes,
  recommendGraphDensity,
  resolveEdgeVisualStyle,
  resolveTaskVisualStyle,
  type CanonicalTaskStatus,
  type GraphDensity,
  type GraphLayoutDirection,
} from "@/lib/orchestration/graph";
import type { AgentMessage } from "@/types/agent";
import type { WorkflowTaskNode } from "@/types/graph";
import type { WorkflowExecution } from "@/types/workflow";
import { formatDurationMs } from "@/utils/workflowDetailHelpers";

interface ExecutionTaskNodeData extends Record<string, unknown> {
  task: WorkflowTaskNode;
  taskKey: string;
  status: CanonicalTaskStatus;
  direction: GraphLayoutDirection;
  density: GraphDensity;
  inLineage: boolean;
  dimmed: boolean;
  hasCondition: boolean;
  upstreamCount: number;
  downstreamCount: number;
}

type ExecutionFlowNode = Node<ExecutionTaskNodeData, "executionTask">;

function TaskTypeIcon({ type }: { type?: string }) {
  const cls = "h-3.5 w-3.5 shrink-0";
  switch ((type ?? "NOOP").toUpperCase()) {
    case "HTTP_CALL":
      return <Globe className={`${cls} text-cyan-400`} aria-hidden="true" />;
    case "HUMAN_WAIT":
      return (
        <UserCheck className={`${cls} text-violet-400`} aria-hidden="true" />
      );
    case "TRANSFORM":
      return <Layers className={`${cls} text-[#4FB8A9]`} aria-hidden="true" />;
    case "ECHO":
      return (
        <Terminal className={`${cls} text-emerald-400`} aria-hidden="true" />
      );
    case "SIMULATED":
      return <Zap className={`${cls} text-amber-400`} aria-hidden="true" />;
    default:
      return <Play className={`${cls} text-zinc-400`} aria-hidden="true" />;
  }
}

const ExecutionTaskNode = memo(function ExecutionTaskNode({
  data,
  selected,
}: NodeProps<ExecutionFlowNode>) {
  const {
    task,
    taskKey,
    status,
    direction,
    density,
    inLineage,
    dimmed,
    hasCondition,
  } = data;
  const duration = formatDurationMs(task.startedAt, task.completedAt);
  const hasError = Boolean(
    task.errorMessage && task.errorMessage.trim() !== "",
  );
  const visual = resolveTaskVisualStyle(status);
  const isCompact = density === "compact";
  const targetPos = direction === "LR" ? Position.Left : Position.Top;
  const sourcePos = direction === "LR" ? Position.Right : Position.Bottom;

  const borderClass = selected
    ? "border-[#2F8F83] ring-1 ring-[#2F8F83]/70"
    : inLineage
      ? "border-[#4FB8A9]/75 ring-1 ring-[#4FB8A9]/30"
      : visual.borderClass;

  return (
    <div
      className={`${
        isCompact ? "w-[214px] px-2.5 py-2" : "w-[254px] px-3 py-2.5"
      } rounded-lg border bg-[#161A1F] text-left transition-all ${borderClass} ${
        dimmed ? "opacity-35" : "opacity-100"
      }`}
    >
      <Handle
        type="target"
        position={targetPos}
        className="!h-2 !w-2 !border !border-[#414850] !bg-[#111418]"
      />

      <div className="flex items-center justify-between gap-1.5">
        <div className="flex min-w-0 items-center gap-1.5">
          <TaskTypeIcon type={task.taskType} />
          <span className="truncate font-mono text-[10px] font-semibold uppercase tracking-wider text-zinc-400">
            {task.taskType ?? "NOOP"}
          </span>
        </div>
        <StatusBadge status={status} />
      </div>

      <p
        title={task.name}
        className={`${
          isCompact ? "mt-1 text-xs" : "mt-1.5 text-[13px]"
        } truncate font-medium text-[#E6E8EB]`}
      >
        {task.name}
      </p>

      <div className="mt-0.5 flex items-center justify-between gap-1.5">
        <p
          title={taskKey}
          className="truncate font-mono text-[10px] text-zinc-500"
        >
          {taskKey}
        </p>
        <div className="flex shrink-0 items-center gap-1">
          {task.joinPolicy && task.joinPolicy !== "ALL_SUCCESS" && (
            <span
              title={`Join policy: ${task.joinPolicy}`}
              className="rounded border border-[#30363D] bg-[#111418] px-1 py-0.2 font-mono text-[9px] text-zinc-400"
            >
              ANY
            </span>
          )}
          {hasCondition && (
            <span
              title="Conditional execution (when predicate configured)"
              className="rounded border border-amber-500/30 bg-amber-500/10 px-1 py-0.2 font-mono text-[9px] text-amber-300"
            >
              IF
            </span>
          )}
        </div>
      </div>

      {task.agentKey && (
        <div className="mt-1.5 flex items-center gap-1">
          <span
            title={`Assigned agent: ${task.agentKey}`}
            className="inline-flex max-w-full items-center gap-1 truncate rounded border border-[#2F8F83]/35 bg-[#2F8F83]/12 px-1.5 py-0.5 font-mono text-[10px] text-[#4FB8A9]"
          >
            <Bot className="h-2.5 w-2.5 shrink-0" aria-hidden="true" />
            <span className="truncate">{task.agentKey}</span>
          </span>
        </div>
      )}

      {!isCompact && (
        <div className="mt-2 flex items-center justify-between gap-2 border-t border-[#252A31] pt-1.5 font-mono text-[10px] tabular-nums text-zinc-400">
          <span>{duration}</span>
          <div className="flex items-center gap-1.5">
            {typeof task.retryCount === "number" && task.retryCount > 0 && (
              <span className="text-amber-300">
                retries: {task.retryCount}
                {task.maxRetries !== undefined ? `/${task.maxRetries}` : ""}
              </span>
            )}
            {hasError && (
              <AlertCircle
                className="h-3 w-3 text-rose-400"
                aria-label="Task has error message"
              />
            )}
          </div>
        </div>
      )}

      {isCompact && (hasError || (task.retryCount ?? 0) > 0) && (
        <div className="mt-1 flex items-center justify-between font-mono text-[9px] text-zinc-400">
          <span>{duration}</span>
          <div className="flex items-center gap-1">
            {(task.retryCount ?? 0) > 0 && (
              <span className="text-amber-300">r:{task.retryCount}</span>
            )}
            {hasError && (
              <AlertCircle
                className="h-3 w-3 text-rose-400"
                aria-label="Task has error message"
              />
            )}
          </div>
        </div>
      )}

      <Handle
        type="source"
        position={sourcePos}
        className="!h-2 !w-2 !border !border-[#414850] !bg-[#111418]"
      />
    </div>
  );
});

const nodeTypes: NodeTypes = {
  executionTask: ExecutionTaskNode,
};

export interface ExecutionGraphViewProps {
  tasks: WorkflowTaskNode[];
  selectedTaskId: number | null;
  onSelectTask: (taskId: number | null) => void;
  workflowStatus?: string;
  executions?: WorkflowExecution[];
  selectedExecutionId?: number | null;
  onSelectExecution?: (executionId: number | null) => void;
  inspectedVersionNumber?: number | null;
  currentVersionNumber?: number | null;
  handoffMessages?: AgentMessage[];
  loading?: boolean;
  error?: string | null;
  onRetry?: () => void;
}

export default function ExecutionGraphView({
  tasks,
  selectedTaskId,
  onSelectTask,
  workflowStatus,
  executions = [],
  selectedExecutionId = null,
  onSelectExecution,
  inspectedVersionNumber = null,
  currentVersionNumber = null,
  handoffMessages = [],
  loading = false,
  error = null,
  onRetry,
}: ExecutionGraphViewProps) {
  const [direction, setDirection] = useState<GraphLayoutDirection>("LR");
  const [densityOverride, setDensityOverride] = useState<GraphDensity | null>(
    null,
  );
  const [searchQuery, setSearchQuery] = useState("");
  const [statusFilter, setStatusFilter] = useState<
    CanonicalTaskStatus | "ALL"
  >("ALL");

  const effectiveDensity: GraphDensity =
    densityOverride ?? recommendGraphDensity(tasks.length);

  const selectedExecution = useMemo(
    () =>
      selectedExecutionId !== null
        ? (executions.find((e) => e.id === selectedExecutionId) ?? null)
        : null,
    [executions, selectedExecutionId],
  );

  const latestExecution = executions.length > 0 ? executions[0] : null;

  const executionContext = useMemo(
    () =>
      describeExecutionContext({
        workflowStatus,
        selectedExecution,
        latestExecution,
        inspectedVersionNumber,
        currentVersionNumber,
      }),
    [
      workflowStatus,
      selectedExecution,
      latestExecution,
      inspectedVersionNumber,
      currentVersionNumber,
    ],
  );

  const scopedHandoffMessages = useMemo(
    () =>
      filterHandoffsForExecution(handoffMessages, executionContext.executionId),
    [handoffMessages, executionContext.executionId],
  );

  const graph = useMemo(
    () =>
      buildOrchestrationGraph(tasks, {
        direction,
        density: effectiveDensity,
        handoffMessages: scopedHandoffMessages,
      }),
    [tasks, direction, effectiveDensity, scopedHandoffMessages],
  );

  const selectedTaskKey = useMemo(() => {
    if (selectedTaskId === null) return null;
    const match = graph.nodes.find((n) => n.task.id === selectedTaskId);
    return match ? match.taskKey : null;
  }, [graph.nodes, selectedTaskId]);

  const lineage = useMemo(
    () => computeDependencyLineage(graph.edges, selectedTaskKey),
    [graph.edges, selectedTaskKey],
  );

  const isFiltering =
    searchQuery.trim() !== "" || statusFilter !== "ALL";

  const matchedKeys = useMemo(
    () =>
      filterOrchestrationNodes(graph.nodes, {
        query: searchQuery,
        statusFilter,
      }),
    [graph.nodes, searchQuery, statusFilter],
  );

  const flowNodes = useMemo<ExecutionFlowNode[]>(() => {
    return graph.nodes.map((node) => {
      const isSelected = node.task.id === selectedTaskId;
      const inLineage =
        lineage.upstreamKeys.has(node.taskKey) ||
        lineage.downstreamKeys.has(node.taskKey);
      const dimmed =
        (isFiltering && !matchedKeys.has(node.taskKey)) ||
        (!isFiltering &&
          selectedTaskKey !== null &&
          !isSelected &&
          !inLineage);

      return {
        id: String(node.task.id),
        type: "executionTask",
        position: { x: node.x, y: node.y },
        selected: isSelected,
        data: {
          task: node.task,
          taskKey: node.taskKey,
          status: node.status,
          direction,
          density: effectiveDensity,
          inLineage,
          dimmed,
          hasCondition: node.hasCondition,
          upstreamCount: node.upstreamCount,
          downstreamCount: node.downstreamCount,
        },
      };
    });
  }, [
    graph.nodes,
    selectedTaskId,
    selectedTaskKey,
    lineage,
    isFiltering,
    matchedKeys,
    direction,
    effectiveDensity,
  ]);

  const flowEdges = useMemo<Edge[]>(() => {
    return graph.edges.map((edge) => {
      const inLineage = lineage.lineageEdgeIds.has(edge.id);
      const dimmedByFilter =
        isFiltering &&
        !matchedKeys.has(edge.sourceTaskKey) &&
        !matchedKeys.has(edge.targetTaskKey);
      const dimmedBySelection =
        !isFiltering && selectedTaskKey !== null && !inLineage;
      const dimmed = dimmedByFilter || dimmedBySelection;

      const styleSpec = resolveEdgeVisualStyle(
        edge.sourceStatus,
        edge.targetStatus,
        {
          inLineage,
          dimmed,
          hasHandoff: edge.handoffCount > 0,
        },
      );

      return {
        id: edge.id,
        source: String(edge.sourceTaskId),
        target: String(edge.targetTaskId),
        type: "smoothstep",
        animated: styleSpec.animated,
        label: edge.handoffLabel ?? undefined,
        labelStyle: edge.handoffLabel
          ? {
              fill: "#4FB8A9",
              fontSize: 10,
              fontFamily: "var(--font-mono, monospace)",
            }
          : undefined,
        labelBgStyle: edge.handoffLabel
          ? {
              fill: "#111418",
              fillOpacity: 0.92,
              stroke: "#2F8F83",
              strokeWidth: 0.75,
            }
          : undefined,
        labelBgPadding: edge.handoffLabel ? [4, 2] : undefined,
        labelBgBorderRadius: edge.handoffLabel ? 3 : undefined,
        markerEnd: {
          type: MarkerType.ArrowClosed,
          color: styleSpec.stroke,
          width: 14,
          height: 14,
        },
        style: {
          stroke: styleSpec.stroke,
          strokeWidth: styleSpec.strokeWidth,
          strokeDasharray: styleSpec.dashed ? "5 4" : undefined,
        },
      };
    });
  }, [graph.edges, lineage, isFiltering, matchedKeys, selectedTaskKey]);

  const presentStatuses = useMemo(
    () =>
      BACKEND_TASK_STATUSES.filter((st) => graph.summary.counts[st] > 0),
    [graph.summary.counts],
  );

  if (error) {
    return (
      <ErrorState
        compact
        title="Unable to load orchestration graph"
        message={error}
        onRetry={onRetry}
      />
    );
  }

  if (loading && tasks.length === 0) {
    return <LoadingSkeleton rows={5} height={72} />;
  }

  if (tasks.length === 0) {
    return (
      <EmptyState
        icon={<GitBranch className="h-6 w-6 text-[#9AA3AD]" />}
        title="No task nodes in workflow"
        description="This workflow currently has zero tasks recorded in orchestrator-service."
      />
    );
  }

  const canvasHeight = graph.summary.isDense ? "h-[600px]" : "h-[520px]";

  return (
    <div className="space-y-3">
      {/* Execution Context & Controls Header */}
      <div className="flex flex-wrap items-center justify-between gap-2.5 rounded-lg border border-[#30363D] bg-[#111418] px-3 py-2.5">
        <div className="flex flex-wrap items-center gap-2">
          <GitBranch className="h-4 w-4 text-[#4FB8A9]" aria-hidden="true" />
          <span className="text-xs font-semibold text-[#E6E8EB]">
            {executionContext.label}
          </span>
          {executionContext.status && (
            <StatusBadge status={executionContext.status} />
          )}
          <span className="text-[11px] text-zinc-400">
            {executionContext.sublabel}
          </span>
          {loading && (
            <span className="font-mono text-[10px] text-cyan-300">
              Updating…
            </span>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-2">
          {executions.length > 0 && onSelectExecution && (
            <label className="flex items-center gap-1.5 text-[11px] text-zinc-400">
              <span>Execution:</span>
              <select
                aria-label="Select workflow execution for orchestration graph"
                value={selectedExecutionId ?? ""}
                onChange={(e) => {
                  const val = e.target.value;
                  onSelectExecution(val === "" ? null : Number(val));
                }}
                className="rounded border border-[#30363D] bg-[#161A1F] px-2 py-1 font-mono text-[11px] text-[#E6E8EB] focus:border-[#2F8F83] focus:outline-none"
              >
                <option value="">
                  Live / Latest
                  {latestExecution ? ` (#${latestExecution.id})` : ""}
                </option>
                {executions.map((exec) => (
                  <option key={exec.id} value={exec.id}>
                    #{exec.id} · v{exec.versionNumber ?? "?"} · {exec.status}
                  </option>
                ))}
              </select>
            </label>
          )}

          <div className="flex items-center rounded border border-[#30363D] bg-[#161A1F] p-0.5">
            <button
              type="button"
              onClick={() => setDirection("LR")}
              title="Horizontal left-to-right layout"
              className={`inline-flex items-center gap-1 rounded px-2 py-0.5 text-[11px] transition-colors ${
                direction === "LR"
                  ? "bg-[#2F8F83]/25 text-[#4FB8A9]"
                  : "text-zinc-400 hover:text-zinc-200"
              }`}
            >
              <ArrowLeftRight className="h-3 w-3" aria-hidden="true" />
              LR
            </button>
            <button
              type="button"
              onClick={() => setDirection("TB")}
              title="Vertical top-to-bottom layout"
              className={`inline-flex items-center gap-1 rounded px-2 py-0.5 text-[11px] transition-colors ${
                direction === "TB"
                  ? "bg-[#2F8F83]/25 text-[#4FB8A9]"
                  : "text-zinc-400 hover:text-zinc-200"
              }`}
            >
              <ArrowDownUp className="h-3 w-3" aria-hidden="true" />
              TB
            </button>
          </div>

          <button
            type="button"
            onClick={() =>
              setDensityOverride(
                effectiveDensity === "compact" ? "standard" : "compact",
              )
            }
            title={
              effectiveDensity === "compact"
                ? "Switch to standard node cards"
                : "Switch to compact node cards for dense graphs"
            }
            className="inline-flex items-center gap-1 rounded border border-[#30363D] bg-[#161A1F] px-2 py-1 text-[11px] text-zinc-300 transition-colors hover:border-[#414850] hover:text-white"
          >
            {effectiveDensity === "compact" ? (
              <>
                <Maximize2 className="h-3 w-3" aria-hidden="true" />
                Compact
              </>
            ) : (
              <>
                <Minimize2 className="h-3 w-3" aria-hidden="true" />
                Standard
              </>
            )}
          </button>
        </div>
      </div>

      {/* Progress Bar + Status Filter Chips + Task Search */}
      <div className="space-y-2 rounded-lg border border-[#252A31] bg-[#111418]/70 px-3 py-2">
        <div className="flex flex-wrap items-center justify-between gap-2 text-[11px]">
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-mono text-zinc-300">
              {graph.summary.terminalCount}/{graph.summary.total} finished (
              {graph.summary.progressPercent}%)
            </span>
            <span className="font-mono text-zinc-500">
              · {graph.edges.length} dependencies · {graph.summary.maxDepth + 1}{" "}
              stages
              {graph.summary.maxWidth > 1
                ? ` · max parallel ${graph.summary.maxWidth}`
                : ""}
            </span>
          </div>

          <div className="relative flex items-center">
            <Search
              className="pointer-events-none absolute left-2 h-3.5 w-3.5 text-zinc-500"
              aria-hidden="true"
            />
            <input
              type="text"
              value={searchQuery}
              onChange={(e) => setSearchQuery(e.target.value)}
              placeholder="Filter tasks or agentKey..."
              aria-label="Filter orchestration graph tasks"
              className="w-48 rounded border border-[#30363D] bg-[#161A1F] py-1 pl-7 pr-6 text-[11px] text-[#E6E8EB] placeholder-zinc-500 focus:border-[#2F8F83] focus:outline-none sm:w-56"
            />
            {searchQuery && (
              <button
                type="button"
                onClick={() => setSearchQuery("")}
                aria-label="Clear task filter"
                className="absolute right-1.5 text-zinc-400 hover:text-zinc-200"
              >
                <X className="h-3 w-3" />
              </button>
            )}
          </div>
        </div>

        {/* Progress track */}
        <div className="h-1.5 w-full overflow-hidden rounded-full bg-[#20252B]">
          <div
            className={`h-full transition-all duration-300 ${
              graph.summary.failedCount > 0
                ? "bg-[#D96C6C]"
                : graph.summary.activeCount > 0
                  ? "bg-[#7BA6C9]"
                  : "bg-[#3D9970]"
            }`}
            style={{ width: `${graph.summary.progressPercent}%` }}
          />
        </div>

        {/* Status Filter Chips */}
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex flex-wrap items-center gap-1.5">
            <button
              type="button"
              onClick={() => setStatusFilter("ALL")}
              className={`rounded border px-2 py-0.5 font-mono text-[10px] transition-colors ${
                statusFilter === "ALL"
                  ? "border-[#2F8F83] bg-[#2F8F83]/20 text-[#4FB8A9]"
                  : "border-[#30363D] bg-[#161A1F] text-zinc-400 hover:text-zinc-200"
              }`}
            >
              ALL ({graph.summary.total})
            </button>
            {presentStatuses.map((st) => (
              <button
                key={st}
                type="button"
                onClick={() =>
                  setStatusFilter((prev) => (prev === st ? "ALL" : st))
                }
                className={`rounded border px-2 py-0.5 font-mono text-[10px] transition-colors ${
                  statusFilter === st
                    ? "border-[#2F8F83] bg-[#2F8F83]/20 text-[#E6E8EB]"
                    : "border-[#30363D] bg-[#161A1F] text-zinc-400 hover:text-zinc-200"
                }`}
              >
                {st} ({graph.summary.counts[st]})
              </button>
            ))}
          </div>

          {isFiltering && (
            <span className="font-mono text-[10px] text-zinc-400">
              Showing {matchedKeys.size} of {graph.summary.total} matching tasks
            </span>
          )}
          {!isFiltering && selectedTaskKey && (
            <span className="font-mono text-[10px] text-[#4FB8A9]">
              Selected {selectedTaskKey}: {lineage.upstreamKeys.size} upstream ·{" "}
              {lineage.downstreamKeys.size} downstream
            </span>
          )}
        </div>
      </div>

      {/* Interactive Read-Only DAG Canvas */}
      <div
        className={`${canvasHeight} w-full overflow-hidden rounded-lg border border-[#30363D] bg-[#111418]`}
      >
        <ReactFlowProvider>
          <ReactFlow
            key={`${direction}-${effectiveDensity}-${executionContext.executionId ?? executionContext.kind}`}
            nodes={flowNodes}
            edges={flowEdges}
            nodeTypes={nodeTypes}
            nodesDraggable={false}
            nodesConnectable={false}
            elementsSelectable
            minZoom={0.2}
            maxZoom={1.75}
            onNodeClick={(_e, node) => onSelectTask(Number(node.id))}
            onPaneClick={() => onSelectTask(null)}
            fitView
            fitViewOptions={{ padding: 0.16 }}
            proOptions={{ hideAttribution: true }}
          >
            <Background
              variant={BackgroundVariant.Dots}
              gap={20}
              size={1}
              color="rgba(255,255,255,0.07)"
            />
            <Controls
              showInteractive={false}
              className="!border !border-[#30363D] !bg-[#161A1F] !shadow-none [&>button]:!border-[#252A31] [&>button]:!bg-[#161A1F] [&>button]:!fill-zinc-300 hover:[&>button]:!bg-[#20252B]"
            />
            <MiniMap
              pannable
              zoomable
              nodeColor={(node) => {
                const status = (node.data as ExecutionTaskNodeData | undefined)
                  ?.status;
                return resolveTaskVisualStyle(status).minimapColor;
              }}
              maskColor="rgba(17, 20, 24, 0.72)"
              className="!hidden !border !border-[#30363D] !bg-[#161A1F] sm:!block"
            />
          </ReactFlow>
        </ReactFlowProvider>
      </div>
    </div>
  );
}
