"use client";

import {
  Background,
  BackgroundVariant,
  MarkerType,
  ReactFlow,
  ReactFlowProvider,
  type Edge,
  type Node,
} from "@xyflow/react";
import "@xyflow/react/dist/style.css";
import { useMemo } from "react";

import type { DesignerDraft } from "@/lib/designer/types";

interface TemplateDagPreviewProps {
  draft: DesignerDraft;
}

function TemplateDagPreviewCanvas({ draft }: TemplateDagPreviewProps) {
  const nodes: Node[] = useMemo(
    () =>
      draft.nodes.map((n) => ({
        id: n.id,
        position: n.position,
        draggable: false,
        selectable: false,
        connectable: false,
        data: {
          label: (
            <div className="min-w-[140px] rounded-md border border-[#414850] bg-[#20252B] px-2.5 py-2 text-left">
              <div className="flex items-center justify-between gap-2">
                <span className="font-mono text-[10px] font-semibold uppercase tracking-wider text-[#4FB8A9]">
                  {n.taskType}
                </span>
                <span className="font-mono text-[10px] text-[#737D88]">
                  {n.timeoutMs / 1000}s
                </span>
              </div>
              <p className="mt-1 truncate text-xs font-medium text-[#E6E8EB]">
                {n.name}
              </p>
              <p className="truncate font-mono text-[10px] text-[#9AA3AD]">
                {n.taskKey}
              </p>
            </div>
          ),
        },
        style: {
          background: "transparent",
          border: "none",
          padding: 0,
          width: 170,
        },
      })),
    [draft.nodes],
  );

  const edges: Edge[] = useMemo(
    () =>
      draft.edges.map((e) => ({
        id: e.id,
        source: e.source,
        target: e.target,
        type: "smoothstep",
        animated: false,
        markerEnd: {
          type: MarkerType.ArrowClosed,
          color: "#4FB8A9",
          width: 14,
          height: 14,
        },
        style: {
          stroke: "#414850",
          strokeWidth: 1.5,
        },
      })),
    [draft.edges],
  );

  if (draft.nodes.length === 0) {
    return (
      <div
        className="flex h-[240px] w-full items-center justify-center rounded-md border border-[#30363D] bg-[#111418] text-xs text-[#737D88]"
        aria-label="Read-only template DAG preview"
      >
        No tasks defined in this template.
      </div>
    );
  }

  return (
    <div
      className="h-[240px] w-full overflow-hidden rounded-md border border-[#30363D] bg-[#111418]"
      aria-label="Read-only template DAG preview"
    >
      <ReactFlow
        nodes={nodes}
        edges={edges}
        fitView
        fitViewOptions={{ padding: 0.2 }}
        nodesDraggable={false}
        nodesConnectable={false}
        elementsSelectable={false}
        nodesFocusable={false}
        edgesFocusable={false}
        deleteKeyCode={null}
        selectionKeyCode={null}
        multiSelectionKeyCode={null}
        panOnDrag={false}
        zoomOnScroll={false}
        zoomOnPinch={false}
        zoomOnDoubleClick={false}
        preventScrolling={false}
        proOptions={{ hideAttribution: true }}
      >
        <Background
          variant={BackgroundVariant.Dots}
          gap={16}
          size={1}
          color="#272D34"
        />
      </ReactFlow>
    </div>
  );
}

export default function TemplateDagPreview({ draft }: TemplateDagPreviewProps) {
  return (
    <ReactFlowProvider>
      <TemplateDagPreviewCanvas draft={draft} />
    </ReactFlowProvider>
  );
}
