"use client";

import type { GraphNode, GraphConnection } from "@/types/graph";

interface Props {
  nodes: GraphNode[];

  connections: GraphConnection[];
}

const NODE_WIDTH = 240;
const NODE_HEIGHT = 112;
const CANVAS_PADDING = 96;

const getStatusColor = (status?: string) => {
  switch (status) {
    case "RUNNING":
      return "#06b6d4";

    case "COMPLETED":
      return "#22c55e";

    case "FAILED":
      return "#ef4444";

    case "RETRYING":
      return "#f97316";

    case "SKIPPED":
      return "#71717a";

    case "CANCELLED":
      return "#a855f7";

    default:
      return "#eab308";
  }
};

const getStatusClasses = (status?: string) => {
  switch (status) {
    case "RUNNING":
      return "border-cyan-500/45 bg-[#121820]";

    case "COMPLETED":
      return "border-emerald-500/40 bg-[#111916]";

    case "FAILED":
      return "border-rose-500/45 bg-[#1B1215]";

    case "RETRYING":
      return "border-amber-500/45 bg-[#1A1611]";

    case "SKIPPED":
      return "border-zinc-700/60 bg-[#13151B] opacity-75";

    case "CANCELLED":
      return "border-indigo-400/40 bg-[#141522]";

    default:
      return "border-amber-400/35 bg-[#161512]";
  }
};

const getProgress = (status?: string) => {
  switch (status) {
    case "COMPLETED":
      return "100%";

    case "RUNNING":
    case "RETRYING":
      return "58%";

    case "FAILED":
    case "CANCELLED":
      return "100%";

    case "SKIPPED":
      return "0%";

    default:
      return "28%";
  }
};

export default function WorkflowGraph({ nodes, connections }: Props) {
  if (nodes.length === 0) {
    return (
      <div className="relative flex h-[520px] w-full items-center justify-center overflow-hidden rounded-lg border border-white/[0.08] bg-[#0F1116]">
        <div className="absolute inset-0 bg-[linear-gradient(to_right,rgba(255,255,255,0.03)_1px,transparent_1px),linear-gradient(to_bottom,rgba(255,255,255,0.03)_1px,transparent_1px)] bg-[size:32px_32px]" />
        <div className="relative px-6 text-center">
          <div className="mx-auto mb-3 h-1.5 w-16 rounded-full bg-white/[0.08]" />
          <h3 className="text-sm font-semibold text-[#EDEDEF]">No workflows loaded</h3>
          <p className="mt-1 text-xs text-zinc-500">
            Orchestration runs and task DAG topologies will appear here once available.
          </p>
        </div>
      </div>
    );
  }

  const nodeMap = new Map<number, GraphNode>();
  for (const n of nodes) {
    nodeMap.set(n.id, n);
  }
  const getNodeById = (id: number) => nodeMap.get(id);

  const maxNodeX = Math.max(...nodes.map((node) => node.x));
  const maxNodeY = Math.max(...nodes.map((node) => node.y));
  const canvasWidth = maxNodeX + NODE_WIDTH + CANVAS_PADDING;
  const canvasHeight = maxNodeY + NODE_HEIGHT + CANVAS_PADDING;

  return (
    <div className="h-[560px] w-full overflow-auto rounded-lg border border-white/[0.08] bg-[#0F1116]">
      <div
        className="relative min-h-full min-w-full"
        style={{
          height: canvasHeight,
          width: canvasWidth,
        }}
      >
        <div className="absolute inset-0 bg-[linear-gradient(to_right,rgba(255,255,255,0.035)_1px,transparent_1px),linear-gradient(to_bottom,rgba(255,255,255,0.035)_1px,transparent_1px)] bg-[size:32px_32px]" />

        <svg className="absolute inset-0 h-full w-full">
          <defs>
            <marker
              id="workflow-arrow"
              markerHeight="8"
              markerWidth="8"
              orient="auto"
              refX="7"
              refY="4"
              viewBox="0 0 8 8"
            >
              <path d="M0,0 L8,4 L0,8 Z" fill="#52525b" />
            </marker>
          </defs>

          {connections.map((connection, index) => {
            const source = getNodeById(connection.source);

            const target = getNodeById(connection.target);

            if (!source || !target) {
              return null;
            }

            const startX = source.x + NODE_WIDTH / 2;
            const startY = source.y + NODE_HEIGHT / 2;
            const endX = target.x + NODE_WIDTH / 2;
            const endY = target.y + NODE_HEIGHT / 2;
            const curveOffset = Math.max(80, Math.abs(endX - startX) / 2);
            const path = `M ${startX} ${startY} C ${startX + curveOffset} ${startY}, ${endX - curveOffset} ${endY}, ${endX} ${endY}`;

            return (
              <g key={index}>
                <path
                  d={path}
                  fill="none"
                  markerEnd="url(#workflow-arrow)"
                  stroke="#3f3f46"
                  strokeLinecap="round"
                  strokeWidth="2"
                />

                <path
                  d={path}
                  fill="none"
                  stroke="#06b6d4"
                  strokeLinecap="round"
                  strokeWidth="2"
                  strokeDasharray="8 12"
                >
                  <animate
                    attributeName="stroke-dashoffset"
                    from="80"
                    to="0"
                    dur="2.4s"
                    repeatCount="indefinite"
                  />
                </path>
              </g>
            );
          })}
        </svg>

        {nodes.map((node) => (
          <div
            key={node.id}
            className={[
              "absolute w-60 rounded-lg border p-4 backdrop-blur transition duration-300",
              getStatusClasses(node.status),
            ].join(" ")}
            style={{
              left: node.x,
              top: node.y,
              borderColor: getStatusColor(node.status),
            }}
          >
            <div className="flex items-start justify-between gap-4">
              <h3 className="min-w-0 truncate text-sm font-semibold text-zinc-50">
                {node.label}
              </h3>

              <span
                className="shrink-0 rounded-full border border-white/10 bg-black/30 px-2 py-1 text-[10px] font-semibold uppercase tracking-wide"
                style={{
                  color: getStatusColor(node.status),
                }}
              >
                {node.status ?? "PENDING"}
              </span>
            </div>

            <div className="mt-4 flex items-center justify-between gap-2 text-xs text-zinc-400">
              <div className="flex items-center gap-2 truncate">
                <span
                  className="h-2 w-2 shrink-0 rounded-full"
                  style={{
                    backgroundColor: getStatusColor(node.status),
                  }}
                />
                <span className="truncate">
                  {node.taskKey ? `${node.taskKey}${node.taskType ? ` · ${node.taskType}` : ""}` : `Workflow #${node.id}`}
                </span>
              </div>
              <div className="flex shrink-0 items-center gap-1.5">
                {node.taskType === "HTTP_CALL" ? (
                  <span className="rounded border border-sky-400/40 bg-sky-500/15 px-1.5 py-0.5 text-[10px] font-semibold uppercase tracking-wide text-sky-300">
                    HTTP
                  </span>
                ) : null}
                {node.retryCount && node.retryCount > 0 ? (
                  <span className="rounded bg-orange-500/20 px-1.5 py-0.5 text-[10px] font-medium text-orange-300">
                    retries: {node.retryCount}
                  </span>
                ) : null}
              </div>
            </div>

            <div className="mt-4 h-1.5 overflow-hidden rounded-full bg-zinc-800">
              <div
                className="h-full rounded-full transition-all duration-500"
                style={{
                  backgroundColor: getStatusColor(node.status),
                  width: getProgress(node.status),
                }}
              />
            </div>
          </div>
        ))}
      </div>
    </div>
  );
}
