"use client";

import { Handle, Position, type Node, type NodeProps } from "@xyflow/react";
import { memo } from "react";
import { AlertCircle, AlertTriangle, Globe, Layers, Play, Terminal, UserCheck, Zap } from "lucide-react";

import type { DesignerNode, DesignerTaskType } from "@/lib/designer/types";

export interface TaskNodeFlowData extends Record<string, unknown> {
  node: DesignerNode;
  errorCount: number;
  warningCount: number;
  isRoot: boolean;
}

export type TaskFlowNode = Node<TaskNodeFlowData, "taskNode">;

function TypeIcon({ type }: { type: DesignerTaskType }) {
  const cls = "h-3.5 w-3.5 shrink-0";
  switch (type) {
    case "HTTP_CALL":
      return <Globe className={`${cls} text-cyan-400`} aria-hidden="true" />;
    case "HUMAN_WAIT":
      return <UserCheck className={`${cls} text-amber-300`} aria-hidden="true" />;
    case "TRANSFORM":
      return <Layers className={`${cls} text-[#4FB8A9]`} aria-hidden="true" />;
    case "ECHO":
      return <Terminal className={`${cls} text-emerald-400`} aria-hidden="true" />;
    case "SIMULATED":
      return <Zap className={`${cls} text-amber-400`} aria-hidden="true" />;
    case "NOOP":
      return <Play className={`${cls} text-zinc-400`} aria-hidden="true" />;
  }
}

function summarizeNode(node: DesignerNode): string {
  if (node.taskType === "HTTP_CALL") {
    const method = node.config.method ?? "GET";
    const url = node.config.url?.trim();
    return url ? `${method} ${url}` : `${method} (URL required)`;
  }
  if (node.taskType === "HUMAN_WAIT") {
    const wt = node.config.waitType ?? "APPROVAL";
    const sig = node.config.expectedSignalName?.trim();
    return wt === "SIGNAL"
      ? `SIGNAL · ${sig || "(signal required)"}`
      : "APPROVAL · waits for decision";
  }
  const timeoutSec = (node.timeoutMs / 1000).toFixed(1).replace(/\.0$/, "");
  return `${timeoutSec}s timeout · ${node.maxRetries} retries`;
}

function TaskNodeComponent({ data, selected }: NodeProps<TaskFlowNode>) {
  const { node, errorCount, warningCount, isRoot } = data;
  const hasCondition = Boolean(node.whenJson && node.whenJson.trim() !== "");

  let borderClass = "border-[#30363D] hover:border-[#414850]";
  if (selected) {
    borderClass = "border-[#2F8F83] ring-1 ring-[#2F8F83]/60";
  } else if (errorCount > 0) {
    borderClass = "border-rose-500/50";
  } else if (warningCount > 0) {
    borderClass = "border-amber-500/45";
  }

  return (
    <div
      className={`w-[228px] rounded-lg border bg-[#161A1F] px-3 py-2.5 text-left transition-colors ${borderClass}`}
    >
      <Handle
        type="target"
        position={Position.Left}
        aria-label={`Input handle for ${node.taskKey}`}
        className="!h-2.5 !w-2.5 !border !border-[#2F8F83] !bg-[#111418]"
      />

      <div className="flex items-center justify-between gap-1.5">
        <div className="flex min-w-0 items-center gap-1.5">
          <TypeIcon type={node.taskType} />
          <span className="truncate font-mono text-[10px] font-semibold uppercase tracking-wider text-zinc-400">
            {node.taskType}
          </span>
        </div>

        <div className="flex shrink-0 items-center gap-1">
          {isRoot && (
            <span className="rounded border border-emerald-500/30 bg-emerald-500/10 px-1 py-0.2 font-mono text-[9px] uppercase text-emerald-300">
              root
            </span>
          )}
          {hasCondition && (
            <span className="rounded border border-[#2F8F83]/40 bg-[#2F8F83]/12 px-1 py-0.2 font-mono text-[9px] uppercase text-[#4FB8A9]">
              when
            </span>
          )}
          {errorCount > 0 && (
            <AlertCircle
              className="h-3.5 w-3.5 text-rose-400"
              aria-label={`${errorCount} validation error(s)`}
            />
          )}
          {errorCount === 0 && warningCount > 0 && (
            <AlertTriangle
              className="h-3.5 w-3.5 text-amber-400"
              aria-label={`${warningCount} validation warning(s)`}
            />
          )}
        </div>
      </div>

      <p className="mt-1.5 truncate text-[13px] font-medium text-[#E6E8EB]">
        {node.name || "Untitled Task"}
      </p>
      <p className="truncate font-mono text-[11px] text-zinc-500">
        {node.taskKey}
      </p>

      <div className="mt-2 border-t border-[#252A31] pt-1.5">
        <p className="truncate font-mono text-[10px] text-zinc-400">
          {summarizeNode(node)}
        </p>
      </div>

      <Handle
        type="source"
        position={Position.Right}
        aria-label={`Output handle for ${node.taskKey}`}
        className="!h-2.5 !w-2.5 !border !border-[#2F8F83] !bg-[#111418]"
      />
    </div>
  );
}

export default memo(TaskNodeComponent);
