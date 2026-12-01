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
import { memo, useMemo } from "react";
import { AlertCircle, Globe, Layers, Play, Terminal, Zap } from "lucide-react";

import { EmptyState } from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import type { WorkflowTaskNode } from "@/types/graph";
import {
  buildExecutionGraphLayout,
  formatDurationMs,
} from "@/utils/workflowDetailHelpers";

interface ExecutionTaskNodeData extends Record<string, unknown> {
  task: WorkflowTaskNode;
  highlighted: boolean;
}

type ExecutionFlowNode = Node<ExecutionTaskNodeData, "executionTask">;

function TaskTypeIcon({ type }: { type?: string }) {
  const cls = "h-3.5 w-3.5 shrink-0";
  switch ((type ?? "NOOP").toUpperCase()) {
    case "HTTP_CALL":
      return <Globe className={`${cls} text-cyan-400`} aria-hidden="true" />;
    case "TRANSFORM":
      return <Layers className={`${cls} text-[#4FB8A9]`} aria-hidden="true" />;
    case "ECHO":
      return <Terminal className={`${cls} text-emerald-400`} aria-hidden="true" />;
    case "SIMULATED":
      return <Zap className={`${cls} text-amber-400`} aria-hidden="true" />;
    default:
      return <Play className={`${cls} text-zinc-400`} aria-hidden="true" />;
  }
}

function statusBorderColor(status?: string, selected?: boolean, highlighted?: boolean): string {
  if (selected) return "border-[#2F8F83] ring-1 ring-[#2F8F83]/60";
  if (highlighted) return "border-[#4FB8A9]/60";
  switch ((status ?? "PENDING").toUpperCase()) {
    case "FAILED":
      return "border-rose-500/45";
    case "RUNNING":
      return "border-cyan-500/45";
    case "COMPLETED":
      return "border-emerald-500/35";
    case "RETRYING":
      return "border-amber-500/45";
    default:
      return "border-[#30363D]";
  }
}

const ExecutionTaskNode = memo(function ExecutionTaskNode({
  data,
  selected,
}: NodeProps<ExecutionFlowNode>) {
  const { task, highlighted } = data;
  const duration = formatDurationMs(task.startedAt, task.completedAt);
  const hasError = Boolean(task.errorMessage && task.errorMessage.trim() !== "");

  return (
    <div
      className={`w-[244px] rounded-lg border bg-[#161A1F] px-3 py-2.5 text-left transition-colors ${statusBorderColor(
        task.status,
        selected,
        highlighted,
      )}`}
    >
      <Handle
        type="target"
        position={Position.Left}
        className="!h-2 !w-2 !border !border-[#414850] !bg-[#111418]"
      />

      <div className="flex items-center justify-between gap-2">
        <div className="flex min-w-0 items-center gap-1.5">
          <TaskTypeIcon type={task.taskType} />
          <span className="truncate font-mono text-[10px] font-semibold uppercase tracking-wider text-zinc-400">
            {task.taskType ?? "NOOP"}
          </span>
        </div>
        <StatusBadge status={task.status ?? "PENDING"} />
      </div>

      <p className="mt-1.5 truncate text-[13px] font-medium text-[#E6E8EB]">
        {task.name}
      </p>
      <p className="truncate font-mono text-[11px] text-zinc-500">
        {task.taskKey ?? `task-${task.id}`}
      </p>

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

      <Handle
        type="source"
        position={Position.Right}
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
}

export default function ExecutionGraphView({
  tasks,
  selectedTaskId,
  onSelectTask,
  workflowStatus,
}: ExecutionGraphViewProps) {
  const layout = useMemo(() => buildExecutionGraphLayout(tasks), [tasks]);

  const selectedTaskKey = useMemo(() => {
    const found = tasks.find((t) => t.id === selectedTaskId);
    return found?.taskKey ?? (found ? `task-${found.id}` : null);
  }, [tasks, selectedTaskId]);

  const connectedKeys = useMemo(() => {
    const set = new Set<string>();
    if (!selectedTaskKey) return set;
    for (const e of layout.edges) {
      if (e.sourceTaskKey === selectedTaskKey) set.add(e.targetTaskKey);
      if (e.targetTaskKey === selectedTaskKey) set.add(e.sourceTaskKey);
    }
    return set;
  }, [layout.edges, selectedTaskKey]);

  const flowNodes = useMemo<ExecutionFlowNode[]>(() => {
    return layout.items.map((item) => {
      const key = item.task.taskKey ?? `task-${item.task.id}`;
      return {
        id: String(item.task.id),
        type: "executionTask",
        position: { x: item.x, y: item.y },
        selected: item.task.id === selectedTaskId,
        data: {
          task: item.task,
          highlighted: connectedKeys.has(key),
        },
      };
    });
  }, [layout.items, selectedTaskId, connectedKeys]);

  const keyToNodeId = useMemo(() => {
    const map = new Map<string, string>();
    tasks.forEach((t, idx) => {
      const k = t.taskKey && t.taskKey.trim() !== "" ? t.taskKey.trim() : `task-${idx + 1}`;
      map.set(k, String(t.id));
    });
    return map;
  }, [tasks]);

  const flowEdges = useMemo<Edge[]>(() => {
    return layout.edges
      .map((edge) => {
        const sourceId = keyToNodeId.get(edge.sourceTaskKey);
        const targetId = keyToNodeId.get(edge.targetTaskKey);
        if (!sourceId || !targetId) return null;
        const isHighlighted =
          selectedTaskKey !== null &&
          (edge.sourceTaskKey === selectedTaskKey ||
            edge.targetTaskKey === selectedTaskKey);
        return {
          id: edge.id,
          source: sourceId,
          target: targetId,
          animated: false,
          markerEnd: {
            type: MarkerType.ArrowClosed,
            color: isHighlighted ? "#4FB8A9" : "#525B66",
            width: 14,
            height: 14,
          },
          style: {
            stroke: isHighlighted ? "#4FB8A9" : "#414850",
            strokeWidth: isHighlighted ? 2 : 1.5,
          },
        };
      })
      .filter((e): e is NonNullable<typeof e> => e !== null);
  }, [layout.edges, keyToNodeId, selectedTaskKey]);

  if (tasks.length === 0) {
    return (
      <EmptyState
        title="No task nodes in workflow"
        description="This workflow currently has zero tasks recorded in orchestrator-service."
      />
    );
  }

  const isDefinitionOnly = workflowStatus === "CREATED";

  return (
    <div className="space-y-2">
      <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-zinc-400">
        <span>
          {isDefinitionOnly
            ? "Definition DAG (workflow has not started executing yet)"
            : "Execution DAG inspection (read-only · click any task node to inspect)"}
        </span>
        <span className="font-mono text-[11px] text-zinc-500">
          {tasks.length} tasks · {flowEdges.length} edges
        </span>
      </div>

      <div className="h-[520px] w-full overflow-hidden rounded-lg border border-[#30363D] bg-[#111418]">
        <ReactFlowProvider>
          <ReactFlow
            nodes={flowNodes}
            edges={flowEdges}
            nodeTypes={nodeTypes}
            nodesDraggable={false}
            nodesConnectable={false}
            elementsSelectable
            onNodeClick={(_e, node) => onSelectTask(Number(node.id))}
            onPaneClick={() => onSelectTask(null)}
            fitView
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
              nodeColor="#2F8F83"
              maskColor="rgba(17, 20, 24, 0.72)"
              className="!hidden !border !border-[#30363D] !bg-[#161A1F] sm:!block"
            />
          </ReactFlow>
        </ReactFlowProvider>
      </div>
    </div>
  );
}
