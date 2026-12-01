import type {
  AnalyticsStatusFilter,
  AnalyticsTimeRange,
  ExecutionTrendBucket,
  GlobalWorkflowAnalytics,
  OperationalInsight,
  WorkflowHealthItem,
  WorkflowPerformanceItem,
  WorkflowPerformanceSummary,
} from "@/types/analytics";
import type { DashboardSummary, Workflow } from "@/types/workflow";

const RANGE_MS: Record<Exclude<AnalyticsTimeRange, "ALL">, number> = {
  "24h": 24 * 60 * 60 * 1000,
  "7d": 7 * 24 * 60 * 60 * 1000,
  "30d": 30 * 24 * 60 * 60 * 1000,
  "90d": 90 * 24 * 60 * 60 * 1000,
};

export function computeSafeRate(
  numerator: number | null | undefined,
  denominator: number | null | undefined,
): number | null {
  if (
    typeof numerator !== "number" ||
    typeof denominator !== "number" ||
    !Number.isFinite(numerator) ||
    !Number.isFinite(denominator) ||
    denominator <= 0 ||
    numerator < 0
  ) {
    return null;
  }
  return Math.min(100, Math.max(0, (numerator / denominator) * 100));
}

export function formatRatePercent(rate: number | null): string {
  if (rate === null || !Number.isFinite(rate)) return "—";
  return `${rate.toFixed(1)}%`;
}

export function formatDurationSafe(ms: number | null | undefined): string {
  if (typeof ms !== "number" || !Number.isFinite(ms) || ms < 0) return "—";
  if (ms < 1000) return `${Math.round(ms)} ms`;
  const seconds = ms / 1000;
  if (seconds < 60) return `${seconds.toFixed(2)} s`;
  const minutes = Math.floor(seconds / 60);
  const remSec = Math.round(seconds % 60);
  return `${minutes}m ${remSec}s`;
}

export function getWorkflowTimestampMs(wf: Workflow): number | null {
  const ts = wf.startedAt ?? wf.completedAt;
  if (typeof ts !== "number" || !Number.isFinite(ts) || ts <= 0) {
    return null;
  }
  return ts;
}

export function filterWorkflowsForAnalytics(
  workflows: Workflow[],
  timeRange: AnalyticsTimeRange,
  statusFilter: AnalyticsStatusFilter,
  workflowIdFilter: number | "ALL",
  nowMs = Date.now(),
): Workflow[] {
  const cutoff =
    timeRange === "ALL" ? null : nowMs - RANGE_MS[timeRange];

  return workflows.filter((wf) => {
    if (workflowIdFilter !== "ALL" && wf.id !== workflowIdFilter) {
      return false;
    }
    if (
      statusFilter !== "ALL" &&
      wf.status.toUpperCase() !== statusFilter
    ) {
      return false;
    }
    if (cutoff !== null) {
      const ts = getWorkflowTimestampMs(wf);
      if (ts === null || ts < cutoff) {
        return false;
      }
    }
    return true;
  });
}

export function buildExecutionTrendBuckets(
  workflows: Workflow[],
  timeRange: AnalyticsTimeRange,
  nowMs = Date.now(),
): {
  buckets: ExecutionTrendBucket[];
  untrackedTimestampCount: number;
} {
  let untrackedTimestampCount = 0;
  const timestamped: Array<{ wf: Workflow; ts: number }> = [];

  for (const wf of workflows) {
    const ts = getWorkflowTimestampMs(wf);
    if (ts === null) {
      untrackedTimestampCount++;
    } else {
      timestamped.push({ wf, ts });
    }
  }

  if (timestamped.length === 0) {
    return { buckets: [], untrackedTimestampCount };
  }

  const bucketCount = timeRange === "24h" ? 6 : timeRange === "7d" ? 7 : 8;
  const minTs =
    timeRange === "ALL"
      ? Math.min(...timestamped.map((t) => t.ts))
      : nowMs - RANGE_MS[timeRange];
  const maxTs = Math.max(nowMs, ...timestamped.map((t) => t.ts));
  const span = Math.max(1, maxTs - minTs);
  const step = span / bucketCount;

  const buckets: ExecutionTrendBucket[] = Array.from(
    { length: bucketCount },
    (_, idx) => {
      const bucketStart = new Date(minTs + idx * step);
      const label =
        timeRange === "24h"
          ? bucketStart.toLocaleTimeString([], {
              hour: "2-digit",
              minute: "2-digit",
            })
          : bucketStart.toLocaleDateString([], {
              month: "short",
              day: "numeric",
            });
      return {
        label,
        total: 0,
        completed: 0,
        failed: 0,
        other: 0,
      };
    },
  );

  for (const { wf, ts } of timestamped) {
    const rawIdx = Math.floor((ts - minTs) / step);
    const idx = Math.max(0, Math.min(bucketCount - 1, rawIdx));
    const bucket = buckets[idx]!;
    bucket.total++;
    const st = wf.status.toUpperCase();
    if (st === "COMPLETED") bucket.completed++;
    else if (st === "FAILED") bucket.failed++;
    else bucket.other++;
  }

  return { buckets, untrackedTimestampCount };
}

