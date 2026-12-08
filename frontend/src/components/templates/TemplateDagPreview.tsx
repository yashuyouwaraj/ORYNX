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
            <div className="min-w-[140px] rounded-md border border-[#344D78] bg-[#12203A] px-2.5 py-2 text-left">
              <div className="flex items-center justify-between gap-2">
                <span className="font-mono text-[10px] font-semibold uppercase tracking-wider text-[#F7B267]">
                  {n.taskType}
                </span>
                <span className="font-mono text-[10px] text-[#7489A8]">
                  {n.timeoutMs / 1000}s
                </span>
              </div>
              <p className="mt-1 truncate text-xs font-medium text-[#F1F5FA]">
                {n.name}
              </p>
              <p className="truncate font-mono text-[10px] text-[#9FB1CA]">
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
          color: "#F7B267",
          width: 14,
          height: 14,
        },
        style: {
          stroke: "#344D78",
          strokeWidth: 1.5,
        },
      })),
    [draft.edges],
  );

  if (draft.nodes.length === 0) {
    return (
      <div
        className="flex h-[240px] w-full items-center justify-center rounded-md border border-[#243656] bg-[#070E1B] text-xs text-[#7489A8]"
        aria-label="Read-only template DAG preview"
      >
        No tasks defined in this template.
      </div>
    );
  }

  return (
    <div
      className="h-[240px] w-full overflow-hidden rounded-md border border-[#243656] bg-[#070E1B]"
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
          color="#182948"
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
