"use client";

import LiveOrchestration3DGraph from "@/components/orchestration/LiveOrchestration3DGraph";

export interface MemoryGraphViewProps {
  backend: string;
  nodes: { nodeId: string; label: string; nodeType: string }[];
  edges: { sourceNodeId: string; targetNodeId: string; relationType: string }[];
}

export default function MemoryGraphView({ backend, nodes, edges }: MemoryGraphViewProps) {
  return (
    <section aria-label="Knowledge graph visualization" className="space-y-2">
      <div className="flex items-center justify-between text-xs text-zinc-400">
        <span>Knowledge Graph ({nodes.length} nodes · {edges.length} edges)</span>
        <span className="font-mono text-[11px] text-cyan-300">backend: {backend}</span>
      </div>
      <LiveOrchestration3DGraph
        nodes={nodes.map((n) => ({ id: n.nodeId, label: n.label, status: n.nodeType === "AGENT" ? "RUNNING" : "COMPLETED" }))}
        edges={edges.map((e) => ({ source: e.sourceNodeId, target: e.targetNodeId }))}
        height={320}
      />
    </section>
  );
}
