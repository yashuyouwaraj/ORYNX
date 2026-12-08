"use client";

import type { DashboardSummary } from "@/types/workflow";
import { computeSafeRate, formatRatePercent } from "@/utils/analyticsHelpers";

interface AnalyticsStatusChartProps {
  summary: DashboardSummary | null;
}

const STATUS_SEGMENTS = [
  { key: "completedWorkflows", label: "Completed", color: "#F59E3F" },
  { key: "failedWorkflows", label: "Failed", color: "#D96C6C" },
  { key: "runningWorkflows", label: "Running", color: "#F7B267" },
  { key: "pausedWorkflows", label: "Paused", color: "#D6A35D" },
  { key: "createdWorkflows", label: "Created", color: "#7489A8" },
  { key: "cancelledWorkflows", label: "Cancelled", color: "#344D78" },
] as const;

export default function AnalyticsStatusChart({
  summary,
}: AnalyticsStatusChartProps) {
  const total = summary?.totalWorkflows ?? 0;

  if (!summary || total === 0) {
    return (
      <div className="rounded-md border border-[#243656] bg-[#12203A] p-4 text-xs text-[#7489A8]">
        No workflow status distribution available yet.
      </div>
    );
  }

  return (
    <div className="space-y-3">
      <div
        className="flex h-3 w-full overflow-hidden rounded-full border border-[#243656] bg-[#070E1B]"
        role="img"
        aria-label={`Workflow status distribution across ${total} workflows`}
      >
        {STATUS_SEGMENTS.map((seg) => {
          const count = summary[seg.key] ?? 0;
          const pct = computeSafeRate(count, total);
          if (!pct || pct <= 0) return null;
          return (
            <div
              key={seg.key}
              title={`${seg.label}: ${count} (${formatRatePercent(pct)})`}
              style={{
                width: `${pct}%`,
                backgroundColor: seg.color,
              }}
            />
          );
        })}
      </div>

      <div className="grid grid-cols-2 gap-2 sm:grid-cols-3">
        {STATUS_SEGMENTS.map((seg) => {
          const count = summary[seg.key] ?? 0;
          const pct = computeSafeRate(count, total);
          return (
            <div
              key={seg.key}
              className="flex items-center justify-between rounded border border-[#243656] bg-[#12203A] px-2.5 py-1.5 text-xs"
            >
              <span className="flex items-center gap-1.5 text-[#9FB1CA]">
                <span
                  className="h-2 w-2 shrink-0 rounded-full"
                  style={{ backgroundColor: seg.color }}
                />
                {seg.label}
              </span>
              <span className="font-mono text-[11px] tabular-nums text-[#F1F5FA]">
                {count}{" "}
                <span className="text-[#7489A8]">
                  ({formatRatePercent(pct)})
                </span>
              </span>
            </div>
          );
        })}
      </div>
    </div>
  );
}
