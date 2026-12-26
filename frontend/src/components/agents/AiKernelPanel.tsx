"use client";

import { Cpu, ShieldAlert } from "lucide-react";

import type { KernelDecisionResponse } from "@/types/aiKernel";

interface AiKernelPanelProps {
  decision: KernelDecisionResponse | null;
  loading?: boolean;
  error?: string | null;
}

export default function AiKernelPanel({
  decision,
  loading = false,
  error = null,
}: AiKernelPanelProps) {
  return (
    <section
      data-testid="ai-kernel-panel"
      className="rounded-lg border border-zinc-800 bg-zinc-900/50 p-4 space-y-2"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2 text-xs font-semibold text-zinc-200">
          <Cpu className="h-4 w-4 text-cyan-400" />
          AI Kernel
          {decision && (
            <span className="rounded border border-zinc-700 bg-zinc-950 px-1.5 py-0.5 text-[10px] text-zinc-300">
              {decision.classification} · {decision.riskLevel}
            </span>
          )}
        </div>
        {decision && (
          <span className="rounded border border-cyan-500/30 bg-cyan-500/10 px-2 py-0.5 text-[10px] font-medium text-cyan-300">
            {decision.stage}
          </span>
        )}
      </div>

      {loading ? (
        <div className="text-[11px] text-zinc-500">
          Resolving kernel routing decision...
        </div>
      ) : error ? (
        <div className="rounded border border-red-500/30 bg-red-500/10 px-2 py-1 text-[11px] text-red-300">
          {error}
        </div>
      ) : !decision ? (
        <div className="text-[11px] text-zinc-500">
          No kernel decision recorded yet.
        </div>
      ) : (
        <div className="flex flex-wrap items-center gap-2 text-[10px] text-zinc-300">
          <span className="rounded border border-zinc-700 bg-zinc-950 px-2 py-0.5">
            {decision.routingDecision.provider}:{" "}
            {decision.routingDecision.selectedModelId}
          </span>
          <span className="rounded border border-indigo-500/30 bg-indigo-500/10 px-2 py-0.5 text-indigo-300">
            {decision.routingDecision.resolvedPolicy}
          </span>
          <span
            className={`rounded border px-2 py-0.5 ${
              decision.routingDecision.providerStatus === "AVAILABLE"
                ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-300"
                : "border-amber-500/30 bg-amber-500/10 text-amber-300"
            }`}
          >
            {decision.routingDecision.providerStatus}
          </span>
          {decision.routingDecision.fallbackSelected && (
            <span className="rounded border border-amber-500/30 bg-amber-500/10 px-2 py-0.5 text-amber-300">
              FALLBACK
            </span>
          )}
          {decision.requiresHumanApproval && (
            <span className="inline-flex items-center gap-0.5 rounded border border-amber-500/40 bg-amber-500/10 px-2 py-0.5 text-amber-300">
              <ShieldAlert className="h-3 w-3" /> Approval Required
            </span>
          )}
        </div>
      )}
    </section>
  );
}