export function mergePerformanceAndHealth(
  performance: WorkflowPerformanceItem[],
  healthItems: WorkflowHealthItem[],
): Array<WorkflowPerformanceItem & { health?: string; reason?: string }> {
  const healthByKey = new Map<string, WorkflowHealthItem[]>();
  for (const h of healthItems) {
    const key = `${h.workflowName}::${h.durationMs}`;
    const list = healthByKey.get(key) ?? [];
    list.push(h);
    healthByKey.set(key, list);
  }

  return performance
    .filter(
      (item) =>
        typeof item.durationMs === "number" &&
        Number.isFinite(item.durationMs) &&
        item.durationMs >= 0,
    )
    .map((item) => {
      const key = `${item.workflowName}::${item.durationMs}`;
      const list = healthByKey.get(key);
      const h = list && list.length > 0 ? list.shift() : undefined;
      return {
        workflowName: item.workflowName,
        durationMs: item.durationMs,
        health: h?.health,
        reason: h?.reason,
      };
    });
}

export function deriveOperationalInsights(
  analytics: GlobalWorkflowAnalytics | null,
  summary: DashboardSummary | null,
  perfSummary: WorkflowPerformanceSummary | null,
  healthItems: WorkflowHealthItem[],
  workflows: Workflow[],
): OperationalInsight[] {
  const insights: OperationalInsight[] = [];
  const total = summary?.totalWorkflows ?? analytics?.totalWorkflows ?? 0;

  if (total === 0) {
    insights.push({
      id: "no-workflows",
      severity: "info",
      title: "No workflow executions recorded",
      detail:
        "Create and execute a workflow from Designer or Templates to populate reliability and duration analytics.",
    });
    return insights;
  }

  if (total < 5) {
    insights.push({
      id: "low-sample-size",
      severity: "info",
      title: `Limited sample size (${total} workflow${total === 1 ? "" : "s"})`,
      detail:
        "Aggregate success and failure percentages reflect a small number of workflows and may shift sharply with each run.",
    });
  }

  const failedCount = summary?.failedWorkflows ?? 0;
  const failRate = computeSafeRate(failedCount, total);
  if (total >= 5 && failRate !== null && failRate >= 20) {
    insights.push({
      id: "elevated-failure-rate",
      severity: failRate >= 40 ? "critical" : "warning",
      title: `Elevated workflow failure rate (${failRate.toFixed(1)}%)`,
      detail: `${failedCount} of ${total} workflows are in FAILED state. Inspect failed workflows for task error diagnostics.`,
    });
  }

  const criticalHealth = healthItems.filter(
    (h) => h.health.toUpperCase() === "CRITICAL",
  );
  if (criticalHealth.length > 0) {
    const worst = criticalHealth[criticalHealth.length - 1]!;
    insights.push({
      id: "duration-outliers",
      severity: "warning",
      title: `${criticalHealth.length} workflow duration outlier${criticalHealth.length === 1 ? "" : "s"} (>1.5x avg)`,
      detail: `Slowest outlier "${worst.workflowName}" completed in ${formatDurationSafe(worst.durationMs)} vs ${formatDurationSafe(perfSummary?.averageDuration)} average.`,
    });
  }

  const pausedCount = summary?.pausedWorkflows ?? 0;
  if (pausedCount > 0) {
    insights.push({
      id: "paused-workflows",
      severity: "info",
      title: `${pausedCount} paused workflow${pausedCount === 1 ? "" : "s"}`,
      detail:
        "Paused workflows remain halted until resumed or cancelled from Workflow Management.",
    });
  }

  const failedSample = workflows.find(
    (w) => w.status.toUpperCase() === "FAILED",
  );
  if (failedSample && insights.length < 4) {
    insights.push({
      id: `failed-wf-${failedSample.id}`,
      severity: "warning",
      title: `Recent failure: ${failedSample.name}`,
      detail: `Workflow #${failedSample.id} is in FAILED state and eligible for execution-level retry.`,
      workflowId: failedSample.id,
    });
  }

  return insights;
}
