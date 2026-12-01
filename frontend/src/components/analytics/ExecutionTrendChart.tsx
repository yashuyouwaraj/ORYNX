"use client";

import type { ExecutionTrendBucket } from "@/types/analytics";

interface ExecutionTrendChartProps {
  buckets: ExecutionTrendBucket[];
  untrackedTimestampCount: number;
}

export default function ExecutionTrendChart({
  buckets,
  untrackedTimestampCount,
}: ExecutionTrendChartProps) {
  if (buckets.length === 0) {
    return (
      <div className="rounded-md border border-[#30363D] bg-[#20252B] p-4 text-xs text-[#737D88]">
        No timestamped workflow runs match the current filter window.
        {untrackedTimestampCount > 0 && (
          <span className="ml-1 text-[#9AA3AD]">
            ({untrackedTimestampCount} unstarted workflow
            {untrackedTimestampCount === 1 ? "" : "s"} lack start/completion
            timestamps.)
          </span>
        )}
      </div>
    );
  }

  const maxTotal = Math.max(1, ...buckets.map((b) => b.total));

  return (
    <div className="space-y-3">
      <div
        className="flex h-40 items-end gap-2 rounded-md border border-[#30363D] bg-[#111418] px-3 pb-3 pt-4"
        role="img"
        aria-label="Execution volume trend over selected time buckets"
      >
        {buckets.map((bucket, idx) => {
          const completedPct = (bucket.completed / maxTotal) * 100;
          const failedPct = (bucket.failed / maxTotal) * 100;
          const otherPct = (bucket.other / maxTotal) * 100;
          return (
            <div
              key={`${bucket.label}-${idx}`}
              className="flex h-full flex-1 flex-col items-center justify-end gap-1.5"
              title={`${bucket.label}: ${bucket.total} total (${bucket.completed} completed, ${bucket.failed} failed, ${bucket.other} other)`}
            >
              <span className="font-mono text-[10px] tabular-nums text-[#737D88]">
                {bucket.total > 0 ? bucket.total : ""}
              </span>
              <div className="flex h-full w-full max-w-[36px] flex-col justify-end overflow-hidden rounded-t bg-[#161A1F]">
                {bucket.other > 0 && (
                  <div
                    style={{ height: `${otherPct}%` }}
                    className="w-full bg-[#D6A35D]"
                  />
                )}
                {bucket.failed > 0 && (
                  <div
                    style={{ height: `${failedPct}%` }}
                    className="w-full bg-[#D96C6C]"
                  />
                )}
                {bucket.completed > 0 && (
                  <div
                    style={{ height: `${completedPct}%` }}
                    className="w-full bg-[#2F8F83]"
                  />
                )}
              </div>
              <span className="max-w-full truncate font-mono text-[10px] text-[#9AA3AD]">
                {bucket.label}
              </span>
            </div>
          );
        })}
      </div>

      <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-[#737D88]">
        <div className="flex flex-wrap items-center gap-3">
          <span className="flex items-center gap-1.5">
            <span className="h-2 w-2 rounded-full bg-[#2F8F83]" />
            Completed
          </span>
          <span className="flex items-center gap-1.5">
            <span className="h-2 w-2 rounded-full bg-[#D96C6C]" />
            Failed
          </span>
          <span className="flex items-center gap-1.5">
            <span className="h-2 w-2 rounded-full bg-[#D6A35D]" />
            Running / Paused / Other
          </span>
        </div>
        {untrackedTimestampCount > 0 && (
          <span className="font-mono text-[10px] text-[#9AA3AD]">
            {untrackedTimestampCount} unstarted workflow
            {untrackedTimestampCount === 1 ? "" : "s"} excluded (no timestamp)
          </span>
        )}
      </div>
    </div>
  );
}
