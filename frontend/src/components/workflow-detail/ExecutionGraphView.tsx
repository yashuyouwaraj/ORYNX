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
      return <Layers className={`${cls} text-indigo-400`} aria-hidden="true" />;
    case "ECHO":
      return <Terminal className={`${cls} text-emerald-400`} aria-hidden="true" />;
    case "SIMULATED":
      return <Zap className={`${cls} text-amber-400`} aria-hidden="true" />;
    default:
      return <Play className={`${cls} text-zinc-400`} aria-hidden="true" />;
  }
}

function statusBorderColor(status?: string, selected?: boolean, highlighted?: boolean): string {
  if (selected) return "border-[#5E6AD2] ring-1 ring-[#5E6AD2]/60";
  if (highlighted) return "border-cyan-400/50";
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
      return "border-white/[0.1]";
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
      className={`w-[244px] rounded-lg border bg-[#0F1116] px-3 py-2.5 text-left transition-colors ${statusBorderColor(
        task.status,
        selected,
        highlighted,
      )}`}
    >
      <Handle
        type="target"
        position={Position.Left}
        className="!h-2 !w-2 !border !border-white/30 !bg-[#090A0D]"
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

      <p className="mt-1.5 truncate text-[13px] font-medium text-[#EDEDEF]">
        {task.name}
      </p>
      <p className="truncate font-mono text-[11px] text-zinc-500">
        {task.taskKey ?? `task-${task.id}`}
      </p>

      <div className="mt-2 flex items-center justify-between gap-2 border-t border-white/[0.06] pt-1.5 font-mono text-[10px] tabular-nums text-zinc-400">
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
        className="!h-2 !w-2 !border !border-white/30 !bg-[#090A0D]"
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
            color: isHighlighted ? "#22D3EE" : "#52525B",
            width: 14,
            height: 14,
          },
          style: {
            stroke: isHighlighted ? "#22D3EE" : "#3F3F46",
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

      <div className="h-[520px] w-full overflow-hidden rounded-lg border border-white/[0.08] bg-[#090A0D]">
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
              className="!border !border-white/[0.08] !bg-[#0F1116] !shadow-none [&>button]:!border-white/[0.06] [&>button]:!bg-[#0F1116] [&>button]:!fill-zinc-300 hover:[&>button]:!bg-[#161922]"
            />
            <MiniMap
              pannable
              zoomable
              nodeColor="#5E6AD2"
              maskColor="rgba(9, 10, 13, 0.72)"
              className="!hidden !border !border-white/[0.08] !bg-[#0F1116] sm:!block"
            />
          </ReactFlow>
        </ReactFlowProvider>
      </div>
    </div>
  );
}
